package dev.sebastiano.spectre.cli.daemon

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** An index from `windows` must keep naming the same window while the session lasts. */
class AppWindowIndexTest {
    private var nativeOrder = listOf("10", "20")

    @Test
    fun `an index keeps its window when another window comes to the front`() {
        withSession { registry, session ->
            assertEquals(listOf("10", "20"), registry.ids(session))

            nativeOrder = listOf("20", "10")

            assertEquals(listOf("10", "20"), registry.ids(session))
            assertEquals("w10", registry.treeWindow(session, index = 0))
            assertEquals("w20", registry.treeWindow(session, index = 1))
        }
    }

    @Test
    fun `a new window is added last and a closed window leaves no gap`() {
        withSession { registry, session ->
            registry.ids(session)

            nativeOrder = listOf("30", "20", "10")
            assertEquals(listOf("10", "20", "30"), registry.ids(session))

            nativeOrder = listOf("30", "20")
            assertEquals(listOf("20", "30"), registry.ids(session))
        }
    }

    @Test
    fun `a window that comes back is added last`() {
        withSession { registry, session ->
            registry.ids(session)

            nativeOrder = listOf("20")
            assertEquals(listOf("20"), registry.ids(session))

            nativeOrder = listOf("10", "20")
            assertEquals(listOf("20", "10"), registry.ids(session))
        }
    }

    @Test
    fun `find counts windows like the window list does`() {
        withSession { registry, session ->
            registry.ids(session)

            val found =
                assertIs<DaemonResponse.AppNodes>(
                    registry.handle(DaemonRequest.FindAppNode(session, window = "0"))
                )

            assertEquals(listOf("w10/root"), found.nodes.map { it.key })
        }
    }

    @Test
    fun `find refuses an index that no window has`() {
        withSession { registry, session ->
            val response = registry.handle(DaemonRequest.FindAppNode(session, window = "7"))

            val error = assertIs<DaemonResponse.AccessibilityErrorResult>(response).error
            assertEquals(AccessibilityErrorCode.TargetNotFound, error.code)
        }
    }

    private fun DaemonSessionRegistry.ids(session: String): List<String?> {
        val windows =
            assertIs<DaemonResponse.AppWindows>(handle(DaemonRequest.Windows(session))).windows
        assertEquals(windows.indices.toList(), windows.map { it.index })
        return windows.map { it.nativeId }
    }

    private fun DaemonSessionRegistry.treeWindow(session: String, index: Int): String =
        assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                handle(DaemonRequest.AccessibilityTree(sessionId = session, windowIndex = index))
            )
            .snapshot
            .windows
            .single()
            .key

    private fun withSession(block: (DaemonSessionRegistry, String) -> Unit) {
        val backend =
            FakeAppSessionBackend(
                // The provider lists the windows in an order of its own.
                snapshotAction = { _, _, _, _, _ -> providerSnapshot(listOf("20", "10")) },
                windowsAction = { _, _ ->
                    AppSessionWindowList(
                        AppWindowDiscovery.Complete,
                        nativeOrder.mapIndexed { index, id ->
                            AppWindowSummary(index, nativeId = id, title = "Window $id")
                        },
                        emptyList(),
                    )
                },
            )
        DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = { backend },
            )
            .use { registry ->
                val opened = registry.handle(DaemonRequest.Open(44))
                block(registry, assertIs<DaemonResponse.Opened>(opened).sessionId)
            }
    }

    private fun providerSnapshot(ids: List<String>): AccessibilitySnapshotResponse {
        val bounds = AccessibilityRect(0, 0, 10, 10)
        return AccessibilitySnapshotResponse.Success(
            AccessibilitySnapshot(
                2,
                "os-accessibility",
                "2026-12-24T12:00:00Z",
                ids.map { AccessibilityWindow("w$it", "Window $it", bounds, BoundsSpace.Screen) },
                ids.map {
                    AccessibilityNode(
                        "w$it/root",
                        null,
                        null,
                        null,
                        "window",
                        "Window $it",
                        emptyList(),
                        null,
                        bounds,
                        true,
                    )
                },
            )
        )
    }
}
