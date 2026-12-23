package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.ActionEffect
import dev.sebastiano.spectre.core.app.ActionOutcome
import dev.sebastiano.spectre.core.app.ActionSideEffect
import dev.sebastiano.spectre.core.app.ActionSubmission
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonActTest {

    @Test
    fun `tree ref round trips through act to the exact snapshot and node`() {
        val calls = mutableListOf<List<Any?>>()
        val registry =
            registry(
                actAction = { snapshotId, nodeKey, action, value, _ ->
                    calls += listOf(snapshotId, nodeKey, action, value)
                    ActionOutcome(ActionSubmission.Complete, ActionEffect.Observed)
                }
            )
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))
        val tree =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )
        val ref = assertNotNull(tree.snapshot.nodes.first { it.key == "w0/opener" }.ref)

        val acted =
            assertIs<DaemonResponse.Acted>(
                registry.handle(
                    DaemonRequest.Act(opened.sessionId, ref, "toggle", "on", timeoutMs = 900)
                )
            )

        assertEquals("accessibility-action", acted.mechanism)
        assertEquals("complete", acted.submission)
        assertEquals("observed", acted.effect)
        assertEquals(listOf(1L, "w0/opener", "toggle", "on"), calls.single())
    }

    @Test
    fun `every outcome and side effect maps onto the wire response`() {
        val outcomes =
            listOf(
                ActionOutcome(ActionSubmission.None, ActionEffect.NotChecked),
                ActionOutcome(ActionSubmission.Partial, ActionEffect.NotObserved),
                ActionOutcome(ActionSubmission.Unknown, ActionEffect.NotChecked),
                ActionOutcome(
                    ActionSubmission.Complete,
                    ActionEffect.Observed,
                    listOf(
                        ActionSideEffect.Activation,
                        ActionSideEffect.FocusChange,
                        ActionSideEffect.CleanupFailed("cleanup broke"),
                    ),
                ),
            )
        var index = 0
        val registry =
            registry(
                actAction = { _, _, _, _, _ -> outcomes[index++.coerceAtMost(outcomes.lastIndex)] }
            )
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))
        val tree =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                registry.handle(DaemonRequest.AccessibilityTree(sessionId = opened.sessionId))
            )
        val ref = assertNotNull(tree.snapshot.nodes.first().ref)

        val responses =
            outcomes.indices.map {
                assertIs<DaemonResponse.Acted>(
                    registry.handle(DaemonRequest.Act(opened.sessionId, ref, "press"))
                )
            }

        assertEquals(
            listOf("none", "partial", "unknown", "complete"),
            responses.map { it.submission },
        )
        assertEquals(
            listOf("not-checked", "not-observed", "not-checked", "observed"),
            responses.map { it.effect },
        )
        assertEquals(
            listOf("activation", "focus-change", "cleanup-failed"),
            responses.last().sideEffects.map { it.kind },
        )
        assertEquals("cleanup broke", responses.last().sideEffects.last().detail)
    }

    @Test
    fun `foreign or invalid refs and backend staleness fail closed`() {
        val registry = registry(actAction = { _, _, _, _, _ -> error("must not dispatch") })
        val opened = assertIs<DaemonResponse.Opened>(registry.handle(DaemonRequest.Open(44)))
        val invalid =
            assertIs<DaemonResponse.Error>(
                registry.handle(DaemonRequest.Act(opened.sessionId, "not-a-ref", "press"))
            )
        assertEquals(AppSessionErrorCode.StaleRef.wireName, invalid.category)

        val foreignRef =
            AppSnapshotRefCodec.encode(
                dev.sebastiano.spectre.core.app.SnapshotRef(
                    sessionId = "app-99-1",
                    windowBinding =
                        dev.sebastiano.spectre.core.app.WindowBinding.ProviderFrame(
                            dev.sebastiano.spectre.core.app.ProviderFrameId("w0")
                        ),
                    snapshotId = 1,
                    nodeKey = "w0/opener",
                )
            )
        val foreign =
            assertIs<DaemonResponse.Error>(
                registry.handle(DaemonRequest.Act(opened.sessionId, foreignRef, "press"))
            )
        assertEquals(AppSessionErrorCode.StaleRef.wireName, foreign.category)

        val staleRegistry =
            registry(
                actAction = { _, _, _, _, _ ->
                    throw AppSessionException(AppSessionErrorCode.StaleNode, "element is defunct")
                }
            )
        val staleOpened =
            assertIs<DaemonResponse.Opened>(staleRegistry.handle(DaemonRequest.Open(44)))
        val staleTree =
            assertIs<DaemonResponse.AccessibilitySnapshotResult>(
                staleRegistry.handle(
                    DaemonRequest.AccessibilityTree(sessionId = staleOpened.sessionId)
                )
            )
        val staleRef = assertNotNull(staleTree.snapshot.nodes.first().ref)
        val stale =
            assertIs<DaemonResponse.Error>(
                staleRegistry.handle(DaemonRequest.Act(staleOpened.sessionId, staleRef, "press"))
            )
        assertEquals(AppSessionErrorCode.StaleNode.wireName, stale.category)
        assertTrue(stale.message.contains("defunct"))
    }

    private fun registry(
        actAction: (Long, String, String, String?, Long) -> ActionOutcome
    ): DaemonSessionRegistry =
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
                                        AccessibilityNode(
                                            key = "w0/opener",
                                            parentKey = null,
                                            id = "opener",
                                            platformRole = "AXButton",
                                            role = "button",
                                            name = "Open",
                                            states = listOf("enabled"),
                                            value = null,
                                            bounds = AccessibilityRect(0, 0, 10, 10),
                                            onScreen = true,
                                        )
                                    ),
                            )
                        )
                    },
                    actAction = actAction,
                )
            },
        )

    private fun assertNotNull(value: String?): String = requireNotNull(value)
}
