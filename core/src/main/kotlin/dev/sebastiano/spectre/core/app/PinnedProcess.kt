package dev.sebastiano.spectre.core.app

/**
 * A process whose identity is pinned against PID reuse for an app session.
 *
 * [pid] is the operating-system process id. [startIdentity] is an opaque platform identity captured
 * when the process was pinned: a Windows process creation time, Linux start ticks read in the
 * helper's own PID namespace, or the macOS `PROC_PIDTBSDINFO` start time. Every app-session
 * operation compares it with the live process; a mismatch or a vanished process fails with
 * [AppSessionErrorCode.TargetExited]. A PID alone never proves ownership.
 */
public data class PinnedProcess(
    public val pid: Long,
    public val startIdentity: String,
) {
    init {
        require(pid > 0) { "pid must be positive" }
        require(startIdentity.isNotBlank()) { "startIdentity must not be blank" }
    }
}
