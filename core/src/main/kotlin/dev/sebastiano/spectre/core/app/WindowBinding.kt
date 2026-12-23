package dev.sebastiano.spectre.core.app

/**
 * How an app-session window is bound to the helpers.
 *
 * Each operation needs a specific binding and fails with
 * [AppSessionErrorCode.UnsupportedForBinding] when it is missing. A joined binding exists only when
 * an exact native-window-to-provider-frame join was checked once at bind time.
 */
public sealed interface WindowBinding {
    /** Native window only: enough for stills and recording. */
    public data class NativeWindow(public val nativeWindowId: NativeWindowId) : WindowBinding

    /** Provider frame only: enough for the tree, selectors and accessibility actions. */
    public data class ProviderFrame(public val providerFrameId: ProviderFrameId) : WindowBinding

    /** A native window and provider frame retained together for joined capture. */
    public data class Joined(
        public val nativeWindowId: NativeWindowId,
        public val providerFrameId: ProviderFrameId,
    ) : WindowBinding
}
