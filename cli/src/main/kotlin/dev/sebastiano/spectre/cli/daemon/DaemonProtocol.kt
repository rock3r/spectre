package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.NodeSnapshotDto
import dev.sebastiano.spectre.agent.transport.WindowSummaryDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/** Shared client/daemon wire protocol metadata for Spectre's agent-facing entrypoints. */
@OptIn(ExperimentalSerializationApi::class)
public object DaemonProtocol {
    public val CurrentVersion: DaemonProtocolVersion = DaemonProtocolVersion(major = 1, minor = 22)

    public val cbor: Cbor = Cbor {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    public fun checkCompatibility(
        client: DaemonProtocolVersion,
        daemon: DaemonProtocolVersion,
    ): VersionCompatibility =
        when {
            client.major != daemon.major -> VersionCompatibility.MajorMismatch
            daemon.minor < client.minor -> VersionCompatibility.DaemonTooOld
            else -> VersionCompatibility.Compatible
        }

    /**
     * True when [handshake] predates the byte-string payload encoding.
     *
     * Newer daemons otherwise serve older clients happily, and that still holds for every op whose
     * response carries no bulk bytes. `Screenshot` is the exception: from
     * [SCREEN_PIXEL_STILLS_INTRODUCED_MINOR] on, `pngBytes` goes out as a CBOR byte string, which a
     * client built earlier decodes as an integer array.
     *
     * The check is per request rather than at the handshake because `DaemonRequest.Hello` carries
     * the *minimum* version the pending request needs, not the client's build: a current CLI
     * running `ps` legitimately announces 1.3. A current CLI issuing a screenshot announces 1.12,
     * because [minimumDaemonVersion] floors that op there — so an announcement below the floor on a
     * screenshot is exactly an old client.
     */
    internal fun clientPredatesBinaryPayloads(handshake: DaemonProtocolVersion): Boolean =
        handshake.major == CurrentVersion.major &&
            handshake.minor < SCREEN_PIXEL_STILLS_INTRODUCED_MINOR

    internal fun minimumDaemonVersion(request: DaemonRequest): DaemonProtocolVersion =
        if (request is DaemonRequest.AccessibilityTree) {
            versionFor(
                if (request.allowAccessibilityEnable) ACCESSIBILITY_ENABLE_INTRODUCED_MINOR
                else ACCESSIBILITY_INTRODUCED_MINOR
            )
        } else {
            minimumDaemonVersionBeforeAccessibility(request)
        }

    private fun minimumDaemonVersionBeforeAccessibility(
        request: DaemonRequest
    ): DaemonProtocolVersion {
        recordingOrCaptureVersion(request)?.let {
            return it
        }
        appSessionVersion(request)?.let {
            return it
        }
        return when (request) {
            is DaemonRequest.Hello,
            is DaemonRequest.AccessibilityTree -> versionFor(MINIMUM_PROTOCOL_MINOR)
            is DaemonRequest.Attach,
            is DaemonRequest.Detach,
            DaemonRequest.ListSessions,
            DaemonRequest.Shutdown -> versionFor(SESSION_LIFECYCLE_INTRODUCED_MINOR)
            is DaemonRequest.Windows,
            is DaemonRequest.AllNodes,
            is DaemonRequest.FindByTestTag,
            is DaemonRequest.Click,
            is DaemonRequest.TypeText -> versionFor(SESSION_COMMANDS_INTRODUCED_MINOR)
            is DaemonRequest.DoubleClick,
            is DaemonRequest.LongClick,
            is DaemonRequest.Swipe,
            is DaemonRequest.ScrollWheel,
            is DaemonRequest.PressKey -> versionFor(INPUT_VERBS_INTRODUCED_MINOR)
            is DaemonRequest.WaitForNode,
            is DaemonRequest.WaitForVisualIdle -> versionFor(WAIT_OPS_INTRODUCED_MINOR)
            is DaemonRequest.WaitUntilGone -> versionFor(WAIT_UNTIL_GONE_INTRODUCED_MINOR)
            is DaemonRequest.FocusWindow -> versionFor(FOCUS_WINDOW_INTRODUCED_MINOR)
            is DaemonRequest.WaitForReloadSettled -> versionFor(RELOAD_SETTLE_INTRODUCED_MINOR)
            is DaemonRequest.FindByText,
            is DaemonRequest.FindByContentDescription,
            is DaemonRequest.FindByRole -> versionFor(SELECTOR_PARITY_INTRODUCED_MINOR)
            is DaemonRequest.ListJvmProcesses -> versionFor(LIST_JVM_PROCESSES_INTRODUCED_MINOR)
            is DaemonRequest.StartRecording,
            is DaemonRequest.StopRecording,
            is DaemonRequest.RecordingStatus,
            is DaemonRequest.Capture,
            is DaemonRequest.Screenshot -> error("handled by recordingOrCaptureVersion")
            else -> error("handled by appSessionVersion")
        }
    }

    private fun appSessionVersion(request: DaemonRequest): DaemonProtocolVersion? =
        when (request) {
            is DaemonRequest.Open -> versionFor(APP_SESSIONS_INTRODUCED_MINOR)
            DaemonRequest.ListApps -> versionFor(LIST_APPS_INTRODUCED_MINOR)
            is DaemonRequest.LaunchApp -> versionFor(LAUNCH_APP_INTRODUCED_MINOR)
            is DaemonRequest.FindAppNode,
            is DaemonRequest.Act -> versionFor(APP_SELECTORS_INTRODUCED_MINOR)
            else -> null
        }

    private fun recordingOrCaptureVersion(request: DaemonRequest): DaemonProtocolVersion? =
        when (request) {
            is DaemonRequest.StartRecording -> startRecordingVersion(request)
            is DaemonRequest.StopRecording,
            is DaemonRequest.RecordingStatus -> versionFor(RECORDING_SESSION_INTRODUCED_MINOR)
            // Each still op needs the minor that introduced it *and* the minor its pixels
            // changed in: an older daemon answers these "successfully" but with dp-sized stills.
            is DaemonRequest.Capture -> captureVersion(request)
            is DaemonRequest.Screenshot ->
                versionFor(
                    maxOf(
                        SCREENSHOT_TARGETING_INTRODUCED_MINOR,
                        SCREEN_PIXEL_STILLS_INTRODUCED_MINOR,
                    )
                )
            else -> null
        }

    /**
     * Negotiates connection-wide configuration and diagnostics for every operation but shutdown.
     */
    internal fun clientHandshakeVersion(request: DaemonRequest): DaemonProtocolVersion =
        when (request) {
            DaemonRequest.Shutdown -> minimumDaemonVersion(request)
            is DaemonRequest.StopRecording -> versionFor(RECORDING_RESULTS_INTRODUCED_MINOR)
            else ->
                versionFor(
                    maxOf(
                        minimumDaemonVersion(request).minor,
                        DIAGNOSTICS_INTRODUCED_MINOR,
                    )
                )
        }

    /** Whether this negotiated client can decode operation-level diagnosed envelopes. */
    internal fun supportsDiagnosedResponses(handshake: DaemonProtocolVersion): Boolean =
        handshake.major == CurrentVersion.major && handshake.minor >= DIAGNOSTICS_INTRODUCED_MINOR

    /** Full-desktop recording needs a newer daemon than window recording. */
    private fun startRecordingVersion(
        request: DaemonRequest.StartRecording
    ): DaemonProtocolVersion =
        if (request.fullscreen) {
            versionFor(RECORDING_FULLSCREEN_INTRODUCED_MINOR)
        } else {
            versionFor(RECORDING_SESSION_INTRODUCED_MINOR)
        }

    /** Accessibility is a 1.17 source; Compose keeps its historical screen-pixel floor. */
    private fun captureVersion(request: DaemonRequest.Capture): DaemonProtocolVersion =
        if (request.allowAccessibilityEnable) {
            versionFor(ACCESSIBILITY_ENABLE_INTRODUCED_MINOR)
        } else if (request.source == DaemonCaptureSource.Accessibility) {
            versionFor(ACCESSIBILITY_INTRODUCED_MINOR)
        } else {
            versionFor(maxOf(CAPTURE_INTRODUCED_MINOR, SCREEN_PIXEL_STILLS_INTRODUCED_MINOR))
        }

    private fun versionFor(minor: Int): DaemonProtocolVersion =
        DaemonProtocolVersion(major = CurrentVersion.major, minor = minor)

    private const val MINIMUM_PROTOCOL_MINOR: Int = 0
    private const val SESSION_LIFECYCLE_INTRODUCED_MINOR: Int = 1
    private const val SESSION_COMMANDS_INTRODUCED_MINOR: Int = 2
    private const val LIST_JVM_PROCESSES_INTRODUCED_MINOR: Int = 3
    private const val CAPTURE_INTRODUCED_MINOR: Int = 5
    /** Optional outputPath, windowIndex, and recordingStatus (#185). */
    private const val RECORDING_SESSION_INTRODUCED_MINOR: Int = 6
    /** Window/surface/fullscreen screenshot targeting (#289). */
    private const val SCREENSHOT_TARGETING_INTRODUCED_MINOR: Int = 7
    /** Full-desktop recording opt-in (`StartRecording.fullscreen`). */
    private const val RECORDING_FULLSCREEN_INTRODUCED_MINOR: Int = 8
    /** Richer input verbs: doubleClick / longClick / swipe / scrollWheel / pressKey (#203). */
    private const val INPUT_VERBS_INTRODUCED_MINOR: Int = 9
    /** waitForNode / waitForVisualIdle and selector finders over daemon (#201/#202). */
    private const val WAIT_OPS_INTRODUCED_MINOR: Int = 10
    private const val SELECTOR_PARITY_INTRODUCED_MINOR: Int = 10
    /** waitForReloadSettled for Compose Hot Reload awareness (#211). */
    private const val RELOAD_SETTLE_INTRODUCED_MINOR: Int = 11

    /**
     * Screen-pixel stills, the 64 MiB frame budget, and `Hello.maxFrameBytes`.
     *
     * A behaviour floor rather than a capability one. The daemon endpoint is `daemon-v1.sock`,
     * stable across minors, so an upgraded CLI reaches a daemon still running the previous build —
     * which would answer `capture` and `screenshot` perfectly well, just with dp-sized pixels on
     * the old 16 MiB budget, and the upgrade would silently do nothing. Requiring 1.12 turns that
     * into the existing "daemon protocol is too old, run `spectre daemon kill`" error instead.
     */
    internal const val SCREEN_PIXEL_STILLS_INTRODUCED_MINOR: Int = 12

    /**
     * `waitUntilGone`, the wait-for-absence counterpart to `waitForNode` (#438).
     *
     * A capability floor: the op is a new wire discriminator, so a daemon built before it rejects
     * the frame rather than answering it. Requiring 1.13 turns that into the existing "daemon
     * protocol is too old, run `spectre daemon kill`" error.
     */
    private const val WAIT_UNTIL_GONE_INTRODUCED_MINOR: Int = 13

    /**
     * `focusWindow`, which raises and focuses a window by index (#556).
     *
     * A capability floor for the same reason as [WAIT_UNTIL_GONE_INTRODUCED_MINOR]: a daemon built
     * before it rejects the new discriminator.
     */
    private const val FOCUS_WINDOW_INTRODUCED_MINOR: Int = 14
    /** Configuration negotiation and diagnosed operation envelopes (#673). */
    private const val DIAGNOSTICS_INTRODUCED_MINOR: Int = 15
    /** Recording finalization results and shutdown recording summaries (#715). */
    private const val RECORDING_RESULTS_INTRODUCED_MINOR: Int = 16
    /** Native accessibility snapshots and accessibility-backed captures (#718). */
    private const val ACCESSIBILITY_INTRODUCED_MINOR: Int = 17
    /** Explicit permission to temporarily enable a disabled platform accessibility service. */
    private const val ACCESSIBILITY_ENABLE_INTRODUCED_MINOR: Int = 18
    /** App sessions over the OS accessibility tree (#683). */
    private const val APP_SESSIONS_INTRODUCED_MINOR: Int = 19
    /** App-session selectors, snapshot refs and `act` (#687/#688). */
    private const val APP_SELECTORS_INTRODUCED_MINOR: Int = 20
    /** Listing processes that own windows (#696). */
    private const val LIST_APPS_INTRODUCED_MINOR: Int = 21
    /** Starting an app under a launcher and opening a session on it (#696). */
    private const val LAUNCH_APP_INTRODUCED_MINOR: Int = 22
}

/** State of an app's accessibility tree when `launch --app` finished waiting for it. */
@Serializable
public enum class AppProviderState {
    @SerialName("settled") Settled,
    @SerialName("pending") Pending,
    @SerialName("absent") Absent,
    @SerialName("denied") Denied,
    @SerialName("timeout") Timeout,
}

@Serializable public data class DaemonProtocolVersion(public val major: Int, public val minor: Int)

public enum class VersionCompatibility {
    Compatible,
    MajorMismatch,
    DaemonTooOld,
}

@OptIn(ExperimentalSpectreAgentApi::class)
@Serializable
public sealed interface DaemonRequest {
    public sealed interface SessionRequest : DaemonRequest {
        public val sessionId: String
    }

    @Serializable
    @SerialName("accessibilityTree")
    public data class AccessibilityTree(
        public val processId: Long? = null,
        public val windowTitle: String? = null,
        public val sessionId: String? = null,
        public val windowIndex: Int = 0,
        public val maximumDepth: Int = 64,
        public val maximumNodeCount: Int = 10_000,
        public val timeoutMs: Long = 750,
        public val allowAccessibilityEnable: Boolean = false,
    ) : DaemonRequest

    @Serializable
    public data class Hello(
        public val clientVersion: DaemonProtocolVersion,
        public val configuration: Map<String, String?> = emptyMap(),
    ) : DaemonRequest {
        /** Older clients only recognize the original singleton shutdown acknowledgement. */
        public var acceptsShutdownRecordings: Boolean = false
            internal set

        /** Diagnosed envelopes are an additive response shape and require explicit opt-in. */
        public var acceptsDiagnosedResponses: Boolean = false
            internal set
    }

    @Serializable
    @SerialName("attach")
    public data class Attach(public val targetPid: Long) : DaemonRequest

    /**
     * Open an app session on a process without attaching a JVM agent (#683).
     *
     * [window] is an optional window selector resolved from the provider's window list: a bare
     * integer (or `index:<n>`) selects by zero-based index, `title:<text>` or a bare string selects
     * by exact title, and `id:<value>` selects by provider window key until native window bindings
     * land.
     */
    @Serializable
    @SerialName("open")
    public data class Open(public val pid: Long, public val window: String? = null) : DaemonRequest

    @Serializable
    @SerialName("detach")
    public data class Detach(public override val sessionId: String) : SessionRequest

    @Serializable @SerialName("listSessions") public data object ListSessions : DaemonRequest

    /**
     * Starts an app that Spectre owns and opens an app session on it. The app is stopped when that
     * session is detached, when it is not ready within [timeoutMs], and when the daemon ends.
     *
     * @property environment added to the daemon's environment, normally the caller's own.
     */
    @Serializable
    @SerialName("launchApp")
    public data class LaunchApp(
        public val command: List<String>,
        public val directory: String? = null,
        public val environment: Map<String, String> = emptyMap(),
        public val timeoutMs: Long,
        public val requireTree: Boolean = false,
        public val runeReady: Boolean = false,
    ) : DaemonRequest {
        /** The environment can hold secrets, so it stays out of logs. */
        override fun toString(): String = "LaunchApp(command=${command.firstOrNull()})"
    }

    /** Lists processes that own visible windows, whether or not they run on a JVM. */
    @Serializable @SerialName("listApps") public data object ListApps : DaemonRequest

    @Serializable
    @SerialName("listJvmProcesses")
    public data class ListJvmProcesses(public val requesterPid: Long) : DaemonRequest

    @Serializable
    @SerialName("windows")
    public data class Windows(public override val sessionId: String) : SessionRequest

    @Serializable
    @SerialName("allNodes")
    public data class AllNodes(public override val sessionId: String) : SessionRequest

    @Serializable
    @SerialName("findByTestTag")
    public data class FindByTestTag(public override val sessionId: String, public val tag: String) :
        SessionRequest

    @Serializable
    @SerialName("findAppNode")
    public data class FindAppNode(
        public override val sessionId: String,
        public val id: String? = null,
        public val role: String? = null,
        public val name: String? = null,
        public val states: List<String> = emptyList(),
        public val window: String? = null,
        public val maximumDepth: Int = 64,
        public val maximumNodeCount: Int = 10_000,
        public val timeoutMs: Long = 750,
        public val allowAccessibilityEnable: Boolean = false,
    ) : SessionRequest

    @Serializable
    @SerialName("act")
    public data class Act(
        public override val sessionId: String,
        public val ref: String,
        public val action: String,
        public val value: String? = null,
        public val timeoutMs: Long = 750,
    ) : SessionRequest

    @Serializable
    @SerialName("click")
    public data class Click(public override val sessionId: String, public val nodeKey: String) :
        SessionRequest

    @Serializable
    @SerialName("doubleClick")
    public data class DoubleClick(
        public override val sessionId: String,
        public val nodeKey: String,
    ) : SessionRequest

    @Serializable
    @SerialName("longClick")
    public data class LongClick(
        public override val sessionId: String,
        public val nodeKey: String,
        public val holdForMs: Long = 500,
    ) : SessionRequest

    @Serializable
    @SerialName("swipe")
    public data class Swipe(
        public override val sessionId: String,
        public val fromNodeKey: String? = null,
        public val toNodeKey: String? = null,
        public val startX: Int? = null,
        public val startY: Int? = null,
        public val endX: Int? = null,
        public val endY: Int? = null,
        public val steps: Int = 12,
        public val durationMs: Long = 200,
    ) : SessionRequest

    @Serializable
    @SerialName("scrollWheel")
    public data class ScrollWheel(
        public override val sessionId: String,
        public val nodeKey: String,
        public val wheelClicks: Int,
    ) : SessionRequest

    @Serializable
    @SerialName("pressKey")
    public data class PressKey(
        public override val sessionId: String,
        public val keyCode: Int,
        public val modifiers: Int = 0,
    ) : SessionRequest

    /**
     * Raise and focus the window at [windowIndex] (the index `windows` reports) (#556).
     *
     * Replies with [DaemonResponse.Completed]. Synthetic input does not need it before `typeText`
     * or `pressKey`; real OS input does when another app is in front.
     */
    @Serializable
    @SerialName("focusWindow")
    public data class FocusWindow(
        public override val sessionId: String,
        public val windowIndex: Int = 0,
    ) : SessionRequest

    @Serializable
    @SerialName("typeText")
    public data class TypeText(public override val sessionId: String, public val text: String) :
        SessionRequest

    @Serializable
    @SerialName("findByText")
    public data class FindByText(
        public override val sessionId: String,
        public val text: String,
        public val exact: Boolean = true,
    ) : SessionRequest

    @Serializable
    @SerialName("findByContentDescription")
    public data class FindByContentDescription(
        public override val sessionId: String,
        public val description: String,
    ) : SessionRequest

    @Serializable
    @SerialName("findByRole")
    public data class FindByRole(public override val sessionId: String, public val role: String) :
        SessionRequest

    @Serializable
    @SerialName("waitForNode")
    public data class WaitForNode(
        public override val sessionId: String,
        public val tag: String? = null,
        public val text: String? = null,
        public val timeoutMs: Long = 5_000,
        public val pollIntervalMs: Long = 100,
    ) : SessionRequest

    /**
     * Wait until **no** node matches [tag] and/or [text] (AND when both set) — the absence
     * counterpart to [WaitForNode] (#438), for dismissed popups, menus, and dialogs.
     *
     * Replies with [DaemonResponse.Completed] once nothing matches. A timeout is a
     * [DaemonResponse.Error] with code [DaemonErrorCode.Timeout] and category `timeout` whose
     * message keeps the automator's own diagnostics — selector, timeout, and how many matching
     * nodes were still present — because those diagnostics are the point of the verb.
     */
    @Serializable
    @SerialName("waitUntilGone")
    public data class WaitUntilGone(
        public override val sessionId: String,
        public val tag: String? = null,
        public val text: String? = null,
        public val timeoutMs: Long = 5_000,
        public val pollIntervalMs: Long = 100,
    ) : SessionRequest

    @Serializable
    @SerialName("waitForVisualIdle")
    public data class WaitForVisualIdle(
        public override val sessionId: String,
        public val timeoutMs: Long = 5_000,
        public val stableFrames: Int = 3,
        public val pollIntervalMs: Long = 16,
    ) : SessionRequest

    /**
     * Wait until a Compose Hot Reload settle chain completes (#211).
     *
     * Available only when the attach session is reload-aware. Failures carry
     * a #199-style [DaemonResponse.Error.category] (`hotReloadUnavailable` / `reloadFailed` /
     * `timeout` / `cancelled`).
     */
    @Serializable
    @SerialName("waitForReloadSettled")
    public data class WaitForReloadSettled(
        public override val sessionId: String,
        public val timeoutMs: Long = 60_000,
    ) : SessionRequest

    @Serializable
    @SerialName("screenshot")
    public data class Screenshot(
        public override val sessionId: String,
        public val windowIndex: Int? = null,
        public val surfaceId: String? = null,
        public val fullscreen: Boolean = false,
    ) : SessionRequest

    @Serializable
    @SerialName("capture")
    public data class Capture(
        public override val sessionId: String,
        public val windowIndex: Int = 0,
        public val outDir: String? = null,
        public val source: DaemonCaptureSource = DaemonCaptureSource.Compose,
        public val allowAccessibilityEnable: Boolean = false,
    ) : SessionRequest

    @Serializable
    @SerialName("startRecording")
    public data class StartRecording(
        public override val sessionId: String,
        /** Absolute path to the .mp4, or null to allocate under the capture root. */
        public val outputPath: String? = null,
        /** Tracked window index when [fullscreen] is false. Ignored when [fullscreen] is true. */
        public val windowIndex: Int = 0,
        /**
         * When true, record the full primary display via region capture instead of a window.
         * Multi-monitor desktops are rejected (backends are single-display). Must not be combined
         * with a non-default window target at the CLI/MCP layer.
         */
        public val fullscreen: Boolean = false,
    ) : SessionRequest

    @Serializable
    @SerialName("stopRecording")
    public data class StopRecording(public override val sessionId: String) : SessionRequest

    @Serializable
    @SerialName("recordingStatus")
    public data class RecordingStatus(public override val sessionId: String) : SessionRequest

    @Serializable @SerialName("shutdown") public data object Shutdown : DaemonRequest
}

@OptIn(ExperimentalSpectreAgentApi::class)
@Serializable
public sealed interface DaemonResponse {
    @Serializable
    @SerialName("accessibilitySnapshot")
    public data class AccessibilitySnapshotResult(public val snapshot: AccessibilitySnapshot) :
        DaemonResponse

    @Serializable
    @SerialName("accessibilityError")
    public data class AccessibilityErrorResult(public val error: AccessibilityError) :
        DaemonResponse

    /**
     * @property maxFrameBytes the frame write budget this daemon booted with. `null` from a daemon
     *   that predates budget reporting, which is indistinguishable from "not the budget you asked
     *   for" — see `frameBudgetMismatchFailure`.
     * @property inputCoordination the desktop input coordination mode this daemon booted with, as
     *   [dev.sebastiano.spectre.agent.AttachInputCoordination.wireValue]. Reported for the same
     *   reason as [maxFrameBytes]: the daemon resolves it once from its own system properties and
     *   every attach it makes inherits that, so a later invocation's `-D` cannot reach it and has
     *   to be told so rather than silently ignored (#472). `null` from a daemon that predates the
     *   setting.
     */
    @Serializable
    public data class Hello(
        public val daemonVersion: DaemonProtocolVersion,
        public val maxFrameBytes: Int? = null,
        public val inputCoordination: String? = null,
        public val configuration: Map<String, String?> = emptyMap(),
        public val warnings: List<String> = emptyList(),
    ) : DaemonResponse

    /** Operation response plus warnings produced while serving only that request. */
    @Serializable
    @SerialName("diagnosed")
    public data class Diagnosed(
        public val response: DaemonResponse,
        public val warnings: List<String>,
    ) : DaemonResponse

    @Serializable
    @SerialName("attached")
    public data class Attached(
        public val sessionId: String,
        public val targetPid: Long,
        public val sessionInfo: DaemonSessionInfo? = null,
    ) : DaemonResponse

    @Serializable
    @SerialName("opened")
    public data class Opened(
        public val sessionId: String,
        public val targetPid: Long,
    ) : DaemonResponse

    /**
     * @property launchedPid the process Spectre started.
     * @property targetPid the process that owns the window: [launchedPid] or a descendant.
     * @property runeReady how a Rune app reported readiness, or null when that was not asked for.
     */
    @Serializable
    @SerialName("appLaunched")
    public data class AppLaunched(
        public val sessionId: String,
        public val launchedPid: Long,
        public val targetPid: Long,
        public val provider: AppProviderState,
        public val providerDetail: String? = null,
        public val runeReady: String? = null,
        public val stdoutPath: String,
        public val stderrPath: String,
    ) : DaemonResponse

    @Serializable
    @SerialName("detached")
    public data class Detached(
        public val sessionId: String,
        /** Recording finalized automatically while detaching, if one was active. */
        public val finalizedRecordingPath: String? = null,
        /** Captures this session left on disk (existing directories only). */
        public val captureCount: Int = 0,
        public val captureBytes: Long = 0L,
        public val capturePaths: List<String> = emptyList(),
        /** Exact CLI command to prune only this session's leftover captures. */
        public val pruneCommand: String? = null,
        /** Agent skill name that documents capture.json + jq workflows. */
        public val skillHint: String? = null,
    ) : DaemonResponse {
        public var diagnostics: RecordingDiagnostics? = null
            internal set

        public var recordingError: String? = null
            internal set
    }

    @Serializable
    @SerialName("sessions")
    public data class Sessions(public val sessions: List<DaemonSessionSummary>) : DaemonResponse

    @Serializable
    @SerialName("apps")
    public data class Apps(
        public val apps: List<DaemonAppSummary>,
        public val discovery: AppWindowDiscovery,
        public val notes: List<String> = emptyList(),
    ) : DaemonResponse

    @Serializable
    @SerialName("jvmProcesses")
    public data class JvmProcesses(public val processes: List<DaemonJvmProcessSummary>) :
        DaemonResponse

    @Serializable
    @SerialName("windows")
    public data class Windows(
        public val sessionId: String,
        public val windows: List<WindowSummaryDto>,
    ) : DaemonResponse

    @Serializable
    @SerialName("nodes")
    public data class Nodes(public val sessionId: String, public val nodes: List<NodeSnapshotDto>) :
        DaemonResponse

    @Serializable
    @SerialName("appWindows")
    public data class AppWindows(
        public val sessionId: String,
        public val discovery: AppWindowDiscovery,
        public val windows: List<AppWindowSummary>,
        public val notes: List<String> = emptyList(),
    ) : DaemonResponse

    @Serializable
    @SerialName("appNodes")
    public data class AppNodes(
        public val sessionId: String,
        public val nodes: List<AccessibilityNode>,
        public val notes: List<String> = emptyList(),
    ) : DaemonResponse

    @Serializable
    @SerialName("acted")
    public data class Acted(
        public val sessionId: String,
        public val mechanism: String = "accessibility-action",
        public val submission: String,
        public val effect: String,
        public val sideEffects: List<ActionSideEffectResult> = emptyList(),
    ) : DaemonResponse

    @Serializable
    public data class ActionSideEffectResult(
        public val kind: String,
        public val detail: String? = null,
    )

    @Serializable
    @SerialName("completed")
    public data class Completed(public val sessionId: String) : DaemonResponse

    @Serializable
    @SerialName("screenshot")
    public data class Screenshot(
        public val sessionId: String,
        @ByteString public val pngBytes: ByteArray,
    ) : DaemonResponse {
        override fun equals(other: Any?): Boolean =
            other is Screenshot &&
                sessionId == other.sessionId &&
                pngBytes.contentEquals(other.pngBytes)

        override fun hashCode(): Int = 31 * sessionId.hashCode() + pngBytes.contentHashCode()
    }

    /**
     * Atomic capture completed: artifacts written under [directory], with decision-grade summary
     * fields for inline agent responses.
     */
    @Serializable
    @SerialName("capture")
    public data class Capture(
        public val sessionId: String,
        public val directory: String,
        public val captureJsonPath: String,
        public val screenshotPngPath: String,
        public val schemaVersion: Int,
        public val windowIndex: Int,
        public val nodeCount: Int,
        public val taggedNodeCount: Int,
        public val textedNodeCount: Int,
        public val imageWidth: Int,
        public val imageHeight: Int,
        public val captureDurationMs: Long,
        public val notes: List<String> = emptyList(),
    ) : DaemonResponse

    @Serializable
    @SerialName("recordingStarted")
    public data class RecordingStarted(
        public val sessionId: String,
        public val outputPath: String,
    ) : DaemonResponse

    @Serializable
    public data class RecordingDiagnostics(
        public val droppedFrames: Long? = null,
        public val cropFixedAtStart: Boolean? = null,
    )

    @Serializable
    @SerialName("recordingStopped")
    public data class RecordingStopped(
        public val sessionId: String,
        public val outputPath: String,
    ) : DaemonResponse {
        public var diagnostics: RecordingDiagnostics? = null
            internal set
    }

    @Serializable
    @SerialName("recordingStatus")
    public data class RecordingStatus(
        public val sessionId: String,
        public val active: Boolean,
        public val outputPath: String? = null,
        public val captureDirectory: String? = null,
    ) : DaemonResponse

    @Serializable @SerialName("shuttingDown") public data object ShuttingDown : DaemonResponse

    @Serializable
    @SerialName("shuttingDownWithRecordings")
    public data class ShuttingDownWithRecordings(public val recordings: List<FinalizedRecording>) :
        DaemonResponse

    @Serializable
    public data class FinalizedRecording(
        public val sessionId: String,
        public val outputPath: String,
        public val error: String? = null,
    ) {
        public var diagnostics: RecordingDiagnostics? = null
            internal set
    }

    @Serializable
    @SerialName("error")
    public data class Error(
        public val code: DaemonErrorCode,
        public val message: String,
        /**
         * Optional #199 taxonomy wire name (e.g. `timeout`, `hotReloadUnavailable`). Null for
         * pre-taxonomy daemon failures.
         */
        public val category: String? = null,
    ) : DaemonResponse
}

@Serializable
public enum class AppWindowDiscovery {
    @SerialName("complete") Complete,
    @SerialName("partial") Partial,
}

/** One window of an app-session process, with whatever bindings the platform helper proved. */
@Serializable
public data class AppWindowSummary(
    public val index: Int,
    public val providerKey: String? = null,
    public val nativeId: String? = null,
    public val title: String? = null,
    public val outerFrame: AccessibilityRect? = null,
    public val contentFrame: AccessibilityRect? = null,
    public val scale: Double? = null,
    public val display: String? = null,
    public val boundsSpace: String? = null,
    public val providerState: String? = null,
    public val bindings: List<String> = emptyList(),
)

@Serializable
public data class DaemonSessionSummary(
    public val sessionId: String,
    public val targetPid: Long,
    public val sessionInfo: DaemonSessionInfo? = null,
)

@Serializable
public data class DaemonSessionInfo(
    public val driverKind: String,
    public val inputLeasePolicy: String,
    public val coreProvenance: String,
    public val coreVersion: String? = null,
    public val warnings: List<String> = emptyList(),
)

/** A JVM process that can be targeted through the local daemon. */
@Serializable
public enum class DaemonCaptureSource {
    @SerialName("compose") Compose,
    @SerialName("accessibility") Accessibility,
}

/** A process that owns visible windows. [name] is its executable name, when it can be read. */
@Serializable
public data class DaemonAppSummary(
    public val pid: Long,
    public val name: String? = null,
    public val windowTitles: List<String> = emptyList(),
)

@Serializable
public data class DaemonJvmProcessSummary(public val pid: Long, public val displayName: String)

public enum class DaemonErrorCode {
    SessionNotFound,
    AttachFailed,
    ProtocolError,
    ShutdownInProgress,
    OperationFailed,
    /** Target is not running under Compose Hot Reload (#211). */
    HotReloadUnavailable,
    /** HR reported a failed class reload (#211). */
    ReloadFailed,
    /** Wait exceeded its deadline (#199 / #211). */
    Timeout,
    /** The session kind does not offer the requested operation (#683). */
    UnsupportedForSession,
}
