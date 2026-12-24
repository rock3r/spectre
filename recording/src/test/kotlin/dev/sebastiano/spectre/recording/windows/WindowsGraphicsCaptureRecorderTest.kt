package dev.sebastiano.spectre.recording.windows

import dev.sebastiano.spectre.recording.AutoRecorder
import dev.sebastiano.spectre.recording.RecordingOptions
import dev.sebastiano.spectre.recording.screencapturekit.FramedWindow
import dev.sebastiano.spectre.recording.screencapturekit.TitledWindow
import dev.sebastiano.spectre.recording.screencapturekit.asFramedWindow
import dev.sebastiano.spectre.recording.screencapturekit.asTitledWindow
import dev.sebastiano.spectre.recording.screencapturekit.withSharedSckFrames
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Rectangle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsGraphicsCaptureRecorderTest {

    private fun withWindowsRecorder(
        test: (AutoRecorder, WindowsGraphicsCaptureRecorder, RecordingProcessFactory, Path) -> Unit
    ) {
        val helper = Files.createTempFile("wgc-frame-", ".exe")
        val factory = RecordingProcessFactory(FakeRecordingProcess())
        val wgc =
            WindowsGraphicsCaptureRecorder(
                WindowsGraphicsCaptureHelperBinaryExtractor(
                    resourceLocator = { null },
                    targetDirProvider = { helper.parent },
                    getenv = { helper.toString() },
                    osArch = { "amd64" },
                ),
                factory,
            )
        val router =
            AutoRecorder(
                sckRecorder = wgc,
                macOsRegionRecorder = wgc,
                windowsWindowRecorder = wgc,
                windowsRegionRecorder = null,
                linuxRegionRecorder = null,
                linuxWindowRecorder = null,
                waylandPortalRecorder = null,
                waylandPortalWindowRecorder = null,
                waylandPortalRecorderFailure = null,
                waylandPortalWindowRecorderFailure = null,
                isWindows = { true },
                isLinux = { false },
                isMacOs = { false },
                isWayland = { false },
            )
        try {
            test(router, wgc, factory, helper.resolveSibling("frame.mp4"))
        } finally {
            helper.deleteIfExists()
        }
    }

    @Test
    fun `startWindowById sends the window handle and its owner`() {
        withWindowsRecorder { _, recorder, factory, output ->
            recorder.startWindowById(4711, 1342, output, RecordingOptions())

            val args = factory.lastArgv.drop(1).chunked(2).associate { it.first() to it.last() }
            assertEquals("4711", args["--window-id"])
            assertEquals("1342", args["--owner-pid"])
            assertFalse("--title" in args)
        }
    }

    @Test
    fun `public recording routes preserve the owner and device frame independently of crop`() {
        withWindowsRecorder { router, _, factory, output ->
            val window = FramedWindow(Rectangle(5, 10, 100, 80), Rectangle(-80, 20, 200, 160))

            for (crop in listOf(null, Rectangle(4, 6, 40, 30))) {
                router.startWindow(
                    window,
                    output,
                    windowOwnerPid = 1342,
                    cropInWindow = crop,
                    scaleX = 2.0,
                    scaleY = 1.5,
                )
                val args = factory.lastArgv.drop(1).chunked(2).associate { it.first() to it.last() }
                assertFalse("--title" in args)
                assertEquals("1342", args["--owner-pid"])
                assertEquals(
                    listOf("-80", "20", "200", "160"),
                    listOf("x", "y", "width", "height").map { args["--frame-" + it] },
                )
                assertEquals(
                    if (crop == null) listOf(null, null, null, null)
                    else listOf("8", "9", "80", "45"),
                    listOf("x", "y", "width", "height").map { args["--crop-" + it] },
                )
            }
        }
    }

    @Test
    fun `shared titled AWT frames select by device bounds through both public recording APIs`() {
        withSharedSckFrames { left, right ->
            withWindowsRecorder { router, wgc, factory, output ->
                val pid = ProcessHandle.current().pid()
                fun checkCommand(frame: Frame) {
                    val expected = frame.asFramedWindow().deviceFrame
                    val args =
                        factory.lastArgv.drop(1).chunked(2).associate { it.first() to it.last() }
                    assertFalse("--title" in args)
                    assertEquals(pid.toString(), args["--owner-pid"])
                    assertEquals(
                        listOf(expected.x, expected.y, expected.width, expected.height),
                        listOf("x", "y", "width", "height").map {
                            args.getValue("--frame-" + it).toInt()
                        },
                    )
                }
                for (sameBounds in listOf(false, true)) {
                    if (sameBounds) EventQueue.invokeAndWait { right.bounds = left.bounds }
                    for (frame in listOf(left, right)) {
                        router.startWindow(frame.asTitledWindow(), output)
                        checkCommand(frame)
                        router.startWindow(
                            frame.asTitledWindow(),
                            output,
                            cropInWindow = Rectangle(4, 4, 20, 20),
                        )
                        checkCommand(frame)
                        wgc.start(frame.asTitledWindow(), pid, output, RecordingOptions())
                        checkCommand(frame)
                    }
                }
                assertFailsWith<IllegalArgumentException> {
                    router.startWindow(left.asTitledWindow(), output, windowOwnerPid = pid + 1)
                }
            }
        }
    }

    @Test
    fun `start spawns helper and waits for ready marker`() {
        val helper = Files.createTempFile("spectre-window-capture", ".exe")
        val output = Files.createTempFile("spectre-wgc-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val factory = RecordingProcessFactory(FakeRecordingProcess())
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { null },
                        targetDirProvider = { helper.parent },
                        getenv = { helper.toString() },
                        osArch = { "amd64" },
                    ),
                processFactory = factory,
            )
        try {
            val handle =
                recorder.start(
                    window = Window(title = "Spectre"),
                    windowOwnerPid = 4242,
                    output = output,
                    options = RecordingOptions(frameRate = 60, captureCursor = false),
                )

            assertFalse(handle.isStopped)
            assertEquals(
                listOf(
                    helper.toString(),
                    "--mode",
                    "recording",
                    "--source",
                    "window",
                    "--title",
                    "Spectre",
                    "--owner-pid",
                    "4242",
                    "--fps",
                    "60",
                    "--cursor",
                    "false",
                    "--output",
                    output.toString(),
                ),
                factory.lastArgv,
            )
        } finally {
            output.deleteIfExists()
        }
    }

    @Test
    fun `start region spawns helper with region source and rectangle`() {
        val helper = Files.createTempFile("spectre-window-capture", ".exe")
        val output = Files.createTempFile("spectre-wgc-region-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val factory = RecordingProcessFactory(FakeRecordingProcess())
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { null },
                        targetDirProvider = { helper.parent },
                        getenv = { helper.toString() },
                        osArch = { "amd64" },
                    ),
                processFactory = factory,
            )
        try {
            val region = Rectangle(10, 20, 300, 200)

            recorder.start(
                region = region,
                output = output,
                options = RecordingOptions(frameRate = 24, captureCursor = true),
            )

            assertEquals(
                listOf(
                    helper.toString(),
                    "--mode",
                    "recording",
                    "--source",
                    "region",
                    "--x",
                    "10",
                    "--y",
                    "20",
                    "--width",
                    "300",
                    "--height",
                    "200",
                    "--fps",
                    "24",
                    "--cursor",
                    "true",
                    "--output",
                    output.toString(),
                ),
                factory.lastArgv,
            )
        } finally {
            output.deleteIfExists()
        }
    }

    @Test
    fun `start region rejects empty rectangles before helper extraction`() {
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { error("should not extract") },
                        targetDirProvider = { Path.of(".") },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(FakeRecordingProcess()),
            )

        assertFailsWith<IllegalArgumentException> {
            recorder.start(Rectangle(0, 0, 0, 100), Path.of("out.mp4"), RecordingOptions())
        }
    }

    @Test
    fun `start rejects unsupported codec before helper extraction`() {
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { error("should not extract") },
                        targetDirProvider = { Path.of(".") },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(FakeRecordingProcess()),
            )

        assertFailsWith<IllegalArgumentException> {
            recorder.start(
                Window(title = "Spectre"),
                1,
                Path.of("out.mp4"),
                RecordingOptions(codec = "libx264rgb"),
            )
        }
    }

    @Test
    fun `start rejects unsupported screen index before helper extraction`() {
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { error("should not extract") },
                        targetDirProvider = { Path.of(".") },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(FakeRecordingProcess()),
            )

        assertFailsWith<IllegalArgumentException> {
            recorder.start(
                Rectangle(0, 0, 100, 100),
                Path.of("out.mp4"),
                RecordingOptions(screenIndex = 1),
            )
        }
    }

    @Test
    fun `start rejects blank titles before helper extraction`() {
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { error("should not extract") },
                        targetDirProvider = { Path.of(".") },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(FakeRecordingProcess()),
            )

        assertFailsWith<IllegalArgumentException> {
            recorder.start(Window(title = ""), 1, Path.of("out.mp4"), RecordingOptions())
        }
    }

    @Test
    fun `start reports helper window lookup miss`() {
        val helper = Files.createTempFile("spectre-window-capture", ".exe")
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { null },
                        targetDirProvider = { helper.parent },
                        getenv = { helper.toString() },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(InstantlyExitingProcess(exit = 3)),
            )

        val error =
            assertFailsWith<IllegalStateException> {
                recorder.start(
                    Window(title = "Missing"),
                    4242,
                    Path.of("out.mp4"),
                    RecordingOptions(),
                )
            }

        assertTrue(error.message.orEmpty().contains("could not find"))
    }

    @Test
    fun `start includes helper stderr when arguments are rejected`() {
        val helper = Files.createTempFile("spectre-window-capture", ".exe")
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { null },
                        targetDirProvider = { helper.parent },
                        getenv = { helper.toString() },
                        osArch = { "amd64" },
                    ),
                processFactory =
                    RecordingProcessFactory(
                        InstantlyExitingProcess(
                            exit = 2,
                            stderr = "Unknown argument: --cursor\n".encodeToByteArray(),
                        )
                    ),
            )

        val error =
            assertFailsWith<IllegalStateException> {
                recorder.start(
                    Window(title = "Missing"),
                    4242,
                    Path.of("out.mp4"),
                    RecordingOptions(),
                )
            }

        assertTrue(error.message.orEmpty().contains("rejected its arguments"))
        assertTrue(error.message.orEmpty().contains("Unknown argument: --cursor"))
    }

    @Test
    fun `exit 5 with IInspectable marshalling stderr does not blame a missing runtime`() {
        val helper = Files.createTempFile("spectre-window-capture", ".exe")
        val stderr =
            "System.PlatformNotSupportedException: Marshalling as IInspectable is not " +
                "supported in the .NET runtime.\n" +
                "   at Windows.Graphics.Capture.GraphicsCaptureItem.As[I]()\n"
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { null },
                        targetDirProvider = { helper.parent },
                        getenv = { helper.toString() },
                        osArch = { "amd64" },
                    ),
                processFactory =
                    RecordingProcessFactory(
                        InstantlyExitingProcess(exit = 5, stderr = stderr.encodeToByteArray())
                    ),
            )

        val error =
            assertFailsWith<IllegalStateException> {
                recorder.start(
                    Window(title = "Spectre"),
                    4242,
                    Path.of("out.mp4"),
                    RecordingOptions(),
                )
            }

        val message = error.message.orEmpty()
        assertTrue(message.contains("PlatformNotSupportedException"), message)
        assertTrue(message.contains("IInspectable"), message)
        assertTrue(!message.contains("Check that .NET 8 Desktop Runtime"), message)
    }

    @Test
    fun `stop writes q and waits for helper`() {
        val output = Files.createTempFile("spectre-wgc-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val process = FakeRecordingProcess()
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { ByteArrayInputStream(byteArrayOf(1)) },
                        targetDirProvider = { output.parent },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(process),
            )
        try {
            val handle = recorder.start(Window(title = "Spectre"), 4242, output, RecordingOptions())

            Files.write(output, byteArrayOf(1, 2))
            handle.stop()

            assertTrue(handle.isStopped)
            assertEquals("q", process.stdinSentText)
            assertTrue(process.waitForCalled)
        } finally {
            output.deleteIfExists()
        }
    }

    @Test
    fun `stop succeeds when helper already exited cleanly before q write`() {
        val output = Files.createTempFile("spectre-wgc-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val process = AlreadyExitedProcess(exit = 0)
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { ByteArrayInputStream(byteArrayOf(1)) },
                        targetDirProvider = { output.parent },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(process),
            )
        try {
            val handle = recorder.start(Window(title = "Spectre"), 4242, output, RecordingOptions())

            Files.write(output, byteArrayOf(1, 2))
            handle.stop()

            assertTrue(handle.isStopped)
        } finally {
            output.deleteIfExists()
        }
    }

    @Test
    fun `stop fails when the helper has to be killed after its grace period`() {
        val output = Files.createTempFile("spectre-wgc-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val process = StubbornRecordingProcess(exitAfterDestroy = 1)
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { ByteArrayInputStream(byteArrayOf(1)) },
                        targetDirProvider = { output.parent },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(process),
            )
        try {
            val handle = recorder.start(Window(title = "Spectre"), 4242, output, RecordingOptions())

            val error = assertFailsWith<IllegalStateException> { handle.stop() }

            assertTrue(error.message.orEmpty().contains("had to be terminated"))
            assertFalse(handle.isStopped)
            assertTrue(process.destroyCalled)
        } finally {
            output.deleteIfExists()
        }
    }

    @Test
    fun `stop fails if helper remains alive after destroyForcibly`() {
        val output = Files.createTempFile("spectre-wgc-test-", ".mp4")
        Files.write(output, byteArrayOf(1))
        val process = NeverExitingRecordingProcess()
        val recorder =
            WindowsGraphicsCaptureRecorder(
                helperExtractor =
                    WindowsGraphicsCaptureHelperBinaryExtractor(
                        resourceLocator = { ByteArrayInputStream(byteArrayOf(1)) },
                        targetDirProvider = { output.parent },
                        osArch = { "amd64" },
                    ),
                processFactory = RecordingProcessFactory(process),
            )
        try {
            val handle = recorder.start(Window(title = "Spectre"), 4242, output, RecordingOptions())

            val error = assertFailsWith<IllegalStateException> { handle.stop() }

            assertTrue(error.message.orEmpty().contains("destroyForcibly"))
        } finally {
            output.deleteIfExists()
        }
    }
}

private class Window(title: String?) : TitledWindow {
    override var title: String? = title
    override val bounds: Rectangle = Rectangle(0, 0, 100, 100)
}

private class RecordingProcessFactory(private val process: Process) :
    WindowsGraphicsCaptureRecorder.ProcessFactory {
    var lastArgv: List<String> = emptyList()
        private set

    override fun start(argv: List<String>): Process {
        lastArgv = argv
        return process
    }
}

private open class FakeRecordingProcess : Process() {
    private val stdinBuffer = ByteArrayOutputStream()
    @Volatile protected var alive: Boolean = true
    var waitForCalled: Boolean = false
        protected set

    val stdinSentText: String
        get() = stdinBuffer.toString(Charsets.UTF_8)

    override fun getOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) {
                stdinBuffer.write(b)
            }

            override fun close() {
                alive = false
            }
        }

    override fun getInputStream(): InputStream = ByteArrayInputStream("READY\n".toByteArray())

    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

    override fun waitFor(): Int {
        waitForCalled = true
        alive = false
        return 0
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitForCalled = true
        return !alive
    }

    override fun exitValue(): Int =
        if (alive) throw IllegalThreadStateException("still running") else 0

    override fun destroy() {
        alive = false
    }

    override fun isAlive(): Boolean = alive

    override fun pid(): Long = 0

    override fun toHandle(): ProcessHandle = ProcessHandle.current()

    override fun onExit(): CompletableFuture<Process> = CompletableFuture.completedFuture(this)
}

private class InstantlyExitingProcess(
    private val exit: Int,
    private val stderr: ByteArray = ByteArray(0),
) : Process() {
    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

    override fun getErrorStream(): InputStream = ByteArrayInputStream(stderr)

    override fun waitFor(): Int = exit

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

    override fun exitValue(): Int = exit

    override fun destroy() = Unit

    override fun isAlive(): Boolean = false

    override fun pid(): Long = 0

    override fun toHandle(): ProcessHandle = ProcessHandle.current()

    override fun onExit(): CompletableFuture<Process> = CompletableFuture.completedFuture(this)
}

private class AlreadyExitedProcess(private val exit: Int) : FakeRecordingProcess() {
    init {
        alive = false
    }

    override fun getOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) {
                throw IOException("The pipe has been ended")
            }
        }

    override fun waitFor(): Int = exit

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

    override fun exitValue(): Int = exit
}

private class StubbornRecordingProcess(private val exitAfterDestroy: Int) : FakeRecordingProcess() {
    var destroyCalled: Boolean = false
        private set

    override fun getOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) = Unit
        }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitForCalled = true
        return !alive
    }

    override fun waitFor(): Int = exitAfterDestroy

    override fun exitValue(): Int = exitAfterDestroy

    override fun destroy() {
        destroyCalled = true
        alive = false
    }
}

private class NeverExitingRecordingProcess : FakeRecordingProcess() {
    override fun getOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) = Unit
        }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitForCalled = true
        return false
    }

    override fun destroy() = Unit

    override fun destroyForcibly(): Process = this

    override fun isAlive(): Boolean = true
}
