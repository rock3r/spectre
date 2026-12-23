package dev.sebastiano.spectre.cli.daemon

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonAppWindowTest {
    @Test
    fun `Wayland provider key resolves equal-title equal-bounds windows by index`() {
        val snapshotWindows =
            listOf(
                AccessibilityWindow(
                    "w0",
                    "Same",
                    AccessibilityRect(0, 0, 100, 100),
                    BoundsSpace.Window,
                ),
                AccessibilityWindow(
                    "w1",
                    "Same",
                    AccessibilityRect(0, 0, 100, 100),
                    BoundsSpace.Window,
                ),
            )
        val providerWindows =
            listOf(
                AppWindowSummary(
                    index = 0,
                    providerKey = "w0",
                    title = "Same",
                    outerFrame = AccessibilityRect(0, 0, 100, 100),
                    contentFrame = AccessibilityRect(0, 0, 100, 100),
                    boundsSpace = "window",
                    bindings = listOf("provider-frame"),
                ),
                AppWindowSummary(
                    index = 1,
                    providerKey = "w1",
                    title = "Same",
                    outerFrame = AccessibilityRect(0, 0, 100, 100),
                    contentFrame = AccessibilityRect(0, 0, 100, 100),
                    boundsSpace = "window",
                    bindings = listOf("provider-frame"),
                ),
            )
        val backend =
            FakeAppSessionBackend(
                snapshotAction = { _, _, _, _, _ ->
                    AccessibilitySnapshotResponse.Success(
                        snapshot(
                            windows = snapshotWindows,
                            nodes = listOf(node("w0/root", null), node("w1/root", null)),
                        )
                    )
                },
                windowsAction = { _, _ ->
                    AppSessionWindowList(
                        AppWindowDiscovery.Partial,
                        providerWindows,
                        listOf("discovery is partial"),
                    )
                },
            )
        val (registry, _) = fixture(backend)
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "1"))
            )
        val result =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )
        assertEquals(listOf("w1"), result.snapshot.windows.map { it.key })
    }

    @Test
    fun `native id and index selectors resolve through native windows to provider windows`() {
        val snapshotWindows =
            listOf(
                AccessibilityWindow(
                    "w0",
                    "Second",
                    AccessibilityRect(0, 0, 20, 20),
                    BoundsSpace.Screen,
                ),
                AccessibilityWindow(
                    "w1",
                    "First",
                    AccessibilityRect(0, 0, 10, 10),
                    BoundsSpace.Screen,
                ),
            )
        val nativeWindows =
            listOf(
                AppWindowSummary(
                    index = 0,
                    nativeId = "99",
                    title = "First",
                    outerFrame = AccessibilityRect(0, 0, 10, 10),
                    contentFrame = AccessibilityRect(0, 0, 10, 10),
                ),
                AppWindowSummary(
                    index = 1,
                    nativeId = "100",
                    title = "Second",
                    outerFrame = AccessibilityRect(0, 0, 20, 20),
                    contentFrame = AccessibilityRect(0, 0, 20, 20),
                ),
            )
        val backend =
            FakeAppSessionBackend(
                snapshotAction = { _, _, _, _, _ ->
                    AccessibilitySnapshotResponse.Success(
                        snapshot(
                            windows = snapshotWindows,
                            nodes =
                                listOf(
                                    node("w0/root", null),
                                    node("w1/root", null),
                                ),
                        )
                    )
                },
                windowsAction = { _, _ ->
                    AppSessionWindowList(AppWindowDiscovery.Complete, nativeWindows, emptyList())
                },
            )
        val (registry, _) = fixture(backend)

        val byId =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "id:100"))
            )
        val byIdResult =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = byId.sessionId))
            )
        assertEquals(listOf("w0"), byIdResult.snapshot.windows.map { it.key })

        val byIndex =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "0"))
            )
        val byIndexResult =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = byIndex.sessionId))
            )
        assertEquals(listOf("w1"), byIndexResult.snapshot.windows.map { it.key })
    }

    @Test
    fun `ambiguous title selector lists the candidate windows`() {
        val (registry, _) =
            fixture(
                FakeAppSessionBackend(
                    snapshotAction = { _, _, _, _, _ ->
                        AccessibilitySnapshotResponse.Success(
                            snapshot(
                                windows =
                                    listOf(
                                        AccessibilityWindow(
                                            "w0",
                                            "Same",
                                            AccessibilityRect(0, 0, 10, 10),
                                            BoundsSpace.Screen,
                                        ),
                                        AccessibilityWindow(
                                            "w1",
                                            "Same",
                                            AccessibilityRect(0, 0, 20, 20),
                                            BoundsSpace.Screen,
                                        ),
                                    )
                            )
                        )
                    }
                )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "Same"))
            )

        val response =
            registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))

        val failure = assertIs<DaemonResponse.AccessibilityErrorResult>(response)
        assertEquals(AccessibilityErrorCode.TargetNotFound, failure.error.code)
        assertTrue(failure.error.message.contains("w0"))
        assertTrue(failure.error.message.contains("w1"))
        assertTrue(failure.error.message.contains("Same"))
    }

    @Test
    fun `partial error snapshots are restricted to the selected window`() {
        val partial =
            snapshot(
                windows =
                    listOf(
                        AccessibilityWindow(
                            "w0",
                            "First",
                            AccessibilityRect(0, 0, 10, 10),
                            BoundsSpace.Screen,
                        ),
                        AccessibilityWindow(
                            "w1",
                            "Second",
                            AccessibilityRect(0, 0, 20, 20),
                            BoundsSpace.Screen,
                        ),
                    ),
                nodes =
                    listOf(
                        node("w0/root", null),
                        node("w1/root", null),
                        node("w1/child", "w1/root"),
                    ),
            )
        val (registry, _) =
            fixture(
                FakeAppSessionBackend(
                    snapshotAction = { _, _, _, _, _ ->
                        AccessibilitySnapshotResponse.Failure(
                            AccessibilityError(
                                AccessibilityErrorCode.LimitReached,
                                "limit reached",
                                partialSnapshot = partial,
                            )
                        )
                    }
                )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "title:Second"))
            )

        val failure =
            assertIs<DaemonResponse.AccessibilityErrorResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )

        assertEquals(AccessibilityErrorCode.LimitReached, failure.error.code)
        val filtered = failure.error.partialSnapshot
        assertEquals(listOf("w1"), filtered?.windows?.map { it.key })
        assertEquals(listOf("w1/root", "w1/child"), filtered?.nodes?.map { it.key })
    }

    @Test
    fun `partial error omits partial data when the selected window is absent`() {
        val partial =
            snapshot(
                windows =
                    listOf(
                        AccessibilityWindow(
                            "w0",
                            "First",
                            AccessibilityRect(0, 0, 10, 10),
                            BoundsSpace.Screen,
                        )
                    ),
                nodes = listOf(node("w0/root", null)),
            )
        val (registry, _) =
            fixture(
                FakeAppSessionBackend(
                    snapshotAction = { _, _, _, _, _ ->
                        AccessibilitySnapshotResponse.Failure(
                            AccessibilityError(
                                AccessibilityErrorCode.LimitReached,
                                "limit reached",
                                partialSnapshot = partial,
                            )
                        )
                    }
                )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "title:Second"))
            )

        val failure =
            assertIs<DaemonResponse.AccessibilityErrorResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )

        assertEquals(AccessibilityErrorCode.LimitReached, failure.error.code)
        assertEquals(null, failure.error.partialSnapshot)
    }

    @Test
    fun `app session windows returns bindings and a partial Wayland marker`() {
        val (registry, _) =
            fixture(
                FakeAppSessionBackend(
                    windowsAction = { _, _ ->
                        AppSessionWindowList(
                            discovery = AppWindowDiscovery.Partial,
                            windows =
                                listOf(
                                    AppWindowSummary(
                                        index = 0,
                                        nativeId = null,
                                        title = "Rune",
                                        outerFrame = AccessibilityRect(0, 0, 640, 480),
                                        contentFrame = AccessibilityRect(0, 0, 640, 480),
                                        scale = null,
                                        display = null,
                                        boundsSpace = "window",
                                        bindings = listOf("provider-frame"),
                                    )
                                ),
                            notes = listOf("discovery is partial: no compositor window list"),
                        )
                    }
                )
            )
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))
        val response = registry.handle(DaemonRequest.Windows(opened.sessionId))
        val windows = assertIs<DaemonResponse.AppWindows>(response)
        assertEquals(AppWindowDiscovery.Partial, windows.discovery)
        assertEquals(listOf("provider-frame"), windows.windows.single().bindings)
        assertTrue(windows.notes.single().contains("partial"))
    }

    private fun fixture(
        backend: FakeAppSessionBackend
    ): Pair<DaemonSessionRegistry, FakeAppSessionBackend> {
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = { backend },
            )
        return registry to backend
    }

    private fun snapshot(
        windows: List<AccessibilityWindow>,
        nodes: List<AccessibilityNode> = emptyList(),
    ) =
        AccessibilitySnapshot(
            schemaVersion = 2,
            source = "os-accessibility",
            capturedAt = "2026-11-25T12:34:56Z",
            windows = windows,
            nodes = nodes,
        )

    private fun node(key: String, parentKey: String?) =
        AccessibilityNode(
            key = key,
            parentKey = parentKey,
            id = null,
            platformRole = null,
            role = "group",
            name = key,
            states = emptyList(),
            value = null,
            bounds = AccessibilityRect(0, 0, 10, 10),
            onScreen = true,
        )
}
