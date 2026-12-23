package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
}
