package dev.sebastiano.spectre.core.app

/**
 * Opaque identity of the provider frame retained by the accessibility reader helper.
 *
 * That is an AX window element on macOS, a UIA window element on Windows, or the AT-SPI pair
 * (`<unique-bus-name>|<object-path>`) on Linux. The value is meaningful only to the helper that
 * issued it and is never interpreted by callers.
 */
public data class ProviderFrameId(public val value: String) {
    init {
        require(value.isNotBlank()) { "provider frame id must not be blank" }
    }
}
