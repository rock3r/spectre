package dev.sebastiano.spectre.core.app

/** Structured failure codes shared by app sessions across CLI, daemon, MCP and helpers. */
public enum class AppSessionErrorCode(public val wireName: String) {
    /** The operation is not offered for app sessions, for example pointer or key input. */
    UnsupportedForSession("unsupported-for-session"),

    /** The window lacks the binding the operation needs. */
    UnsupportedForBinding("unsupported-for-binding"),

    /** The pinned process exited, or its identity no longer matches (PID reuse). */
    TargetExited("target-exited"),

    /** The snapshot reference was evicted, detached or invalidated by a helper restart. */
    StaleRef("stale-ref"),

    /** The retained live element is defunct. */
    StaleNode("stale-node"),

    /** More than one candidate matched the window join. */
    JoinAmbiguous("join-ambiguous"),
}

/** An app-session failure carrying a stable [code]. */
public class AppSessionException(
    public val code: AppSessionErrorCode,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    init {
        require(message.isNotBlank()) { "message must not be blank" }
    }
}
