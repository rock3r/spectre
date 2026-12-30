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
import kotlin.test.assertTrue

/**
 * Verifies #386 diagnostics when a Gradle-ish client remains alive past `jvmAttachableMs` with no
 * matching app JVM discovered.
 */
class LaunchAndAttachJvmAttachableTimeoutTest {
    private val tempDir: Path = Files.createTempDirectory("spectre-launch-jvm-attach-timeout-")

    @AfterTest
    fun cleanUp() {
        // Best-effort cleanup: on Windows, killed cmd.exe/ping.exe descendants can briefly hold
        // stdout/stderr handles open after LaunchAndAttach teardown returns.
        runCatching { tempDir.toFile().deleteRecursively() }
    }

    @Test
    fun `live gradle client without matching app jvm throws actionable jvm attachable timeout`() {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val launcher = createSleepingGradleLauncher(tempDir, windows)
        val captureDir = tempDir.resolve("capture")
        val nameFilter = "NoSuchMainClass_issue386_timeout_test"
        val jvmAttachableMs = 300L

        val ex =
            assertFailsWith<JvmNotAttachableException> {
                LaunchAndAttach.launch(
                    LaunchSpec(
                        command = listOf(launcher.toString(), ":app:run"),
                        captureDirectory = captureDir,
                        appJvmNameFilter = nameFilter,
                        stageTimeouts =
                            LaunchStageTimeouts(
                                processAliveMs = 350L,
                                jvmAttachableMs = jvmAttachableMs,
                                agentBootstrapMs = 1_000L,
                                firstWindowMs = 1_000L,
                            ),
                    ),
                    warningSink = {},
                )
            }

        assertEquals(LaunchStage.JVM_ATTACHABLE, ex.stage)
        assertEquals(jvmAttachableMs, ex.timeoutMs)
        val message = ex.message.orEmpty()
        assertTrue("JVM_ATTACHABLE" in message, "Expected JVM_ATTACHABLE in message: $message")
        assertTrue(
            jvmAttachableMs.toString() in message ||
                formatWithUnderscores(jvmAttachableMs) in message,
            "Expected timeout $jvmAttachableMs in message: $message",
        )
        assertTrue(
            nameFilter in message || "nameFilter" in message,
            "Expected nameFilter '$nameFilter' in message: $message",
        )
        assertTrue(
            message.contains("prod-like", ignoreCase = true) ||
                message.contains("java -jar", ignoreCase = true) ||
                message.contains("installDist", ignoreCase = true),
            "Expected non-Gradle launch guidance in message: $message",
        )
        assertTrue(
            message.contains("app-name", ignoreCase = true) ||
                message.contains("--app-name", ignoreCase = true) ||
                message.contains("nameFilter", ignoreCase = true),
            "Expected app-name guidance in message: $message",
        )
        assertTrue(
            "[spectre-launch-discovery]" in message,
            "Expected last-poll discovery snapshot in message: $message",
        )
    }

    private fun createSleepingGradleLauncher(dir: Path, windows: Boolean): Path =
        if (windows) {
            dir.resolve("gradlew.bat").also { script ->
                Files.writeString(
                    script,
                    "@echo off\r\n" + "ping -n 11 127.0.0.1 >nul\r\n" + "exit /b 0\r\n",
                )
            }
        } else {
            dir.resolve("gradlew").also { script ->
                Files.writeString(script, "#!/bin/sh\n" + "sleep 10\n")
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

    private fun formatWithUnderscores(value: Long): String =
        value.toString().reversed().chunked(3).joinToString("_").reversed()
}
