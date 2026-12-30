@file:OptIn(ExperimentalSpectreAgentApi::class)

package dev.sebastiano.spectre.agent.launch

import com.sun.tools.attach.AgentLoadException
import com.sun.tools.attach.AttachNotSupportedException
import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * Deterministic unit coverage for exit-grace derivation and PROCESS_ALIVE vs AGENT_BOOTSTRAP
 * classification (#447, #454).
 */
class LaunchReadinessProcessExitGraceTest {
    @TempDir lateinit var tempDir: Path

    private val stdoutPath: Path
        get() = tempDir.resolve("stdout.log")

    private val stderrPath: Path
        get() = tempDir.resolve("stderr.log")

    private fun attachNotSupportedCause(): Throwable =
        RuntimeException(
            "VirtualMachine.attach(1234) failed: AttachNotSupportedException",
            AttachNotSupportedException("target not attachable"),
        )

    @Test
    fun `an already-dead process is reported without waiting`() {
        val process = FakeProcess(alive = false, exitCode = 1)

        val startNanos = System.nanoTime()
        val exited = LaunchReadiness.exitedWithinGrace(process, graceMs = 5_000L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue(exited)
        assertTrue(elapsedMs < 1_000L, "Expected immediate return, took ${elapsedMs}ms")
    }

    @Test
    fun `a process that exits inside the grace window counts as exited`() {
        val process =
            FakeProcess(
                alive = true,
                exitCode = 0,
                onWaitFor = { timeoutMs ->
                    assertEquals(200L, timeoutMs)
                    true
                },
            )

        assertTrue(LaunchReadiness.exitedWithinGrace(process, graceMs = 200L))
    }

    @Test
    fun `a process still running after the grace window does not count as exited`() {
        val process = FakeProcess(alive = true, exitCode = 0, onWaitFor = { false })

        assertFalse(LaunchReadiness.exitedWithinGrace(process, graceMs = 50L))
    }

    @Test
    fun `a bootstrap failure against a process that is still exiting is reported as PROCESS_ALIVE`() {
        val process =
            FakeProcess(
                alive = true,
                exitCode = 17,
                onWaitFor = { timeoutMs ->
                    assertEquals(1_000L, timeoutMs)
                    true
                },
            )

        val ex =
            assertFailsWith<ProcessExitedBeforeAttachException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = process,
                    gradleish = false,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = attachNotSupportedCause(),
                    graceMs = 1_000L,
                )
            }

        assertEquals(LaunchStage.PROCESS_ALIVE, ex.stage)
        assertEquals(17, ex.exitCode)
    }

    @Test
    fun `a bootstrap failure against a healthy process keeps stage AGENT_BOOTSTRAP`() {
        val process = FakeProcess(alive = true, exitCode = 0, onWaitFor = { false })

        val ex =
            assertFailsWith<LaunchAgentBootstrapException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = process,
                    gradleish = false,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = IllegalStateException("agent jar rejected"),
                    graceMs = 5_000L,
                )
            }

        assertEquals(LaunchStage.AGENT_BOOTSTRAP, ex.stage)
        assertEquals(0L, process.lastWaitTimeoutMs)
    }

    @Test
    fun `a gradle-ish launch keeps stage AGENT_BOOTSTRAP even when its client has exited`() {
        val process = FakeProcess(alive = false, exitCode = 0)

        val ex =
            assertFailsWith<LaunchAgentBootstrapException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = process,
                    gradleish = true,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = attachNotSupportedCause(),
                    graceMs = 5_000L,
                )
            }

        assertEquals(LaunchStage.AGENT_BOOTSTRAP, ex.stage)
    }

    @Test
    fun `the grace never outlives the caller's bootstrap-stage budget`() {
        val cause = attachNotSupportedCause()
        assertEquals(0L, LaunchReadiness.exitGraceMs(0L, cause))
        assertEquals(0L, LaunchReadiness.exitGraceMs(-500L, cause))
        assertEquals(120L, LaunchReadiness.exitGraceMs(120L, cause))
    }

    @Test
    fun `a no-live-agent failure spends remaining bootstrap budget rather than the 2s cap`() {
        assertEquals(60_000L, LaunchReadiness.exitGraceMs(60_000L, attachNotSupportedCause()))
    }

    @Test
    fun `PROCESS_EXIT_GRACE_MS is not raised`() {
        assertEquals(2_000L, LaunchReadiness.PROCESS_EXIT_GRACE_MS)
    }

    @Test
    fun `a process that exits after 2s but inside remaining bootstrap budget is PROCESS_ALIVE`() {
        val cause = attachNotSupportedCause()
        val remainingBudgetMs = 5_000L
        val graceMs = LaunchReadiness.exitGraceMs(remainingBudgetMs, cause)
        assertTrue(graceMs > LaunchReadiness.PROCESS_EXIT_GRACE_MS)
        assertTrue(graceMs <= remainingBudgetMs)

        // Simulate a slow exit that happens past the legacy 2s cap without burning real wall time.
        var observedWaitMs: Long? = null
        val process =
            FakeProcess(
                alive = true,
                exitCode = 23,
                onWaitFor = { timeoutMs ->
                    observedWaitMs = timeoutMs
                    timeoutMs > LaunchReadiness.PROCESS_EXIT_GRACE_MS
                },
            )

        val ex =
            assertFailsWith<ProcessExitedBeforeAttachException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = process,
                    gradleish = false,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = cause,
                    graceMs = graceMs,
                )
            }

        assertEquals(graceMs, observedWaitMs)
        assertEquals(LaunchStage.PROCESS_ALIVE, ex.stage)
        assertEquals(23, ex.exitCode)
    }

    @Test
    fun `an ordinary AgentLoadException does not spend remaining bootstrap budget`() {
        val cause = AgentLoadException("agent library failed to init")
        assertEquals(0L, LaunchReadiness.exitGraceMs(5_000L, cause))
    }

    @Test
    fun `AgentLoadException that indicates a dying target spends remaining bootstrap budget`() {
        val cause = AgentLoadException("Target VM did not respond")
        assertEquals(5_000L, LaunchReadiness.exitGraceMs(5_000L, cause))
    }

    @Test
    fun `dynamic-agent-loading-disabled against a still-live process stays AGENT_BOOTSTRAP without waiting`() {
        val dynamicDisabled =
            RuntimeException(
                "The target JVM does not allow dynamic agent loading. Restart it with " +
                    "`-XX:+EnableDynamicAgentLoading` and retry the attach.",
                AgentLoadException("Dynamic agent loading is not enabled"),
            )
        assertEquals(0L, LaunchReadiness.exitGraceMs(5_000L, dynamicDisabled))

        val process = FakeProcess(alive = true, exitCode = 0, onWaitFor = { false })
        val startNanos = System.nanoTime()
        val ex =
            assertFailsWith<LaunchAgentBootstrapException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = process,
                    gradleish = false,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = dynamicDisabled,
                    graceMs = 5_000L,
                )
            }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertEquals(LaunchStage.AGENT_BOOTSTRAP, ex.stage)
        assertEquals(0L, process.lastWaitTimeoutMs)
        assertTrue(elapsedMs < 1_000L, "Expected prompt failure, took ${elapsedMs}ms")
    }

    @Test
    fun `an exhausted budget still reclassifies a process that has already exited`() {
        val cause = attachNotSupportedCause()
        assertEquals(0L, LaunchReadiness.exitGraceMs(0L, cause))
        val deadProcess = FakeProcess(alive = false, exitCode = 9)

        val ex =
            assertFailsWith<ProcessExitedBeforeAttachException> {
                LaunchReadiness.bootstrapFailureOrProcessExit(
                    process = deadProcess,
                    gradleish = false,
                    attachedPid = 1234L,
                    stdoutPath = stdoutPath,
                    stderrPath = stderrPath,
                    cause = cause,
                    graceMs = 0L,
                )
            }

        assertEquals(LaunchStage.PROCESS_ALIVE, ex.stage)
        assertEquals(9, ex.exitCode)
    }

    private class FakeProcess(
        @Volatile private var alive: Boolean,
        private val exitCode: Int,
        private val onWaitFor: (Long) -> Boolean = { false },
    ) : Process() {
        var waitForCalls: Int = 0
            private set

        var lastWaitTimeoutMs: Long? = null
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun isAlive(): Boolean = alive

        override fun waitFor(): Int {
            alive = false
            return exitCode
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waitForCalls++
            val timeoutMs = unit.toMillis(timeout)
            lastWaitTimeoutMs = timeoutMs
            if (!alive) return true
            val exited = onWaitFor(timeoutMs)
            if (exited) alive = false
            return exited
        }

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("process still alive")
            return exitCode
        }

        override fun destroy() {
            alive = false
        }
    }
}
