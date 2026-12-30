package dev.sebastiano.spectre.cli.daemon

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir

class AccessibilityHelperClientTest {
    @Test
    fun `decodes a recorded successful helper response without a desktop`() {
        val response = decodeResource("/accessibility/success.json")
        val success = assertIs<AccessibilitySnapshotResponse.Success>(response)
        assertEquals(2, success.snapshot.schemaVersion)
        assertEquals("os-accessibility", success.snapshot.source)
        val window = success.snapshot.windows.single()
        assertEquals(BoundsSpace.Screen, window.boundsSpace)
        val node = success.snapshot.nodes.single()
        assertEquals("w0/app/0", node.key)
        assertNull(node.bounds)
        assertNull(node.onScreen)
    }

    @Test
    fun `decodes coherent limit error partial snapshot`() {
        val response = decodeResource("/accessibility/limit-reached.json")
        val failure = assertIs<AccessibilitySnapshotResponse.Failure>(response)
        assertEquals(AccessibilityErrorCode.LimitReached, failure.error.code)
        val partial = assertNotNull(failure.error.partialSnapshot)
        assertEquals(2, partial.schemaVersion)
        assertEquals("os-accessibility", partial.source)
        val node = partial.nodes.single()
        assertEquals("w0/root", node.key)
        assertNull(node.bounds)
        assertNull(node.onScreen)
    }

    @Test
    fun `rejects limit error without coherent partial snapshot`() {
        assertFailsWith<IllegalArgumentException> {
            decode(
                """{"ok":false,"error":{"code":"limit-reached","message":"limit","partialSnapshot":null}}"""
            )
        }
        val wrongSource =
            """{"ok":false,"error":{"code":"limit-reached","message":"limit",""" +
                """"partialSnapshot":{"schemaVersion":2,"source":"compose-semantics",""" +
                """"capturedAt":"2026-11-25T00:00:00Z","windows":[],"nodes":[],"notes":[]}}}"""
        assertFailsWith<IllegalArgumentException> { decode(wrongSource) }
    }

    @Test
    fun `partial snapshot presence is validated against every emitted error reason`() {
        val validPartial = validPartialSnapshotJson()
        fun errorJson(code: String, partial: String?) =
            """{"ok":false,"error":{"code":"$code","message":"msg","partialSnapshot":${partial ?: "null"}}}"""

        assertFailsWith<IllegalArgumentException> { decode(errorJson("limit-reached", null)) }
        assertIs<AccessibilitySnapshotResponse.Failure>(
            decode(errorJson("limit-reached", validPartial))
        )

        assertIs<AccessibilitySnapshotResponse.Failure>(decode(errorJson("timeout", null)))
        assertIs<AccessibilitySnapshotResponse.Failure>(decode(errorJson("timeout", validPartial)))

        val disallowPartial =
            listOf(
                "permission-missing",
                "accessibility-disabled",
                "target-not-found",
                "no-accessibility-tree",
                "restore-failed",
                "unsupported-target",
            )
        disallowPartial.forEach { code ->
            assertIs<AccessibilitySnapshotResponse.Failure>(decode(errorJson(code, null)))
            assertFailsWith<IllegalArgumentException> { decode(errorJson(code, validPartial)) }
        }
    }

    @Test
    fun `requires truly boolean ok`() {
        val snapshot = validPartialSnapshotJson()
        listOf("1", "\"true\"", "null").forEach { okLiteral ->
            assertFailsWith<IllegalArgumentException> {
                decode("""{"ok":$okLiteral,"snapshot":$snapshot}""")
            }
        }
    }

    @Test
    fun `requires window scoped preorder parents and permits a depth limited forest`() {
        val window =
            """{"key":"w0","title":"A","bounds":{"x":0,"y":0,"width":10,"height":10},"boundsSpace":"screen"}"""
        val window2 =
            """{"key":"w1","title":"B","bounds":{"x":0,"y":0,"width":10,"height":10},"boundsSpace":"screen"}"""
        fun node(key: String, parentKey: String?) =
            """{"key":"$key","parentKey":${parentKey?.let { "\"$it\"" } ?: "null"},"id":null,""" +
                """"platformRole":null,"role":null,"name":null,"states":[],"value":null,"bounds":null,"onScreen":null}"""
        fun envelope(windows: String, nodes: String) =
            """{"ok":true,"snapshot":{"schemaVersion":2,"source":"os-accessibility",""" +
                """"capturedAt":"2026-11-25T00:00:00Z","windows":[$windows],"nodes":[$nodes],"notes":[]}}"""

        // Self-parent
        assertFailsWith<IllegalArgumentException> { decode(envelope(window, node("w0/a", "w0/a"))) }
        // Child before parent
        assertFailsWith<IllegalArgumentException> {
            decode(envelope(window, "${node("w0/child", "w0/parent")},${node("w0/parent", null)}"))
        }
        // Cross-window parent
        assertFailsWith<IllegalArgumentException> {
            decode(
                envelope(
                    "$window,$window2",
                    "${node("w0/root", null)},${node("w1/child", "w0/root")}",
                )
            )
        }
        // Valid forest across two windows
        val forest =
            assertIs<AccessibilitySnapshotResponse.Success>(
                decode(
                    envelope(
                        "$window,$window2",
                        "${node("w0/root", null)},${node("w1/root", null)}",
                    )
                )
            )
        assertEquals(2, forest.snapshot.nodes.size)
    }

    @Test
    fun `rejects duplicate nodes`() {
        val dupNode =
            """{"key":"w0/dup","parentKey":null,"id":null,"platformRole":null,"role":null,""" +
                """"name":null,"states":[],"value":null,"bounds":null,"onScreen":null}"""
        val json =
            """{"ok":true,"snapshot":{"schemaVersion":2,"source":"os-accessibility",""" +
                """"capturedAt":"2026-11-25T00:00:00Z",""" +
                """"windows":[{"key":"w0","title":"A","bounds":{"x":0,"y":0,"width":10,""" +
                """"height":10},"boundsSpace":"screen"}],""" +
                """"nodes":[$dupNode,$dupNode],"notes":[]}}"""
        assertFailsWith<IllegalArgumentException> { decode(json) }
    }

    @Test
    fun `rejects unknown coordinate space with its raw value`() {
        val json =
            """{"ok":true,"snapshot":{"schemaVersion":2,"source":"os-accessibility",""" +
                """"capturedAt":"2026-11-25T00:00:00Z",""" +
                """"windows":[{"key":"w0","title":"A","bounds":{"x":0,"y":0,"width":10,""" +
                """"height":10},"boundsSpace":"desktop-logical"}],""" +
                """"nodes":[],"notes":[]}}"""
        val ex = assertFailsWith<IllegalArgumentException> { decode(json) }
        assertTrue(
            ex.message.orEmpty().contains("desktop-logical"),
            "Expected raw boundsSpace value in message: ${ex.message}",
        )
    }

    @Test
    fun `unknown helper error remains a typed failure with its raw code`() {
        val response = decode("""{"ok":false,"error":{"code":"reader-busy","message":"busy"}}""")
        val failure = assertIs<AccessibilitySnapshotResponse.Failure>(response)
        assertEquals(AccessibilityErrorCode.Unknown, failure.error.code)
        assertEquals("reader-busy", failure.error.rawCode)
        assertNull(failure.error.partialSnapshot)
    }

    @Test
    fun `restore failure is a known native failure without a stale partial snapshot`() {
        val response =
            decode("""{"ok":false,"error":{"code":"restore-failed","message":"failed"}}""")
        val failure = assertIs<AccessibilitySnapshotResponse.Failure>(response)
        assertEquals(AccessibilityErrorCode.RestoreFailed, failure.error.code)
        assertNull(failure.error.rawCode)
        assertNull(failure.error.partialSnapshot)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `validated response owns all snapshot collections`() {
        val response = decodeResource("/accessibility/success.json")
        val success = assertIs<AccessibilitySnapshotResponse.Success>(response)
        val snapshot = success.snapshot
        assertFailsWith<UnsupportedOperationException> {
            (snapshot.windows as MutableList<AccessibilityWindow>).clear()
        }
        assertFailsWith<UnsupportedOperationException> {
            (snapshot.nodes.single().states as MutableList<String>).add("mutated")
        }
        assertFailsWith<UnsupportedOperationException> {
            (snapshot.notes as MutableList<String>).add("mutated")
        }
    }

    @Test
    fun `passes command and bounded request to helper`() {
        var capturedArgv: List<String> = emptyList()
        var capturedStdin = ""
        val client =
            AccessibilityHelperClient(
                runner = { argv, stdin, _ ->
                    capturedArgv = argv
                    capturedStdin = stdin
                    validSuccessResponseJson()
                }
            )
        val helper = Path.of("my-helper")
        client.snapshot(
            AccessibilitySnapshotRequest(
                target = Target.ProcessId(42),
                maximumDepth = 3,
                maximumNodeCount = 5,
                timeoutMs = 500,
            ),
            helperExecutable = helper,
        )

        assertEquals(listOf(helper.toString(), "accessibility-snapshot"), capturedArgv)
        assertTrue("\"maximumNodeCount\":5" in capturedStdin)
        assertFalse("allowAccessibilityEnable" in capturedStdin)
    }

    @Test
    fun `passes explicit accessibility enable permission to helper`() {
        var capturedStdin = ""
        val client =
            AccessibilityHelperClient(
                runner = { _, stdin, _ ->
                    capturedStdin = stdin
                    validSuccessResponseJson()
                }
            )
        client.snapshot(
            AccessibilitySnapshotRequest(
                target = Target.ProcessId(42),
                maximumDepth = 3,
                maximumNodeCount = 5,
                timeoutMs = 500,
                allowAccessibilityEnable = true,
            ),
            helperExecutable = Path.of("my-helper"),
        )

        assertTrue("\"allowAccessibilityEnable\":true" in capturedStdin)
    }

    @Test
    fun `decodes successful nodes with unknown geometry`() {
        val response = decodeResource("/accessibility/unknown-geometry.json")
        val success = assertIs<AccessibilitySnapshotResponse.Success>(response)
        val node = success.snapshot.nodes.single()
        assertNull(node.bounds)
        assertNull(node.onScreen)
    }

    @Test
    fun `rejects incoherent envelope and invalid snapshot identity`() {
        assertFailsWith<IllegalArgumentException> {
            decode("""{"ok":true,"snapshot":null,"error":{"code":"timeout","message":"x"}}""")
        }
        val wrongSchema =
            """{"ok":true,"snapshot":{"schemaVersion":1,"source":"os-accessibility",""" +
                """"capturedAt":"2026-11-25T00:00:00Z","windows":[],"nodes":[],"notes":[]}}"""
        assertFailsWith<IllegalArgumentException> { decode(wrongSchema) }
    }

    @Test
    fun `validates process and window targets`() {
        assertFailsWith<IllegalArgumentException> { Target.ProcessId(0) }
        assertFailsWith<IllegalArgumentException> { Target.WindowId("  ") }
    }

    @Test
    fun `real cross-platform helper and its descendant are forcibly bounded on timeout`(
        @TempDir tempDir: Path
    ) {
        val unrelated = ProcessBuilder(fixtureCommand("sleep")).start()
        val helper = ProcessBuilder(fixtureCommand("descendant", tempDir.toString())).start()
        val childPid = awaitChildReady(tempDir)
        val timeoutMs = 300L
        try {
            val startNanos = System.nanoTime()
            val ex =
                assertFailsWith<IllegalStateException> {
                    exchangeWithHelper(helper, "{}", timeoutMs)
                }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertEquals("Accessibility helper exceeded its ${timeoutMs}ms deadline", ex.message)
            assertTrue(elapsedMs < 3_000L, "Expected bounded timeout, took ${elapsedMs}ms")
            assertFalse(helper.isAlive, "Helper process must be reaped")
            assertFalse(
                ProcessHandle.of(childPid).map { it.isAlive }.orElse(false),
                "Descendant process $childPid must be reaped",
            )
            assertTrue(unrelated.isAlive, "Unrelated process must stay alive")
        } finally {
            helper.destroyForcibly()
            ProcessHandle.of(childPid).ifPresent { it.destroyForcibly() }
            unrelated.destroyForcibly()
            unrelated.waitFor(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `interruption still reaps descendants and preserves interrupt status`(
        @TempDir tempDir: Path
    ) {
        val helper = ProcessBuilder(fixtureCommand("descendant", tempDir.toString())).start()
        val childPid = awaitChildReady(tempDir)
        val failureRef = AtomicReference<Throwable?>()
        val interruptPreserved = AtomicBoolean(false)
        try {
            val worker =
                Thread(
                    {
                        try {
                            exchangeWithHelper(helper, "{}", timeoutMs = 10_000L)
                        } catch (ex: Throwable) {
                            failureRef.set(ex)
                            interruptPreserved.set(Thread.currentThread().isInterrupted)
                        }
                    },
                    "accessibility-interrupt-worker",
                )
            worker.start()

            awaitFile(tempDir.resolve("request-received"))
            worker.interrupt()
            worker.join(5_000L)
            assertFalse(worker.isAlive, "Worker thread must exit cleanly")

            assertIs<InterruptedException>(failureRef.get())
            assertTrue(interruptPreserved.get(), "Interrupt status must be preserved")
            assertFalse(helper.isAlive, "Helper process must be reaped on interrupt")
            assertFalse(
                ProcessHandle.of(childPid).map { it.isAlive }.orElse(false),
                "Descendant process $childPid must be reaped on interrupt",
            )
        } finally {
            helper.destroyForcibly()
            ProcessHandle.of(childPid).ifPresent { it.destroyForcibly() }
        }
    }

    @Test
    fun `deadline bounds a helper still starting up`() {
        val timeoutMs = 300L
        val client = AccessibilityHelperClient(command = { fixtureCommand("sleep") })
        val request =
            AccessibilitySnapshotRequest(
                target = Target.ProcessId(1),
                maximumDepth = 1,
                maximumNodeCount = 1,
                timeoutMs = timeoutMs,
            )

        val startNanos = System.nanoTime()
        val ex =
            assertFailsWith<IllegalStateException> { client.snapshot(request, Path.of("fixture")) }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertEquals("Accessibility helper exceeded its ${timeoutMs}ms deadline", ex.message)
        assertTrue(elapsedMs < 3_000L, "Expected bounded startup timeout, took ${elapsedMs}ms")
    }

    @Test
    fun `deadline failure retains an independently observable cleanup failure`() {
        val process = ControlledProcess(exitOnDestroy = false)

        val ex =
            assertFailsWith<IllegalStateException> {
                exchangeWithHelper(process, "{}", timeoutMs = 1L)
            }

        assertEquals("Accessibility helper exceeded its 1ms deadline", ex.message)
        assertEquals(1, ex.suppressed.size)
        assertTrue(
            ex.suppressed
                .single()
                .message
                .orEmpty()
                .contains("Accessibility helper did not stop within its cleanup deadline"),
            "Unexpected suppressed exception: ${ex.suppressed.single()}",
        )
    }

    @Test
    fun `cleanup signals the process before waiting for a blocking pipe close`() {
        val process = ControlledProcess(exitOnDestroy = true, blockOutputCloseUntilDestroy = true)

        val startNanos = System.nanoTime()
        val ex =
            assertFailsWith<IllegalStateException> {
                exchangeWithHelper(process, "{}", timeoutMs = 20L)
            }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue(elapsedMs < 2_000L, "Expected prompt cleanup, took ${elapsedMs}ms")
        assertFalse(process.isAlive, "Helper should be dead after cleanup")
        assertTrue(ex.suppressed.isEmpty(), "Expected no suppressed cleanup failure")
    }

    @Test
    fun `cleanup retries a slow parent within a second bounded grace period`() {
        val process = ControlledProcess(exitOnDestroyAttempt = 2)

        assertFailsWith<IllegalStateException> { exchangeWithHelper(process, "{}", timeoutMs = 1L) }

        assertFalse(process.isAlive, "Helper should stop on second destroy attempt")
    }

    @Test
    fun `positive maximum timeout does not overflow deadline arithmetic`() {
        val process =
            ControlledProcess(
                exitOnDestroy = true,
                initiallyAlive = false,
                stdout = "response",
            )

        assertEquals("response", exchangeWithHelper(process, "{}", timeoutMs = Long.MAX_VALUE))
    }

    @Test
    fun `real helper startup failure is reported`() {
        val client = AccessibilityHelperClient()
        val request =
            AccessibilitySnapshotRequest(
                target = Target.ProcessId(1),
                maximumDepth = 1,
                maximumNodeCount = 1,
                timeoutMs = 500L,
            )

        assertFailsWith<IOException> {
            client.snapshot(request, Path.of("/nonexistent/spectre-accessibility-helper"))
        }
    }

    private fun awaitChildReady(dir: Path): Long {
        awaitFile(dir.resolve("child-ready"))
        return Files.readString(dir.resolve("child.pid")).trim().toLong()
    }

    private fun awaitFile(path: Path, timeoutMs: Long = 5_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!Files.exists(path)) {
            if (System.nanoTime() >= deadline) {
                error("Timed out after ${timeoutMs}ms waiting for $path")
            }
            Thread.sleep(10L)
        }
    }

    private fun decodeResource(resourcePath: String): AccessibilitySnapshotResponse {
        val stream =
            requireNotNull(javaClass.getResourceAsStream(resourcePath)) {
                "Missing test resource $resourcePath"
            }
        return decode(stream.use { it.readBytes().toString(StandardCharsets.UTF_8) })
    }

    private fun decode(json: String): AccessibilitySnapshotResponse =
        decodeAccessibilityHelperResponse(Json.parseToJsonElement(json).jsonObject)

    private fun validPartialSnapshotJson(): String =
        """{"schemaVersion":2,"source":"os-accessibility","capturedAt":"2026-11-25T00:00:00Z",""" +
            """"windows":[{"key":"w0","title":"A","bounds":{"x":0,"y":0,"width":10,""" +
            """"height":10},"boundsSpace":"screen"}],""" +
            """"nodes":[{"key":"w0/root","parentKey":null,"id":null,"platformRole":null,"role":null,""" +
            """"name":"root","states":[],"value":null,"bounds":null,"onScreen":null}],"notes":[]}"""

    private fun validSuccessResponseJson(): String =
        """{"ok":true,"snapshot":${validPartialSnapshotJson()}}"""

    private fun fixtureCommand(vararg args: String): List<String> = buildList {
        add(javaExecutable())
        add("-cp")
        add(System.getProperty("java.class.path"))
        add(AccessibilityHelperFixture::class.java.name)
        addAll(args)
    }

    private fun javaExecutable(): String =
        Path.of(
                System.getProperty("java.home"),
                "bin",
                if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "java.exe"
                } else {
                    "java"
                },
            )
            .toString()

    private class ControlledProcess(
        private val exitOnDestroy: Boolean = true,
        private val exitOnDestroyAttempt: Int = 1,
        private val blockOutputCloseUntilDestroy: Boolean = false,
        initiallyAlive: Boolean = true,
        stdout: String = "",
    ) : Process() {
        private val alive = AtomicBoolean(initiallyAlive)
        private val destroyAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        private val destroyed = CountDownLatch(1)
        private val input = ByteArrayInputStream(stdout.toByteArray(StandardCharsets.UTF_8))
        private val error = ByteArrayInputStream(ByteArray(0))
        private val output =
            object : OutputStream() {
                private val delegate = ByteArrayOutputStream()

                override fun write(b: Int) {
                    delegate.write(b)
                }

                override fun close() {
                    if (blockOutputCloseUntilDestroy) {
                        destroyed.await(2, TimeUnit.SECONDS)
                    }
                    delegate.close()
                }
            }

        override fun getOutputStream(): OutputStream = output

        override fun getInputStream(): InputStream = input

        override fun getErrorStream(): InputStream = error

        override fun isAlive(): Boolean = alive.get()

        override fun waitFor(): Int {
            while (alive.get()) {
                Thread.sleep(5L)
            }
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!alive.get()) return true
            val deadline = System.nanoTime() + unit.toNanos(timeout)
            while (alive.get() && System.nanoTime() < deadline) {
                Thread.sleep(5L)
            }
            return !alive.get()
        }

        override fun exitValue(): Int {
            if (alive.get()) throw IllegalThreadStateException("still alive")
            return 0
        }

        override fun destroy() {
            val attempt = destroyAttempts.incrementAndGet()
            if (exitOnDestroy && attempt >= exitOnDestroyAttempt) {
                alive.set(false)
                destroyed.countDown()
            }
        }

        override fun descendants(): java.util.stream.Stream<ProcessHandle> =
            java.util.stream.Stream.empty()
    }
}
