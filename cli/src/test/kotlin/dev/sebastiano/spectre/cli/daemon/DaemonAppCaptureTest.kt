package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.PinnedProcess
import dev.sebastiano.spectre.recording.RecordingHandle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonAppCaptureTest {

    @Test
    fun `app screenshot and recording fail loudly without a native window binding`() {
        val backend =
            FakeAppSessionBackend(
                windowsAction = { _, _ ->
                    AppSessionWindowList(
                        AppWindowDiscovery.Partial,
                        listOf(
                            AppWindowSummary(
                                index = 0,
                                providerKey = "w0",
                                title = "Wayland",
                                bindings = listOf("provider-frame"),
                            )
                        ),
                        listOf("discovery is partial"),
                    )
                }
            )
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = { backend },
            )
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val shot =
            assertIs<DaemonResponse.Error>(
                registry.handle(DaemonRequest.Screenshot(opened.sessionId))
            )
        assertEquals(AppSessionErrorCode.UnsupportedForBinding.wireName, shot.category)

        val record =
            assertIs<DaemonResponse.Error>(
                registry.handle(DaemonRequest.StartRecording(opened.sessionId))
            )
        assertEquals(AppSessionErrorCode.UnsupportedForBinding.wireName, record.category)
    }

    @Test
    fun `app screenshot rejects a surface id instead of capturing another window`() {
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = { FakeAppSessionBackend() },
            )
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val shot =
            assertIs<DaemonResponse.Error>(
                registry.handle(DaemonRequest.Screenshot(opened.sessionId, surfaceId = "popup"))
            )

        assertEquals(AppSessionErrorCode.UnsupportedForBinding.wireName, shot.category)
        assertContains(shot.message, "surface")
    }

    @Test
    fun `recordings from another recorder use the shared capture directory and ledger`() {
        val ledger = CaptureLedger(Files.createTempDirectory("app-ledger-").resolve("ledger.jsonl"))
        val recording =
            DaemonSessionRecording(
                sessionId = "app-44-1",
                targetPid = 44,
                windowIdentities = { emptyList() },
                ledger = ledger,
                requireScreenCaptureAccess = {},
            )
        val output =
            Path.of(
                recording.startWith(null) { destination ->
                    Files.write(destination, byteArrayOf(1, 2, 3))
                    object : RecordingHandle {
                        override val isStopped = false
                        override val output = destination

                        override fun stop() = Unit
                    }
                }
            )
        try {
            assertTrue(output.startsWith(CaptureLifecycle.defaultCapturesRoot()))
            recording.stop(liveSessionIds = emptySet())
            val entry = ledger.listExisting().single()
            assertEquals("app-44-1", entry.sessionId)
            assertEquals(output.parent.toString(), entry.path)
        } finally {
            output.parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cancelling the helper keeps the recording until it is finalized`() {
        val stops = mutableListOf<String>()
        val recording =
            DaemonSessionRecording(
                sessionId = "app-44-1",
                targetPid = 44,
                windowIdentities = { emptyList() },
                requireScreenCaptureAccess = {},
            )
        val output = Files.createTempFile("app-recording-", ".mp4")
        recording.startWith(output.toString()) { destination ->
            object : RecordingHandle {
                override val isStopped = false
                override val output = destination

                override fun stop() {
                    stops += "recording"
                    error("encoder failed")
                }
            }
        }
        val automator =
            AppSessionAutomator(
                sessionId = "app-44-1",
                pinnedProcess = PinnedProcess(44, "start"),
                backend = FakeAppSessionBackend(closeAction = { stops += "helper" }),
                windowSelector = null,
                recording = recording,
            )
        try {
            automator.cancelHelper()
            assertEquals(listOf("helper"), stops)
            assertTrue(automator.recordingStatus().active)

            assertFailsWith<IOException> { automator.finalizeRecording(setOf("pid-7")) }
            automator.close()
            assertEquals(listOf("helper", "recording"), stops)
        } finally {
            Files.deleteIfExists(output)
        }
    }
}
