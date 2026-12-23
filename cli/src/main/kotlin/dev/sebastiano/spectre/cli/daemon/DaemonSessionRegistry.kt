package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.AgentAttach
import dev.sebastiano.spectre.agent.AttachInputCoordination
import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.SpectreAttachException
import dev.sebastiano.spectre.agent.transport.FrameLimits
import dev.sebastiano.spectre.cli.hotreload.HotReloadCapability
import dev.sebastiano.spectre.cli.hotreload.HotReloadPortDiscovery
import dev.sebastiano.spectre.cli.hotreload.HotReloadSession
import dev.sebastiano.spectre.cli.hotreload.ReloadAwareKeyGuard
import dev.sebastiano.spectre.cli.hotreload.ReloadSettleErrorCategory
import dev.sebastiano.spectre.cli.hotreload.mapReloadSettleOutcome
import dev.sebastiano.spectre.cli.jdkPreflightError
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.recording.RecordingResult
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** In-memory session table for one daemon process. */
@OptIn(ExperimentalSpectreAgentApi::class)
public class DaemonSessionRegistry
internal constructor(
    private val jvmProcessDiscovery: DaemonJvmProcessDiscovery = DaemonJvmProcessDiscovery(),
    private val hotReloadSessionFactory: (Long) -> HotReloadCapability? = { targetPid ->
        defaultHotReloadCapability(targetPid)
    },
    accessibilityHelperClient: AccessibilityHelperClient = AccessibilityHelperClient(),
    appSessionBackendFactory: () -> AppSessionBackend = { HelperSessionAppSessionBackend() },
    // Last so trailing-lambda call sites keep meaning attachAutomator.
    private val attachAutomator: (Long) -> DaemonSessionAutomator = { targetPid ->
        installEmbeddedAgentRuntimeIfNeeded()
        val automator = AgentAttach.attach(targetPid)
        AttachedDaemonSession(delegate = automator, sessionId = "pid-$targetPid")
    },
) : AutoCloseable {
    private val startupConfiguration: Map<String, String?> = daemonConfiguration()
    private val sessionsById: MutableMap<String, DaemonSession> = linkedMapOf()
    private val accessibilityHandler = AccessibilityDaemonHandler(accessibilityHelperClient)
    /**
     * Session ids whose teardown is still running after the session left [sessionsById]. Same-PID
     * re-attach waits on this latch so it does not race an in-flight agent Detach (#413).
     */
    private val detachingBySessionId: MutableMap<String, CountDownLatch> = linkedMapOf()

    public val isShutdown: Boolean
        get() = shutdown

    public val hasSessions: Boolean
        @Synchronized get() = sessionsById.isNotEmpty()

    private var shutdown: Boolean = false
    private val shutdownLock = Any()
    private var shutdownRecordingOutcomes: List<DaemonResponse.FinalizedRecording>? = null
    private val attachedAccessibility =
        AttachedAccessibilityOperations(
            accessibilityHandler,
            acquire = { sessionId ->
                synchronized(this) {
                    acquireAttachedAccessibilitySession(shutdown, sessionsById, sessionId)
                }
            },
            liveSessionIds = {
                synchronized(this) { sessionsById.values.map { it.sessionId }.toSet() }
            },
        )
    private val appSessions =
        AppSessionOperations(
            lock = this,
            sessionsById = sessionsById,
            isShutdown = { shutdown },
            backendFactory = appSessionBackendFactory,
        )

    /**
     * Dispatches a daemon request. Long waits (#201), attach (may wait on same-PID detach), and
     * detach teardown (#413) run **outside** the registry monitor so sibling-session ops stay
     * responsive.
     */
    public fun handle(request: DaemonRequest): DaemonResponse =
        when (request) {
            is DaemonRequest.WaitForNode,
            is DaemonRequest.WaitUntilGone,
            is DaemonRequest.WaitForVisualIdle,
            is DaemonRequest.WaitForReloadSettled -> handleWaitOutsideLock(request)
            is DaemonRequest.Attach -> attach(request.targetPid)
            is DaemonRequest.Open -> appSessions.open(request)
            is DaemonRequest.FindAppNode ->
                appSessions.findNodes(request)
                    ?: DaemonResponse.Error(
                        DaemonErrorCode.UnsupportedForSession,
                        "findAppNode is only available for app sessions",
                        category = AppSessionErrorCode.UnsupportedForSession.wireName,
                    )
            is DaemonRequest.Act ->
                appSessions.act(request)
                    ?: DaemonResponse.Error(
                        DaemonErrorCode.UnsupportedForSession,
                        "act is only available for app sessions",
                        category = AppSessionErrorCode.UnsupportedForSession.wireName,
                    )
            is DaemonRequest.AccessibilityTree ->
                appSessions.accessibilityTree(request) ?: attachedAccessibility.handle(request)
            is DaemonRequest.Capture -> handleCapture(request)
            is DaemonRequest.Detach -> handleDetachOutsideLock(request.sessionId)
            // close() tears down outside the monitor; must not run under @Synchronized.
            DaemonRequest.Shutdown -> {
                close()
                shutdownRecordingOutcomes
                    .orEmpty()
                    .takeIf { it.isNotEmpty() }
                    ?.let { DaemonResponse.ShuttingDownWithRecordings(it) }
                    ?: DaemonResponse.ShuttingDown
            }
            else -> handleSynchronized(request)
        }

    @Synchronized
    private fun handleSynchronized(request: DaemonRequest): DaemonResponse =
        when (request) {
            is DaemonRequest.Hello ->
                DaemonResponse.Hello(
                    daemonVersion = DaemonProtocol.CurrentVersion,
                    maxFrameBytes = FrameLimits.maxFrameBytes,
                    // Resolved from this JVM's properties, which do not change while it lives, so
                    // this is the mode every attach this daemon makes will use.
                    inputCoordination = AttachInputCoordination.fromProperty().wireValue,
                    configuration =
                        if (request.configuration.isEmpty()) emptyMap() else startupConfiguration,
                    warnings =
                        if (
                            System.getProperty(
                                DaemonProcessLauncher.PROCESS_GROUP_ISOLATED_PROPERTY
                            ) == "false"
                        ) {
                            listOf(
                                "The daemon could not start in an independent process group; " +
                                    "install setsid or /usr/bin/perl to keep it alive when the " +
                                    "launching shell exits."
                            )
                        } else {
                            emptyList()
                        },
                )
            is DaemonRequest.AccessibilityTree ->
                error("accessibility tree must use handleAccessibilityTree() outside the monitor")
            is DaemonRequest.Attach -> error("attach must use attach() outside the monitor")
            is DaemonRequest.Open -> error("open must use handleOpen() outside the monitor")
            is DaemonRequest.FindAppNode ->
                error("find app node must use appSessions.findNodes() outside the monitor")
            is DaemonRequest.Act -> error("act must use appSessions.act() outside the monitor")
            is DaemonRequest.Detach -> error("detach must use handleDetachOutsideLock")
            DaemonRequest.ListSessions ->
                DaemonResponse.Sessions(
                    sessions = sessionsById.values.map { it.summary }.sortedBy { it.targetPid }
                )
            is DaemonRequest.ListJvmProcesses ->
                listJvmProcesses(jvmProcessDiscovery, request.requesterPid)
            is DaemonRequest.Windows,
            is DaemonRequest.AllNodes,
            is DaemonRequest.FindByTestTag,
            is DaemonRequest.FindByText,
            is DaemonRequest.FindByContentDescription,
            is DaemonRequest.FindByRole,
            is DaemonRequest.Click,
            is DaemonRequest.DoubleClick,
            is DaemonRequest.LongClick,
            is DaemonRequest.Swipe,
            is DaemonRequest.ScrollWheel,
            is DaemonRequest.PressKey,
            is DaemonRequest.FocusWindow,
            is DaemonRequest.TypeText,
            is DaemonRequest.Screenshot,
            is DaemonRequest.Capture,
            is DaemonRequest.StartRecording,
            is DaemonRequest.StopRecording,
            is DaemonRequest.RecordingStatus -> handleSessionCommand(request)
            // Wait ops / detach / shutdown / attach are dispatched by [handle] outside the monitor.
            is DaemonRequest.WaitForNode,
            is DaemonRequest.WaitUntilGone,
            is DaemonRequest.WaitForVisualIdle,
            is DaemonRequest.WaitForReloadSettled ->
                error("wait ops must use handleWaitOutsideLock")
            DaemonRequest.Shutdown -> error("shutdown must use handle() outside the monitor")
        }

    private fun handleCapture(request: DaemonRequest.Capture): DaemonResponse =
        when {
            appSessions.isAppSession(request.sessionId) ->
                invoke(request.sessionId) { automator ->
                    automator.capture(request.windowIndex)
                    error("app sessions do not support capture")
                }
            request.source == DaemonCaptureSource.Accessibility ->
                attachedAccessibility.capture(request)
            else -> handleSynchronized(request)
        }

    private fun handleWaitOutsideLock(request: DaemonRequest): DaemonResponse {
        val (sessionId, waitTimeoutMs) = waitRequestFields(request)
        // Pin the session and bump activeWaits under the monitor so detach/close will wait
        // for in-flight waits before closing the automator.
        val session =
            synchronized(this) {
                if (shutdown) {
                    return DaemonResponse.Error(
                        code = DaemonErrorCode.ShutdownInProgress,
                        message = "daemon is shutting down",
                    )
                }
                val found = sessionsById[sessionId] ?: return sessionNotFound(sessionId)
                found.noteWaitStarted(waitTimeoutMs)
                found.activeWaits.incrementAndGet()
                found
            }
        return try {
            runWaitRequest(session, request, hotReloadSessionFactory)
        } catch (exception: AppSessionException) {
            appSessionError(exception)
        } catch (exception: IOException) {
            DaemonResponse.Error(
                code = DaemonErrorCode.OperationFailed,
                message = exception.message ?: "session operation failed",
            )
        } finally {
            session.activeWaits.decrementAndGet()
        }
    }

    private fun handleSessionCommand(request: DaemonRequest): DaemonResponse =
        when (request) {
            is DaemonRequest.Windows ->
                appSessions.windows(request)
                    ?: invoke(request.sessionId) { automator ->
                        DaemonResponse.Windows(request.sessionId, automator.windows())
                    }
            is DaemonRequest.AllNodes ->
                invokeWithSession(request.sessionId) { session, automator ->
                    val nodes =
                        issueNodesAcrossReload(session.keyGuard) { automator.allNodes() }
                            ?: return@invokeWithSession reloadRaceExhaustedError()
                    DaemonResponse.Nodes(request.sessionId, nodes)
                }
            is DaemonRequest.FindByTestTag,
            is DaemonRequest.FindByText,
            is DaemonRequest.FindByContentDescription,
            is DaemonRequest.FindByRole -> handleQuerySessionCommand(request)
            is DaemonRequest.Click,
            is DaemonRequest.DoubleClick,
            is DaemonRequest.LongClick,
            is DaemonRequest.Swipe,
            is DaemonRequest.ScrollWheel,
            is DaemonRequest.PressKey,
            is DaemonRequest.FocusWindow,
            is DaemonRequest.TypeText -> handleInputSessionCommand(request)
            is DaemonRequest.Screenshot ->
                invoke(request.sessionId) { automator ->
                    DaemonResponse.Screenshot(
                        request.sessionId,
                        automator.screenshot(
                            windowIndex = request.windowIndex,
                            surfaceId = request.surfaceId,
                            fullscreen = request.fullscreen,
                        ),
                    )
                }
            is DaemonRequest.Capture ->
                invoke(request.sessionId) { automator ->
                    writeCapture(
                        request,
                        automator,
                        sessionsById.values.map { it.sessionId }.toSet(),
                        accessibilityHandler,
                    )
                }
            is DaemonRequest.StartRecording ->
                invoke(request.sessionId) { automator ->
                    DaemonResponse.RecordingStarted(
                        request.sessionId,
                        automator.startRecording(
                            request.outputPath,
                            request.windowIndex,
                            request.fullscreen,
                        ),
                    )
                }
            is DaemonRequest.StopRecording ->
                invoke(request.sessionId) { automator ->
                    val result =
                        automator.stopRecording(sessionsById.values.map { it.sessionId }.toSet())
                    DaemonResponse.RecordingStopped(request.sessionId, result.output.toString())
                        .also { it.diagnostics = result.toDiagnostics() }
                }
            is DaemonRequest.RecordingStatus ->
                invoke(request.sessionId) { automator ->
                    val status = automator.recordingStatus()
                    DaemonResponse.RecordingStatus(
                        sessionId = request.sessionId,
                        active = status.active,
                        outputPath = status.outputPath,
                        captureDirectory = status.captureDirectory,
                    )
                }
            else ->
                error(
                    "handleSessionCommand received a non-session request: ${request::class.simpleName}"
                )
        }

    private fun attach(targetPid: Long): DaemonResponse {
        attachPreflightFailure()?.let {
            return it
        }
        // Wait outside the monitor so detach teardown can finish (same-PID re-attach race, #413).
        val waited =
            awaitCountDownLatch(
                timeoutMs = ATTACH_WAIT_DETACH_TIMEOUT_MS,
                latch = { synchronized(this) { detachingBySessionId["pid-$targetPid"] } },
            )
        if (!waited) return stillDetachingError(targetPid)
        return synchronized(this) {
            if (shutdown) {
                return@synchronized DaemonResponse.Error(
                    code = DaemonErrorCode.ShutdownInProgress,
                    message = "daemon shutdown is already in progress",
                )
            }
            sessionsById["pid-$targetPid"]?.let { session ->
                return@synchronized DaemonResponse.Attached(
                    sessionId = session.summary.sessionId,
                    targetPid = session.summary.targetPid,
                    sessionInfo = session.summary.sessionInfo,
                )
            }
            // Another detach may have started after we waited; re-check under the monitor.
            if (detachingBySessionId.containsKey("pid-$targetPid")) {
                return@synchronized stillDetachingError(targetPid)
            }
            openAttachedSession(targetPid)
        }
    }

    /** Create the automator/session row. Caller holds the registry monitor. */
    private fun openAttachedSession(targetPid: Long): DaemonResponse {
        val attached =
            try {
                attachAutomator(targetPid)
            } catch (exception: SpectreAttachException) {
                return DaemonResponse.Error(
                    code = DaemonErrorCode.AttachFailed,
                    message = exception.message ?: "Failed to attach to process $targetPid",
                )
            } catch (exception: IOException) {
                return DaemonResponse.Error(
                    code = DaemonErrorCode.AttachFailed,
                    message = exception.message ?: "Failed to prepare the agent runtime",
                )
            }
        val hotReload =
            try {
                hotReloadSessionFactory(targetPid)
            } catch (_: Exception) {
                null
            }
        val keyGuard = if (hotReload != null) ReloadAwareKeyGuard() else null
        // Wire invalidation before the reconnect loop connects so the first settle is not missed.
        hotReload?.setReloadSettledListener(RequestDiagnostics.route { keyGuard?.onReload() })
        (hotReload as? HotReloadSession)?.start()
        val session =
            DaemonSession(
                summary = sessionSummaryFor(targetPid, attached.sessionInfo),
                automator = attached,
                hotReloadSession = hotReload,
                keyGuard = keyGuard,
            )
        sessionsById[session.sessionId] = session
        return DaemonResponse.Attached(
            sessionId = session.summary.sessionId,
            targetPid = session.summary.targetPid,
            sessionInfo = session.summary.sessionInfo,
        )
    }

    /**
     * Per-session detach (#399 / #413): remove the session under the monitor so sibling sessions
     * stay operable, then tear down outside the lock so concurrent waits fail closed without
     * freezing attach/ps for other clients.
     *
     * Attached order: drop from table → register detaching gate → finalize recording → close
     * automator → drain waits → clear gate. App sessions cancel their helper first so an in-flight
     * native read fails closed instead of blocking detach on its full deadline.
     */
    private fun handleDetachOutsideLock(sessionId: String): DaemonResponse {
        val session: DaemonSession
        val remainingLive: Set<String>
        val gate = CountDownLatch(1)
        synchronized(this) {
            if (shutdown) {
                return DaemonResponse.Error(
                    code = DaemonErrorCode.ShutdownInProgress,
                    message = "daemon is shutting down",
                )
            }
            val removed = sessionsById.remove(sessionId) ?: return sessionNotFound(sessionId)
            session = removed
            remainingLive = sessionsById.values.map { it.sessionId }.toSet()
            detachingBySessionId[sessionId] = gate
        }
        val hotReload = session.retire()
        try {
            if (session.automator is AppSessionAutomator) {
                // Cancel the helper first; a stuck native call is killed and reported unknown by
                // the in-flight request instead of holding detach for its deadline.
                session.automator.close()
                session.awaitIdleAccessibility(APP_DETACH_ACCESSIBILITY_DRAIN_MS)
                hotReload?.close()
                session.awaitIdleWaitsWithin(APP_DETACH_WAIT_DRAIN_MS)
                return CaptureSessionReport.forDetach(sessionId, finalizedRecordingPath = null)
            }
            session.awaitIdleAccessibility()
            // Finalize while other sessions remain known live (#185); then close so in-flight waits
            // observe a closed automator and fail closed instead of hanging on the full wait
            // budget.
            val finalized = session.automator.finalizeWithReport(sessionId, remainingLive)
            hotReload?.close()
            session.automator.close()
            session.awaitIdleWaits()
            return CaptureSessionReport.forDetach(
                    sessionId,
                    finalizedRecordingPath = finalized?.takeIf { it.error == null }?.outputPath,
                )
                .also {
                    it.diagnostics = finalized?.diagnostics
                    it.recordingError =
                        finalized?.error?.let { error ->
                            "Could not finalize ${finalized.outputPath}: $error"
                        }
                }
        } finally {
            RequestDiagnostics.forget(sessionId)
            synchronized(this) {
                if (detachingBySessionId[sessionId] === gate) {
                    detachingBySessionId.remove(sessionId)
                }
            }
            gate.countDown()
        }
    }

    private fun handleQuerySessionCommand(request: DaemonRequest): DaemonResponse =
        when (request) {
            is DaemonRequest.FindByTestTag ->
                invokeWithSession(request.sessionId) { session, automator ->
                    val nodes =
                        issueNodesAcrossReload(session.keyGuard) {
                            automator.findByTestTag(request.tag)
                        } ?: return@invokeWithSession reloadRaceExhaustedError()
                    DaemonResponse.Nodes(request.sessionId, nodes)
                }
            is DaemonRequest.FindByText ->
                invokeWithSession(request.sessionId) { session, automator ->
                    val nodes =
                        issueNodesAcrossReload(session.keyGuard) {
                            automator.findByText(request.text, request.exact)
                        } ?: return@invokeWithSession reloadRaceExhaustedError()
                    DaemonResponse.Nodes(request.sessionId, nodes)
                }
            is DaemonRequest.FindByContentDescription ->
                invokeWithSession(request.sessionId) { session, automator ->
                    val nodes =
                        issueNodesAcrossReload(session.keyGuard) {
                            automator.findByContentDescription(request.description)
                        } ?: return@invokeWithSession reloadRaceExhaustedError()
                    DaemonResponse.Nodes(request.sessionId, nodes)
                }
            is DaemonRequest.FindByRole ->
                invokeWithSession(request.sessionId) { session, automator ->
                    val nodes =
                        issueNodesAcrossReload(session.keyGuard) {
                            automator.findByRole(request.role)
                        } ?: return@invokeWithSession reloadRaceExhaustedError()
                    DaemonResponse.Nodes(request.sessionId, nodes)
                }
            else -> error("Not a query session command: ${request::class.simpleName}")
        }

    private fun handleInputSessionCommand(request: DaemonRequest): DaemonResponse =
        when (request) {
            is DaemonRequest.Click ->
                invokeResolvedKey(request.sessionId, request.nodeKey) { auto, key ->
                    auto.click(key)
                }
            is DaemonRequest.DoubleClick ->
                invokeResolvedKey(request.sessionId, request.nodeKey) { auto, key ->
                    auto.doubleClick(key)
                }
            is DaemonRequest.LongClick ->
                invokeResolvedKey(request.sessionId, request.nodeKey) { auto, key ->
                    auto.longClick(key, request.holdForMs)
                }
            is DaemonRequest.ScrollWheel ->
                invokeResolvedKey(request.sessionId, request.nodeKey) { auto, key ->
                    auto.scrollWheel(key, request.wheelClicks)
                }
            is DaemonRequest.Swipe -> handleSwipe(request)
            is DaemonRequest.PressKey ->
                invoke(request.sessionId) { automator ->
                    automator.pressKey(request.keyCode, request.modifiers)
                    DaemonResponse.Completed(request.sessionId)
                }
            is DaemonRequest.TypeText ->
                invoke(request.sessionId) { automator ->
                    automator.typeText(request.text)
                    DaemonResponse.Completed(request.sessionId)
                }
            is DaemonRequest.FocusWindow ->
                invoke(request.sessionId) { automator -> focusWindowResponse(automator, request) }
            else -> error("Not an input session command: ${request::class.simpleName}")
        }

    private fun handleSwipe(request: DaemonRequest.Swipe): DaemonResponse =
        invokeWithSession(request.sessionId) { session, automator ->
            val guard = session.keyGuard
            if (guard == null) {
                automator.swipe(
                    fromNodeKey = request.fromNodeKey,
                    toNodeKey = request.toNodeKey,
                    startX = request.startX,
                    startY = request.startY,
                    endX = request.endX,
                    endY = request.endY,
                    steps = request.steps,
                    durationMs = request.durationMs,
                )
            } else {
                val staleKey =
                    guard.dispatchKeys(request.fromNodeKey, request.toNodeKey) { from, to ->
                        automator.swipe(
                            fromNodeKey = from,
                            toNodeKey = to,
                            startX = request.startX,
                            startY = request.startY,
                            endX = request.endX,
                            endY = request.endY,
                            steps = request.steps,
                            durationMs = request.durationMs,
                        )
                    }
                if (staleKey != null) {
                    return@invokeWithSession staleNodeKeyError(staleKey)
                }
            }
            DaemonResponse.Completed(request.sessionId)
        }

    private fun invokeResolvedKey(
        sessionId: String,
        nodeKey: String,
        op: (DaemonSessionAutomator, String) -> Unit,
    ): DaemonResponse =
        invokeWithSession(sessionId) { session, automator ->
            val guard = session.keyGuard
            if (guard == null) {
                op(automator, nodeKey)
            } else if (!guard.dispatch(nodeKey) { raw -> op(automator, raw) }) {
                return@invokeWithSession staleNodeKeyError(nodeKey)
            }
            DaemonResponse.Completed(sessionId)
        }

    private fun invoke(
        sessionId: String,
        operation: (DaemonSessionAutomator) -> DaemonResponse,
    ): DaemonResponse = invokeWithSession(sessionId) { _, automator -> operation(automator) }

    private fun invokeWithSession(
        sessionId: String,
        operation: (DaemonSession, DaemonSessionAutomator) -> DaemonResponse,
    ): DaemonResponse {
        val session = sessionsById[sessionId] ?: return sessionNotFound(sessionId)
        return try {
            operation(session, session.automator)
        } catch (exception: AppSessionException) {
            appSessionError(exception)
        } catch (exception: AppSessionBackendException) {
            DaemonResponse.Error(
                code = DaemonErrorCode.OperationFailed,
                message = "${exception.wireCode}: ${exception.message}",
                category = exception.wireCode,
            )
        } catch (exception: IOException) {
            DaemonResponse.Error(
                code = DaemonErrorCode.OperationFailed,
                message = exception.message ?: "session operation failed",
            )
        }
    }

    override fun close(): Unit =
        synchronized(shutdownLock) {
            if (shutdownRecordingOutcomes != null) return
            RequestDiagnostics.clear()
            val snapshot: List<Pair<String, DaemonSession>>
            val ownedGates: List<Pair<String, CountDownLatch>>
            val waitGates: List<CountDownLatch>
            synchronized(this) {
                shutdown = true
                snapshot = sessionsById.entries.map { it.key to it.value }
                sessionsById.clear()
                val owned = mutableListOf<Pair<String, CountDownLatch>>()
                for ((sessionId, _) in snapshot) {
                    // Do not overwrite a gate owned by an in-flight per-session detach.
                    if (!detachingBySessionId.containsKey(sessionId)) {
                        val gate = CountDownLatch(1)
                        detachingBySessionId[sessionId] = gate
                        owned += sessionId to gate
                    }
                }
                ownedGates = owned
                waitGates = detachingBySessionId.values.toList()
            }
            val ownedSessionIds = ownedGates.map { it.first }.toSet()
            val recordingOutcomes = mutableListOf<DaemonResponse.FinalizedRecording>()
            // Outside the monitor after clear so wait finally-blocks and sibling work can finish.
            snapshot.forEach { (sessionId, session) ->
                if (sessionId !in ownedSessionIds) return@forEach
                val ownedGate = ownedGates.first { it.first == sessionId }.second
                val hotReload = session.retire()
                try {
                    if (session.automator is AppSessionAutomator) {
                        session.automator.close()
                        session.awaitIdleAccessibility(APP_DETACH_ACCESSIBILITY_DRAIN_MS)
                        hotReload?.close()
                        session.awaitIdleWaitsWithin(APP_DETACH_WAIT_DRAIN_MS)
                        return@forEach
                    }
                    session.awaitIdleAccessibility()
                    session.automator
                        .finalizeWithReport(session.sessionId, emptySet())
                        ?.let(recordingOutcomes::add)
                    hotReload?.close()
                    session.automator.close()
                    session.awaitIdleWaits()
                } finally {
                    synchronized(this) {
                        if (detachingBySessionId[sessionId] === ownedGate) {
                            detachingBySessionId.remove(sessionId)
                        }
                    }
                    ownedGate.countDown()
                }
            }
            // Join concurrent detach teardowns so Shutdown does not race agent close.
            waitGates.forEach { gate ->
                runCatching { gate.await(ATTACH_WAIT_DETACH_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            }
            shutdownRecordingOutcomes = recordingOutcomes
        }
}

internal const val WAIT_DRAIN_TIMEOUT_MS: Long = 90_000
internal const val WAIT_DRAIN_MARGIN_MS: Long = 5_000
internal const val WAIT_DRAIN_POLL_MS: Long = 10
/**
 * Attach must outlive detach's [DaemonSession.awaitIdleWaits] budget: max(default drain, tracked
 * wait remaining + margin). Headroom covers long client wait timeouts still draining after close.
 */
private const val ATTACH_WAIT_DETACH_TIMEOUT_MS: Long =
    WAIT_DRAIN_TIMEOUT_MS + WAIT_DRAIN_MARGIN_MS + 120_000
internal const val NANOS_PER_MS: Long = 1_000_000
/**
 * Bounded drain for an app session whose helper was just cancelled; never holds detach on a stuck
 * call.
 */
internal const val APP_DETACH_ACCESSIBILITY_DRAIN_MS: Long = 250
/**
 * Wait drains are already cancelled with the session; app detach does not wait for long budgets.
 */
internal const val APP_DETACH_WAIT_DRAIN_MS: Long = 250

private fun waitRequestFields(request: DaemonRequest): Pair<String, Long> =
    when (request) {
        is DaemonRequest.WaitForNode -> request.sessionId to request.timeoutMs
        is DaemonRequest.WaitUntilGone -> request.sessionId to request.timeoutMs
        is DaemonRequest.WaitForVisualIdle -> request.sessionId to request.timeoutMs
        is DaemonRequest.WaitForReloadSettled -> request.sessionId to request.timeoutMs
        else -> error("not a wait request")
    }

private fun runWaitRequest(
    session: DaemonSession,
    request: DaemonRequest,
    hotReloadSessionFactory: (Long) -> HotReloadCapability?,
): DaemonResponse =
    when (request) {
        is DaemonRequest.WaitForNode -> {
            val gen = session.keyGuard?.snapshotGeneration() ?: 0L
            val rawNode =
                session.automator.waitForNode(
                    tag = request.tag,
                    text = request.text,
                    timeoutMs = request.timeoutMs,
                    pollIntervalMs = request.pollIntervalMs,
                )
            val stamped =
                stampNodeIfCurrentGeneration(session.keyGuard, gen, rawNode)
                    ?: return DaemonResponse.Error(
                        code = DaemonErrorCode.OperationFailed,
                        message =
                            "No node found with key=${rawNode.key} (reload settled during wait)",
                        category = "nodeNotFound",
                    )
            DaemonResponse.Nodes(request.sessionId, listOf(stamped))
        }
        is DaemonRequest.WaitUntilGone -> waitUntilGoneResponse(session.automator, request)
        is DaemonRequest.WaitForVisualIdle -> {
            session.automator.waitForVisualIdle(
                timeoutMs = request.timeoutMs,
                stableFrames = request.stableFrames,
                pollIntervalMs = request.pollIntervalMs,
            )
            DaemonResponse.Completed(request.sessionId)
        }
        is DaemonRequest.WaitForReloadSettled -> {
            if (session.automator is AppSessionAutomator) {
                throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForSession,
                    "waitForReloadSettled is not offered for app sessions",
                )
            }
            val hotReload =
                session.hotReloadSession ?: discoverHotReload(session, hotReloadSessionFactory)
            if (hotReload == null) {
                DaemonResponse.Error(
                    code = DaemonErrorCode.HotReloadUnavailable,
                    message = "hot reload is not available for this session",
                    category = ReloadSettleErrorCategory.HOT_RELOAD_UNAVAILABLE,
                )
            } else {
                mapReloadSettleOutcome(
                    hotReload.waitForReloadSettled(request.timeoutMs),
                    request.sessionId,
                    request.timeoutMs,
                )
            }
        }
        else -> error("not a wait request: ${request::class.simpleName}")
    }

private fun discoverHotReload(
    session: DaemonSession,
    factory: (Long) -> HotReloadCapability?,
): HotReloadCapability? =
    synchronized(session) {
        session.hotReloadSession?.let {
            return@synchronized it
        }
        if (session.retired) return@synchronized null
        val discovered = factory(session.summary.targetPid) ?: return@synchronized null
        val guard = session.keyGuard ?: ReloadAwareKeyGuard().also { session.keyGuard = it }
        discovered.setReloadSettledListener { guard.onReload() }
        (discovered as? HotReloadSession)?.start()
        session.hotReloadSession = discovered
        discovered
    }

private const val AGENT_RUNTIME_JAR_PROPERTY: String = "dev.sebastiano.spectre.agent.runtimeJar"

private fun installEmbeddedAgentRuntimeIfNeeded() {
    if (System.getProperty(AGENT_RUNTIME_JAR_PROPERTY) != null) return
    EmbeddedAgentRuntime.install()?.let { runtime ->
        System.setProperty(AGENT_RUNTIME_JAR_PROPERTY, runtime.toString())
    }
}

/**
 * Creates an HR capability when the target already exposes a port, or when it only advertises a
 * pid-file path (port may appear shortly after attach while HR finishes writing the file).
 */
private fun defaultHotReloadCapability(targetPid: Long): HotReloadCapability? {
    // autoStart=false: attach wires the invalidation listener then calls start().
    if (HotReloadPortDiscovery.discover(targetPid) != null) {
        return HotReloadSession.forTargetPid(targetPid, autoStart = false)
    }
    // Port not readable yet, but a pid-file property means HR is (or will be) present.
    val args =
        try {
            ProcessHandle.of(targetPid)
                .orElse(null)
                ?.info()
                ?.arguments()
                ?.orElse(null)
                ?.toList()
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    val pidFile = HotReloadPortDiscovery.parsePidFilePathFromJvmArgs(args) ?: return null
    return HotReloadSession.forTargetPid(
        targetPid = targetPid,
        explicitPidFile = pidFile,
        autoStart = false,
    )
}

private fun listJvmProcesses(
    discovery: DaemonJvmProcessDiscovery,
    requesterPid: Long,
): DaemonResponse = attachPreflightFailure() ?: discovery.list(requesterPid)

private fun attachPreflightFailure(): DaemonResponse.Error? =
    jdkPreflightError()?.let { message ->
        DaemonResponse.Error(code = DaemonErrorCode.AttachFailed, message = message)
    }

internal fun appSessionError(exception: AppSessionException): DaemonResponse.Error =
    DaemonResponse.Error(
        code =
            when (exception.code) {
                AppSessionErrorCode.UnsupportedForSession,
                AppSessionErrorCode.UnsupportedForBinding -> DaemonErrorCode.UnsupportedForSession
                else -> DaemonErrorCode.OperationFailed
            },
        message = exception.message ?: exception.code.wireName,
        category = exception.code.wireName,
    )

internal fun sessionNotFound(sessionId: String): DaemonResponse.Error =
    DaemonResponse.Error(
        code = DaemonErrorCode.SessionNotFound,
        message = "session not found: $sessionId",
    )

private fun stillDetachingError(targetPid: Long): DaemonResponse.Error =
    DaemonResponse.Error(
        code = DaemonErrorCode.AttachFailed,
        message = "previous session for pid $targetPid is still detaching; retry attach shortly",
    )

/**
 * Waits until [latch] returns null, or until [timeoutMs] elapses. Returns false on timeout while a
 * latch is still present.
 */
private fun awaitCountDownLatch(timeoutMs: Long, latch: () -> CountDownLatch?): Boolean {
    val deadlineNs = deadlineAfterMillis(timeoutMs)
    while (true) {
        val gate = latch() ?: return true
        val remainingMs = remainingRegistryMillis(deadlineNs)
        if (remainingMs == 0L) return false
        if (!gate.await(remainingMs, TimeUnit.MILLISECONDS)) return false
    }
}

internal fun writeCapture(
    request: DaemonRequest.Capture,
    automator: DaemonSessionAutomator,
    liveSessionIds: Set<String>,
    accessibilityHandler: AccessibilityDaemonHandler,
    sessionTarget: ((Int) -> SessionAccessibilityTarget?)? = null,
    verifyAccessibilityTarget: (() -> DaemonResponse?)? = null,
): DaemonResponse {
    if (request.allowAccessibilityEnable && request.source != DaemonCaptureSource.Accessibility) {
        return DaemonResponse.Error(
            DaemonErrorCode.ProtocolError,
            "allowAccessibilityEnable requires the accessibility capture source",
        )
    }
    if (request.source == DaemonCaptureSource.Compose) {
        return CaptureArtifactStore.write(
            request.sessionId,
            automator.capture(request.windowIndex),
            request.outDir,
            liveSessionIds,
        )
    }
    val treeRequest =
        DaemonRequest.AccessibilityTree(
            sessionId = request.sessionId,
            windowIndex = request.windowIndex,
            allowAccessibilityEnable = request.allowAccessibilityEnable,
        )
    val tree =
        sessionTarget?.let { resolver ->
            accessibilityHandler.handle(treeRequest) { _, index -> resolver(index) }
        } ?: accessibilityHandler.handle(treeRequest)
    return when (tree) {
        is DaemonResponse.AccessibilitySnapshotResult -> {
            val pngBytes = automator.capture(request.windowIndex).pngBytes
            verifyAccessibilityTarget?.invoke()
                ?: CaptureArtifactStore.writeAccessibility(
                    sessionId = request.sessionId,
                    windowIndex = request.windowIndex,
                    pngBytes = pngBytes,
                    snapshot = tree.snapshot,
                    outDir = request.outDir,
                    liveSessionIds = liveSessionIds,
                )
        }
        is DaemonResponse.AccessibilityErrorResult,
        is DaemonResponse.Error -> verifyAccessibilityTarget?.invoke() ?: tree
        else -> error("unexpected accessibility response")
    }
}

private fun sessionSummaryFor(
    targetPid: Long,
    sessionInfo: DaemonSessionInfo? = null,
): DaemonSessionSummary =
    DaemonSessionSummary(
        sessionId = "pid-$targetPid",
        targetPid = targetPid,
        sessionInfo = sessionInfo,
    )

private fun RecordingResult.toDiagnostics(): DaemonResponse.RecordingDiagnostics =
    DaemonResponse.RecordingDiagnostics(droppedFrames, cropFixedAtStart)

private fun DaemonSessionAutomator.finalizeWithReport(
    sessionId: String,
    remainingLive: Set<String>,
): DaemonResponse.FinalizedRecording? {
    val path = recordingStatus().outputPath
    val finalized = runCatching { finalizeRecording(remainingLive) }
    val result = finalized.getOrNull()
    val output = result?.output?.toString() ?: path ?: return null
    val error = finalized.exceptionOrNull()
    return DaemonResponse.FinalizedRecording(
            sessionId,
            output,
            error?.message ?: error?.javaClass?.simpleName,
        )
        .also { it.diagnostics = result?.toDiagnostics() }
}
