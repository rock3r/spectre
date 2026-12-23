package dev.sebastiano.spectre.core.app

/** Readiness of the accessibility provider for an app-session window. */
public enum class ProviderState(public val wireName: String) {
    /**
     * Sampling heuristic: a warm-up read was followed by two snapshots at least 250 ms apart with
     * the same node count. It is not proof that the app is ready.
     */
    Settled("settled"),

    /** The provider is readable but the tree is still changing. */
    Pending("pending"),

    /** The target offers no accessibility tree for this window. */
    Absent("absent"),

    /** Accessibility permission is missing or the accessibility bus is disabled. */
    Denied("denied"),

    /** The readiness budget expired before the provider reached a stable state. */
    Timeout("timeout"),
}
