@file:OptIn(ExperimentalSpectreAgentApi::class)

package dev.sebastiano.spectre.agent.launch

import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies that when a Gradle-ish client dies before any app JVM is discovered, [LaunchAndAttach]
 * attributes the failure to [LaunchStage.PROCESS_ALIVE] with captured stderr instead of blaming the
 * discovery name filter.
 */
class LaunchAndAttachGradleClientDeathTest {
    private val tempDir: Path = Files.createTempDirectory("spectre-launch-gradle-client-death-")

    @AfterTest
    fun cleanUp() {
        // Best-effort cleanup: on Windows, cmd.exe/ping.exe can briefly hold stdout/stderr handles
        // open after exit.
        runCatching { tempDir.toFile().deleteRecursively() }
    }

    @Test
    fun `gradle client exiting before app jvm discovery surfaces process exit and stderr`() {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val launcher = createFailingGradleLauncher(tempDir, windows)
        val captureDir = tempDir.resolve("capture")
        // Keep the script alive past PROCESS_ALIVE settle (~250ms), then exit before JVM_ATTACHABLE
        // expires so discovery observes client death without waiting out a multi-second budget.
        val jvmAttachableMs = if (windows) 2_500L else 1_000L

        val ex =
            assertFailsWith<ProcessExitedBeforeAttachException> {
                LaunchAndAttach.launch(
                    LaunchSpec(
                        command = listOf(launcher.toString(), ":app:run"),
                        captureDirectory = captureDir,
                        appJvmNameFilter = "NoSuchMainClass_issue208_client_death_test",
                        stageTimeouts =
                            LaunchStageTimeouts(
                                processAliveMs = 600L,
                                jvmAttachableMs = jvmAttachableMs,
                                agentBootstrapMs = 1_000L,
                                firstWindowMs = 1_000L,
                            ),
                    ),
                    warningSink = {},
                )
            }

        assertEquals(LaunchStage.PROCESS_ALIVE, ex.stage)
        assertEquals(EXIT_CODE, ex.exitCode)
        val stderrText =
            if (STDERR_MARKER in ex.stderrExcerpt) {
                ex.stderrExcerpt
            } else {
                Files.readString(ex.stderrPath)
            }
        assertTrue(
            STDERR_MARKER in stderrText,
            "Expected stderr marker '$STDERR_MARKER' in excerpt or ${ex.stderrPath}, got:\n$stderrText",
        )
        val message = ex.message.orEmpty()
        assertTrue(
            message.contains("Gradle client", ignoreCase = true) ||
                message.contains("app JVM", ignoreCase = true),
            "Expected message to mention Gradle client or app JVM, got: $message",
        )
        assertFalse(
            message.contains("nameFilter", ignoreCase = true),
            "Expected dead-client failure not to blame nameFilter, got: $message",
        )
        assertFalse(
            message.contains("JVM_ATTACHABLE", ignoreCase = true),
            "Expected dead-client failure not to report JVM_ATTACHABLE, got: $message",
        )
    }

    private fun createFailingGradleLauncher(dir: Path, windows: Boolean): Path =
        if (windows) {
            dir.resolve("gradlew.bat").also { script ->
                Files.writeString(
                    script,
                    "@echo off\r\n" +
                        "ping -n 2 127.0.0.1 >nul\r\n" +
                        "echo $STDERR_MARKER 1>&2\r\n" +
                        "exit /b $EXIT_CODE\r\n",
                )
            }
        } else {
            dir.resolve("gradlew").also { script ->
                Files.writeString(
                    script,
                    "#!/bin/sh\n" +
                        "sleep 0.45\n" +
                        "echo $STDERR_MARKER >&2\n" +
                        "exit $EXIT_CODE\n",
                )
                Files.setPosixFilePermissions(
                    script,
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
            }
        }

    private companion object {
        const val EXIT_CODE: Int = 42
        const val STDERR_MARKER: String = "spectre-gradle-client-death-stderr"
    }
}
