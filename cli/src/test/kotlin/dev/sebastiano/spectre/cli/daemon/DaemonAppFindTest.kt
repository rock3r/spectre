package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.ProviderFrameId
import dev.sebastiano.spectre.core.app.WindowBinding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DaemonAppFindTest {

    @Test
    fun `find returns every duplicate id match with decodable refs`() {
        val registry = registry()
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val found =
            assertIs<DaemonResponse.AppNodes>(
                registry.handle(
                    DaemonRequest.FindAppNode(sessionId = opened.sessionId, id = "opener")
                )
            )

        assertEquals(2, found.nodes.size)
        assertEquals(listOf("w0/opener", "w0/opener/0"), found.nodes.map { it.key })
        found.nodes.forEach { node ->
            val decoded = AppSnapshotRefCodec.decode(assertNotNull(node.ref))
            assertEquals("app-44-1", decoded.sessionId)
            assertEquals(1L, decoded.snapshotId)
            assertEquals(node.key, decoded.nodeKey)
            assertEquals(
                WindowBinding.ProviderFrame(ProviderFrameId("w0")),
                decoded.windowBinding,
            )
        }
    }

    @Test
    fun `find passes on the notes of the snapshot`() {
        val registry = registry(notes = listOf("may be incomplete"))
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val found =
            assertIs<DaemonResponse.AppNodes>(
                registry.handle(
                    DaemonRequest.FindAppNode(sessionId = opened.sessionId, id = "none")
                )
            )

        assertEquals(emptyList(), found.nodes)
        assertEquals(listOf("may be incomplete"), found.notes)
    }

    @Test
    fun `interleaved tree snapshots with the same key carry distinct refs`() {
        val registry = registry()
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val first =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )
        val second =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )

        val firstRoot = first.snapshot.nodes.first { it.key == "w0/opener" }
        val secondRoot = second.snapshot.nodes.first { it.key == "w0/opener" }
        assertNotEquals(firstRoot.ref, secondRoot.ref)
        assertEquals(1L, AppSnapshotRefCodec.decode(assertNotNull(firstRoot.ref)).snapshotId)
        assertEquals(2L, AppSnapshotRefCodec.decode(assertNotNull(secondRoot.ref)).snapshotId)
        assertEquals(
            "w0/opener",
            AppSnapshotRefCodec.decode(assertNotNull(secondRoot.ref)).nodeKey,
        )
    }

    @Test
    fun `find filters by role name state and window and keeps testTag untouched`() {
        val registry = registry()
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))

        val byName =
            assertIs<DaemonResponse.AppNodes>(
                registry.handle(
                    DaemonRequest.FindAppNode(
                        sessionId = opened.sessionId,
                        role = "button",
                        name = "Open",
                        states = listOf("enabled"),
                    )
                )
            )
        assertEquals(listOf("w0/opener"), byName.nodes.map { it.key })
        assertTrue(byName.nodes.all { it.ref != null })

        val byWindow =
            assertIs<DaemonResponse.AppNodes>(
                registry.handle(
                    DaemonRequest.FindAppNode(sessionId = opened.sessionId, window = "w0")
                )
            )
        assertEquals(3, byWindow.nodes.size)
        assertTrue(byWindow.nodes.all { it.ref != null })
    }

    @Test
    fun `find restricts partial error snapshots to the selected window`() {
        assertEquals(listOf("w1/root"), partialNodeKeysFor(window = "title:Second"))
        assertEquals(null, partialNodeKeysFor(window = "title:Absent"))
    }

    @Test
    fun `session window is matched by provider key and not by another window's title`() {
        val bounds = AccessibilityRect(0, 0, 10, 10)
        val snapshot =
            AccessibilitySnapshot(
                schemaVersion = 2,
                source = "os-accessibility",
                capturedAt = "now",
                windows =
                    listOf(
                        AccessibilityWindow("w0", "Main", bounds, BoundsSpace.Screen),
                        AccessibilityWindow("w1", "w0", bounds, BoundsSpace.Screen),
                    ),
                nodes =
                    listOf(
                        node("w0/root", null, "group", "Main root"),
                        node("w1/root", null, "group", "Other root"),
                    ),
            )
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = {
                    FakeAppSessionBackend(
                        snapshotAction = { _, _, _, _, _ ->
                            AccessibilitySnapshotResponse.Success(snapshot)
                        }
                    )
                },
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = "title:Main"))
            )
        val found =
            assertIs<DaemonResponse.AppNodes>(
                registry.handle(
                    DaemonRequest.FindAppNode(sessionId = opened.sessionId, role = "group")
                )
            )
        assertEquals(listOf("w0/root"), found.nodes.map { it.key })
    }

    private fun partialNodeKeysFor(window: String): List<String>? {
        val bounds = AccessibilityRect(0, 0, 10, 10)
        val partial =
            AccessibilitySnapshot(
                schemaVersion = 2,
                source = "os-accessibility",
                capturedAt = "now",
                windows =
                    listOf(
                        AccessibilityWindow("w0", "First", bounds, BoundsSpace.Screen),
                        AccessibilityWindow("w1", "Second", bounds, BoundsSpace.Screen),
                    ),
                nodes =
                    listOf(
                        node("w0/root", null, "group", "First root"),
                        node("w1/root", null, "group", "Second root"),
                    ),
            )
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = {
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
                },
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                registry.handle(DaemonRequest.Open(pid = 44, window = window))
            )
        val failure =
            assertIs<DaemonResponse.AccessibilityErrorResult>(
                registry.handle(
                    DaemonRequest.FindAppNode(sessionId = opened.sessionId, role = "group")
                )
            )
        assertEquals(AccessibilityErrorCode.LimitReached, failure.error.code)
        return failure.error.partialSnapshot?.nodes?.map { it.key }
    }

    private fun registry(notes: List<String> = emptyList()): DaemonSessionRegistry =
        DaemonSessionRegistry(
            hotReloadSessionFactory = { null },
            attachAutomator = { TestDaemonSessionAutomator() },
            appSessionBackendFactory = {
                FakeAppSessionBackend(
                    snapshotAction = { _, _, _, _, _ ->
                        AccessibilitySnapshotResponse.Success(
                            AccessibilitySnapshot(
                                schemaVersion = 2,
                                source = "os-accessibility",
                                capturedAt = "now",
                                windows =
                                    listOf(
                                        AccessibilityWindow(
                                            "w0",
                                            "Fixture",
                                            AccessibilityRect(0, 0, 100, 100),
                                            BoundsSpace.Screen,
                                        )
                                    ),
                                nodes =
                                    listOf(
                                        node("w0/opener", "opener", "button", "Open"),
                                        node("w0/root", null, "group", "Root"),
                                        node("w0/opener/0", "opener", "button", "Second"),
                                    ),
                                notes = notes,
                            )
                        )
                    }
                )
            },
        )

    private fun node(key: String, id: String?, role: String, name: String): AccessibilityNode =
        AccessibilityNode(
            key = key,
            parentKey = null,
            id = id,
            platformRole = "platform-$role",
            role = role,
            name = name,
            states = listOf("enabled"),
            value = null,
            bounds = AccessibilityRect(0, 0, 10, 10),
            onScreen = true,
        )

    private fun assertNotNull(value: String?): String = requireNotNull(value)
}
