package dev.sebastiano.spectre.core.app

/**
 * Platform-native id of a top-level window, used by the native-window binding for stills and
 * recording.
 *
 * Windows keeps the `HWND` bit pattern as a signed [Long], the same way the rest of Spectre carries
 * native handles, so no unsigned value is truncated.
 */
public sealed interface NativeWindowId {
    /** A macOS `CGWindowID`. */
    public data class MacOs(public val cgWindowId: Long) : NativeWindowId {
        init {
            require(cgWindowId > 0) { "CGWindowID must be positive" }
        }
    }

    /** A Windows `HWND`, kept as raw bits in a [Long]. Zero is not a window. */
    public data class Windows(public val hwnd: Long) : NativeWindowId {
        init {
            require(hwnd != 0L) { "HWND must not be zero" }
        }
    }

    /** An X11 window id. */
    public data class X11(public val xid: Long) : NativeWindowId {
        init {
            require(xid > 0) { "XID must be positive" }
        }
    }
}
