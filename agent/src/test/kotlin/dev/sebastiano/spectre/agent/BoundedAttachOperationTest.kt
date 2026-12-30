@file:OptIn(ExperimentalSpectreAgentApi::class)

package dev.sebastiano.spectre.agent

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests [BoundedAttachOperation] with real OS pipes/processes for deadlock, reaping, and
 * interruption boundaries, and controlled [Process] doubles for pure output/exit handling.
 */
class BoundedAttachOperationTest {
    @Test
    fun `output larger than pipe capacity cannot deadlock`() {
        val output =
            BoundedAttachOperation.run(
                command = fixtureCommand("large-stdout"),
                timeoutMs = 5_000L,
                targetAlive = { true },
            )

        assertEquals(LARGE_OUTPUT_BYTES, output.length)
    }

    @Test
    fun `successful output is returned`() {
        val output =
            BoundedAttachOperation.run(
                command = listOf("controlled"),
                timeoutMs = 1_000L,
                targetAlive = { true },
                startProcess = { ControlledProcess(stdout = "ordinary-result\n", exitCode = 0) },
            )

        assertEquals("ordinary-result", output)
    }

    @Test
    fun `primary failure retains helper diagnostics`() {
        val ex =
            assertFailsWith<SpectreAttachException> {
                BoundedAttachOperation.run(
                    command = listOf("controlled"),
                    timeoutMs = 1_000L,
                    targetAlive = { true },
                    startProcess = { ControlledProcess(stderr = "diagnostic", exitCode = 7) },
                )
            }

        assertTrue(
            ex.message.orEmpty().contains("diagnostic"),
            "Expected helper diagnostic in message: ${ex.message}",
        )
    }

    @Test
    fun `string launch error is preserved`() {
        val ex =
            assertFailsWith<IOException> {
                BoundedAttachOperation.run(
                    command = listOf("/nonexistent/spectre-attach-helper-binary-missing"),
                    timeoutMs = 1_000L,
                    targetAlive = { true },
                )
            }

        assertTrue(!ex.message.isNullOrBlank(), "Expected non-blank launch error message")
    }

    @Test
    fun `timeout reaps helper without killing target`() {
        val target = ProcessBuilder(fixtureCommand("sleep")).start()
        val helperRef = AtomicReference<Process?>()
        val timeoutMs = 250L
        try {
            assertTrue(target.isAlive)
            val ex =
                assertFailsWith<SpectreAttachException> {
                    BoundedAttachOperation.run(
                        command = fixtureCommand("sleep"),
                        timeoutMs = timeoutMs,
                        targetAlive = { target.isAlive },
                        startProcess = { cmd ->
                            ProcessBuilder(cmd).start().also { helperRef.set(it) }
                        },
                    )
                }

            assertTrue(
                ex.message.orEmpty().contains("did not complete within ${timeoutMs}ms"),
                "Unexpected timeout message: ${ex.message}",
            )
            val ownedHelper = assertNotNull(helperRef.get())
            assertFalse(ownedHelper.isAlive, "Timed-out helper should be reaped")
            assertTrue(target.isAlive, "Unrelated target process must remain alive")
        } finally {
            target.destroyForcibly()
            target.waitFor(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `interrupt is structured restored and leaves no reader thread`() {
        val helperStarted = CountDownLatch(1)
        val helperRef = AtomicReference<Process?>()
        val failureRef = AtomicReference<Throwable?>()
        val interruptPreserved = AtomicReference<Boolean>(false)

        val worker =
            Thread(
                {
                    try {
                        BoundedAttachOperation.run(
                            command = fixtureCommand("sleep"),
                            timeoutMs = 5_000L,
                            targetAlive = { true },
                            startProcess = { cmd ->
                                ProcessBuilder(cmd).start().also {
                                    helperRef.set(it)
                                    helperStarted.countDown()
                                }
                            },
                        )
                    } catch (ex: Throwable) {
                        failureRef.set(ex)
                        interruptPreserved.set(Thread.currentThread().isInterrupted)
                    }
                },
                "bounded-attach-interrupt-worker",
            )
        worker.start()

        assertTrue(helperStarted.await(5, TimeUnit.SECONDS), "Helper process did not start")
        worker.interrupt()
        worker.join(5_000L)
        assertFalse(worker.isAlive, "Worker thread did not exit after interrupt")

        val failure = assertIs<SpectreAttachException>(failureRef.get())
        assertIs<InterruptedException>(failure.cause)
        assertTrue(interruptPreserved.get(), "Worker thread interrupt flag must be restored")
        val helper = assertNotNull(helperRef.get())
        assertFalse(helper.isAlive, "Helper process must be reaped after interrupt")
        val strayReaders =
            Thread.getAllStackTraces().keys.filter {
                it.isAlive && it.name.startsWith("spectre-attach-helper-")
            }
        assertTrue(
            strayReaders.isEmpty(),
            "Expected no live attach reader threads, found: ${strayReaders.map(Thread::getName)}",
        )
    }

    private fun fixtureCommand(mode: String): List<String> =
        listOf(
            javaExecutable(),
            "-cp",
            System.getProperty("java.class.path"),
            BoundedAttachOperationFixture::class.java.name,
            mode,
        )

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
        stdout: String = "",
        stderr: String = "",
        private val exitCode: Int = 0,
    ) : Process() {
        private val out = ByteArrayOutputStream()
        private val err = ByteArrayInputStream(stderr.toByteArray(StandardCharsets.UTF_8))
        private val input = ByteArrayInputStream(stdout.toByteArray(StandardCharsets.UTF_8))

        override fun getOutputStream(): OutputStream = out

        override fun getInputStream(): InputStream = input

        override fun getErrorStream(): InputStream = err

        override fun isAlive(): Boolean = false

        override fun waitFor(): Int = exitCode

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

        override fun exitValue(): Int = exitCode

        override fun destroy(): Unit = Unit
    }

    private companion object {
        const val LARGE_OUTPUT_BYTES: Int = 131_072
    }
}

object BoundedAttachOperationFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.first()) {
            "large-stdout" -> {
                System.out.write(ByteArray(131_072) { 'x'.code.toByte() })
                System.out.flush()
            }
            "sleep" -> TimeUnit.SECONDS.sleep(30)
            else -> error("Unknown fixture mode: ${args.first()}")
        }
    }
}
