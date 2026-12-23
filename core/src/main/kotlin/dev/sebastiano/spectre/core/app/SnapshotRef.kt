package dev.sebastiano.spectre.core.app

/**
 * Opaque reference to a node in one accessibility snapshot of one app-session window binding.
 *
 * Clients receive the string form as an opaque token. The components identify the session, the
 * window binding, the snapshot and the snapshot-local node key so two clients that read the same
 * display key still carry different live identities to `act`. A [ref] expires when its snapshot is
 * evicted, on detach, or on helper restart ([AppSessionErrorCode.StaleRef]); a defunct live element
 * fails with [AppSessionErrorCode.StaleNode].
 */
public data class SnapshotRef(
    public val sessionId: String,
    public val windowBinding: WindowBinding,
    public val snapshotId: Long,
    public val nodeKey: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(snapshotId >= 0) { "snapshotId must not be negative" }
        require(nodeKey.isNotBlank()) { "nodeKey must not be blank" }
    }
}
