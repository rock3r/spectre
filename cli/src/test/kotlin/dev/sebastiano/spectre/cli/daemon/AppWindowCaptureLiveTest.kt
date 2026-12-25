package dev.sebastiano.spectre.cli.daemon

import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/**
 * Takes real stills and a recording of the windows of another process through the packaged helper.
 *
 * It needs a desktop that allows screen capture, so it is skipped without
 * `-Dspectre.app.capture.live=true`.
 */
class AppWindowCaptureLiveTest {

    @Test
    fun `windows with the same title are captured by their own id`() {
        withFixture { session ->
            val stills = session.windows(SHARED_TITLE).map { session.awaitStill(it) }

            assertEquals(setOf("red", "green"), stills.toSet(), "one still per window")
        }
    }

    @Test
    fun `a covered window is captured without the window above it`() {
        withFixture { session ->
            val cover = session.windows(COVER_TITLE).single()
            assertEquals("blue", session.awaitStill(cover))
            val covered =
                session.windows(SHARED_TITLE).single { window ->
                    val frame = checkNotNull(window.outerFrame)
                    val above = checkNotNull(cover.outerFrame)
                    frame.x >= above.x &&
                        frame.y >= above.y &&
                        frame.x + frame.width <= above.x + above.width &&
                        frame.y + frame.height <= above.y + above.height
                }

            assertEquals("red", session.awaitStill(covered))
        }
    }

    @Test
    fun `a covered window is recorded without the window above it`() {
        withFixture { session ->
            val covered = session.windows(SHARED_TITLE).single { session.awaitStill(it) == "red" }
            assertRecordedRed(session, covered)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a covered window of an app that cannot draw is never captured black`() {
        withFixture { session ->
            // Without a compositor, X11 has no pixels for it until the app draws again.
            val covered = session.windows(SHARED_TITLE).single { session.awaitStill(it) == "red" }
            session.signal("STOP")
            try {
                val response =
                    session.handle(
                        DaemonRequest.Screenshot(session.sessionId, windowIndex = covered.index)
                    )

                if (response is DaemonResponse.Screenshot) {
                    // A compositor had kept the pixels.
                    val image = ImageIO.read(response.pngBytes.inputStream())
                    assertEquals("red", dominantColour(image))
                } else {
                    val error = assertIs<DaemonResponse.Error>(response)
                    assertContains(error.message, "did not draw the covered part")
                }
            } finally {
                session.signal("CONT")
            }
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun `a window without an accessibility tree is captured and recorded`() {
        withFixture(command = ::noTreeFixture, titles = listOf(NO_TREE_TITLE)) { session ->
            val tree =
                session.handle(DaemonRequest.AccessibilityTree(sessionId = session.sessionId))
            val error = assertIs<DaemonResponse.AccessibilityErrorResult>(tree, "$tree").error
            assertEquals(AccessibilityErrorCode.NoAccessibilityTree, error.code)

            val window = session.windows(NO_TREE_TITLE).single()
            assertEquals("red", session.awaitStill(window))
            assertRecordedRed(session, window)
        }
    }

    private fun assertRecordedRed(session: CaptureSession, window: AppWindowSummary) {
        val directory = Files.createTempDirectory("app-window-recording-")
        try {
            val output = directory.resolve("window.mp4")
            val started =
                session.handle(
                    DaemonRequest.StartRecording(
                        session.sessionId,
                        windowIndex = window.index,
                        outputPath = output.toString(),
                    )
                )
            assertIs<DaemonResponse.RecordingStarted>(started, "$started")
            Thread.sleep(RECORDING_MS)
            val stopped = session.handle(DaemonRequest.StopRecording(session.sessionId))
            assertIs<DaemonResponse.RecordingStopped>(stopped, "$stopped")

            val frames = decodeFrames(output, directory)
            assertTrue(frames.isNotEmpty(), "the recording has no frames")
            // The first and last frame, so a cover that shows up later is found as well.
            assertEquals("red", dominantColour(frames.first()), "first frame")
            assertEquals("red", dominantColour(frames.last()), "last frame")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun noTreeFixture(): List<String> {
        val directory = Files.createTempDirectory("no-tree-window-")
        directory.toFile().deleteOnExit()
        val executable = directory.resolve("no-tree-window")
        executable.toFile().deleteOnExit()
        val compiler =
            ProcessBuilder("swiftc", "-o", "$executable", "src/test/swift/NoTreeWindow.swift")
                .redirectErrorStream(true)
                .start()
        val output = compiler.inputReader().readText()
        assertEquals(0, compiler.waitFor(), output)
        return listOf(executable.toString())
    }

    private fun decodeFrames(video: Path, directory: Path): List<BufferedImage> {
        val decoder =
            ProcessBuilder(
                    "ffmpeg",
                    "-v",
                    "error",
                    "-i",
                    video.toString(),
                    directory.resolve("frame-%04d.png").toString(),
                )
                .redirectErrorStream(true)
                .start()
        val output = decoder.inputReader().readText()
        assertEquals(0, decoder.waitFor(), output)
        return directory
            .listDirectoryEntries("frame-*.png")
            .sortedBy { it.name }
            .map { ImageIO.read(it.toFile()) }
    }

    private fun withFixture(
        command: () -> List<String> = ::swingFixture,
        titles: List<String> = listOf(COVER_TITLE, SHARED_TITLE, SHARED_TITLE),
        block: (CaptureSession) -> Unit,
    ) {
        assumeTrue(
            System.getProperty("spectre.app.capture.live").toBoolean(),
            "Requires -Dspectre.app.capture.live=true and a desktop that allows screen capture",
        )
        CaptureSession(command(), titles).use(block)
    }
}

private const val NO_TREE_TITLE = "Spectre no tree"
private const val RECORDING_MS = 2_000L
private const val PAINT_WAIT_MS = 15_000L
private const val COLOUR_MARGIN = 100

/**
 * The colour in the middle of the image, or null if no channel clearly dominates. Displays and
 * video codecs change the exact values, so this does not compare them.
 */
private fun dominantColour(image: BufferedImage): String? {
    val pixel = Color(image.getRGB(image.width / 2, image.height / 2))
    val channels = listOf("red" to pixel.red, "green" to pixel.green, "blue" to pixel.blue)
    val (first, second) = channels.sortedByDescending { it.second }
    return first.first.takeIf { first.second - second.second >= COLOUR_MARGIN }
}

private fun swingFixture(): List<String> =
    listOf(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        // With Direct3D, Swing windows can stay white on screen on some Windows machines.
        "-Dsun.java2d.d3d=false",
        "-cp",
        System.getProperty("java.class.path"),
        "dev.sebastiano.spectre.cli.daemon.AppWindowCaptureFixture",
    )

private class CaptureSession(command: List<String>, private val titles: List<String>) :
    AutoCloseable {
    private val fixture: Process =
        ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val registry = DaemonSessionRegistry()
    val sessionId: String

    init {
        try {
            val ready = fixture.inputReader().readLine()
            check(ready == CAPTURE_FIXTURE_READY) { "fixture did not start: $ready" }
            sessionId =
                assertIs<DaemonResponse.Opened>(handle(DaemonRequest.Open(fixture.pid()))).sessionId
            awaitWindows()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun signal(name: String) {
        assertEquals(0, ProcessBuilder("kill", "-$name", "${fixture.pid()}").start().waitFor())
    }

    fun handle(request: DaemonRequest): DaemonResponse = registry.handle(request)

    fun windows(title: String): List<AppWindowSummary> = windows().filter { it.title == title }

    private fun windows(): List<AppWindowSummary> =
        assertIs<DaemonResponse.AppWindows>(handle(DaemonRequest.Windows(sessionId))).windows

    /** The system can list a window some time after the toolkit has shown it. */
    private fun awaitWindows() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PAINT_WAIT_MS)
        while (true) {
            val listed = windows().mapNotNull { it.title }.sorted()
            if (listed == titles) return
            check(System.nanoTime() < deadline) { "expected $titles, listed $listed" }
            Thread.sleep(100)
        }
    }

    /** The colour of the window in its own still. Waits, because a new window is painted late. */
    fun awaitStill(window: AppWindowSummary): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PAINT_WAIT_MS)
        while (true) {
            val response = handle(DaemonRequest.Screenshot(sessionId, windowIndex = window.index))
            val shot = assertIs<DaemonResponse.Screenshot>(response, "$response")
            val image = ImageIO.read(shot.pngBytes.inputStream())
            dominantColour(image)?.let {
                return it
            }
            check(System.nanoTime() < deadline) { "no still of $window showed its colour" }
            Thread.sleep(200)
        }
    }

    override fun close() {
        registry.close()
        fixture.destroyForcibly()
        fixture.waitFor(10, TimeUnit.SECONDS)
    }
}
