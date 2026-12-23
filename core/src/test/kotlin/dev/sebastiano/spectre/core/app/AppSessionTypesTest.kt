package dev.sebastiano.spectre.core.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class AppSessionTypesTest {

    @Test
    fun `pinned process keeps a positive pid and non-blank start identity`() {
        val process = PinnedProcess(pid = 42, startIdentity = "start-ticks-123")

        assertEquals(42, process.pid)
        assertEquals("start-ticks-123", process.startIdentity)
        assertFailsWith<IllegalArgumentException> { PinnedProcess(0, "start") }
        assertFailsWith<IllegalArgumentException> { PinnedProcess(-1, "start") }
        assertFailsWith<IllegalArgumentException> { PinnedProcess(42, " ") }
    }

    @Test
    fun `native window ids preserve each platform identity`() {
        val mac = NativeWindowId.MacOs(cgWindowId = 99)
        val windows = NativeWindowId.Windows(hwnd = -1L)
        val x11 = NativeWindowId.X11(xid = 7)

        assertEquals(99, mac.cgWindowId)
        assertEquals(-1L, windows.hwnd)
        assertEquals(7, x11.xid)
        assertNotEquals<NativeWindowId>(mac, windows)
        assertFailsWith<IllegalArgumentException> { NativeWindowId.MacOs(0) }
        assertFailsWith<IllegalArgumentException> { NativeWindowId.Windows(0) }
        assertFailsWith<IllegalArgumentException> { NativeWindowId.X11(0) }
    }

    @Test
    fun `provider frame id is an opaque non-blank identity`() {
        val frame = ProviderFrameId(":1.42|/org/a11y/atspi/accessible/7")

        assertEquals(":1.42|/org/a11y/atspi/accessible/7", frame.value)
        assertFailsWith<IllegalArgumentException> { ProviderFrameId(" ") }
    }

    @Test
    fun `window bindings are distinct native provider and joined values`() {
        val native = WindowBinding.NativeWindow(NativeWindowId.X11(7))
        val provider = WindowBinding.ProviderFrame(ProviderFrameId("w0"))
        val joined = WindowBinding.Joined(NativeWindowId.X11(7), ProviderFrameId("w0"))

        assertEquals(native, WindowBinding.NativeWindow(NativeWindowId.X11(7)))
        assertEquals(provider, WindowBinding.ProviderFrame(ProviderFrameId("w0")))
        assertEquals(joined, WindowBinding.Joined(NativeWindowId.X11(7), ProviderFrameId("w0")))
        assertNotEquals<WindowBinding>(native, provider)
        assertNotEquals<WindowBinding>(joined, native)
        assertNotEquals<WindowBinding>(joined, provider)
    }

    @Test
    fun `provider state exposes the documented wire vocabulary`() {
        assertEquals(
            listOf("settled", "pending", "absent", "denied", "timeout"),
            ProviderState.entries.map(ProviderState::wireName),
        )
    }

    @Test
    fun `snapshot ref names session binding snapshot and node`() {
        val ref =
            SnapshotRef(
                sessionId = "app-42-1",
                windowBinding = WindowBinding.ProviderFrame(ProviderFrameId("w0")),
                snapshotId = 3,
                nodeKey = "w0/primary-button",
            )

        assertEquals("app-42-1", ref.sessionId)
        assertEquals(3, ref.snapshotId)
        assertEquals("w0/primary-button", ref.nodeKey)
        assertNotEquals(ref, ref.copy(snapshotId = 4))
        assertNotEquals(ref, ref.copy(sessionId = "app-42-2"))
        assertNotEquals(ref, ref.copy(nodeKey = "w0/newsletter"))
        assertNotEquals(
            ref,
            ref.copy(windowBinding = WindowBinding.ProviderFrame(ProviderFrameId("w1"))),
        )
        assertFailsWith<IllegalArgumentException> { ref.copy(sessionId = " ") }
        assertFailsWith<IllegalArgumentException> { ref.copy(snapshotId = -1) }
        assertFailsWith<IllegalArgumentException> { ref.copy(nodeKey = "") }
    }

    @Test
    fun `action outcome keeps submission effect and side effects separate`() {
        val outcome =
            ActionOutcome(
                submission = ActionSubmission.Complete,
                effect = ActionEffect.Observed,
                sideEffects = listOf(ActionSideEffect.Activation, ActionSideEffect.FocusChange),
            )

        assertEquals(ActionSubmission.Complete, outcome.submission)
        assertEquals(ActionEffect.Observed, outcome.effect)
        assertEquals(
            listOf(ActionSideEffect.Activation, ActionSideEffect.FocusChange),
            outcome.sideEffects,
        )
        assertEquals(
            emptyList(),
            ActionOutcome(ActionSubmission.None, ActionEffect.NotChecked).sideEffects,
        )
        assertFailsWith<IllegalArgumentException> { ActionSideEffect.CleanupFailed(" ") }
    }

    @Test
    fun `actionoutcome exposes the documented wire vocabulary`() {
        assertEquals(
            listOf("none", "complete", "partial", "unknown"),
            ActionSubmission.entries.map(ActionSubmission::wireName),
        )
        assertEquals(
            listOf("observed", "not-observed", "not-checked"),
            ActionEffect.entries.map(ActionEffect::wireName),
        )
    }

    @Test
    fun `app session error codes expose the documented wire vocabulary`() {
        assertEquals(
            listOf(
                "unsupported-for-session",
                "unsupported-for-binding",
                "target-exited",
                "stale-ref",
                "stale-node",
                "join-ambiguous",
            ),
            AppSessionErrorCode.entries.map(AppSessionErrorCode::wireName),
        )
    }

    @Test
    fun `app session exception preserves its structured error code`() {
        val cause = IllegalStateException("helper exited")
        val exception =
            AppSessionException(
                code = AppSessionErrorCode.TargetExited,
                message = "process 42 exited",
                cause = cause,
            )

        assertEquals(AppSessionErrorCode.TargetExited, exception.code)
        assertEquals("process 42 exited", exception.message)
        assertEquals(cause, exception.cause)
        assertFailsWith<IllegalArgumentException> {
            AppSessionException(AppSessionErrorCode.StaleRef, " ")
        }
    }
}
