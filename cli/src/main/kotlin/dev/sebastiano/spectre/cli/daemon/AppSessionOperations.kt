package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.core.app.PinnedProcess
import java.io.IOException

/** App-session open and accessibility-tree routing kept out of the main registry body. */
internal class AppSessionOperations(
    private val lock: Any,
    private val sessionsById: MutableMap<String, DaemonSession>,
    private val isShutdown: () -> Boolean,
    private val backendFactory: () -> AppSessionBackend,
) {
    private val appSessionNumbersByPid: MutableMap<Long, Long> = mutableMapOf()
    private val launches = AppLaunchOperations(backendFactory, isShutdown)

    fun isAppSession(sessionId: String?): Boolean =
        synchronized(lock) {
            sessionId != null && sessionsById[sessionId]?.automator is AppSessionAutomator
        }

    /** Handles requests that only app sessions support; null means another handler owns it. */
    fun handleAppOnly(request: DaemonRequest): DaemonResponse? =
        when (request) {
            is DaemonRequest.Open -> open(request)
            is DaemonRequest.LaunchApp ->
                launches.launch(request) { pinned, app ->
                    openPinned(pinned.pid, null, app, pinned)
                }
            DaemonRequest.ListApps -> listApps()
            is DaemonRequest.FindAppNode -> findNodes(request) ?: appSessionOnly("findAppNode")
            is DaemonRequest.Act -> act(request) ?: appSessionOnly("act")
            else -> null
        }

    private fun listApps(): DaemonResponse =
        try {
            val owners = backendFactory().use { it.apps() }
            val apps =
                owners.apps.map { app ->
                    val command =
                        ProcessHandle.of(app.pid).flatMap { it.info().command() }.orElse(null)
                    app.copy(name = command?.substringAfterLast('/')?.substringAfterLast('\\'))
                }
            DaemonResponse.Apps(apps, owners.discovery, owners.notes)
        } catch (exception: AppSessionBackendException) {
            openPinFailure(exception.wireCode, exception.message ?: exception.wireCode)
        } catch (exception: IOException) {
            openPinFailure(null, exception.message ?: "could not list apps")
        } catch (exception: IllegalArgumentException) {
            openPinFailure(null, exception.message ?: "could not list apps")
        }

    private fun appSessionOnly(operation: String): DaemonResponse.Error =
        DaemonResponse.Error(
            DaemonErrorCode.UnsupportedForSession,
            "$operation is only available for app sessions",
            category = AppSessionErrorCode.UnsupportedForSession.wireName,
        )

    fun open(request: DaemonRequest.Open): DaemonResponse {
        if (request.pid <= 0) {
            return DaemonResponse.Error(DaemonErrorCode.ProtocolError, "open pid must be positive")
        }
        val selector =
            try {
                request.window?.let(AppWindowSelector::parse)
            } catch (exception: IllegalArgumentException) {
                return DaemonResponse.Error(
                    DaemonErrorCode.ProtocolError,
                    exception.message ?: "invalid window selector",
                )
            }
        return openPinned(request.pid, selector)
    }

    /**
     * @param launched stopped when the session closes, if Spectre started the app.
     * @param expected the process that must still have [pid], if it was pinned before.
     */
    private fun openPinned(
        pid: Long,
        selector: AppWindowSelector?,
        launched: AutoCloseable? = null,
        expected: PinnedProcess? = null,
    ): DaemonResponse {
        val backend =
            synchronized(lock) {
                if (isShutdown()) return shuttingDown()
                backendFactory()
            }
        val pinOutcome = pinProcess(backend, pid)
        if (pinOutcome is PinOutcome.Failure) {
            backend.close()
            return pinOutcome.error
        }
        val pinned = (pinOutcome as PinOutcome.Pinned).process
        if (expected != null && pinned != expected) {
            backend.close()
            return openPinFailure("target-exited", "process $pid was replaced by another")
        }
        return synchronized(lock) {
            if (isShutdown()) {
                backend.close()
                return@synchronized shuttingDown()
            }
            val slot = (appSessionNumbersByPid[pid] ?: 0L) + 1L
            appSessionNumbersByPid[pid] = slot
            val sessionId = "app-${pid}-$slot"
            val automator =
                AppSessionAutomator(
                    sessionId = sessionId,
                    pinnedProcess = pinned,
                    backend = backend,
                    windowSelector = selector,
                    launchedApp = launched,
                )
            sessionsById[sessionId] =
                DaemonSession(
                    summary = DaemonSessionSummary(sessionId, pid, null),
                    automator = automator,
                )
            DaemonResponse.Opened(sessionId, pid)
        }
    }

    private sealed interface PinOutcome {
        data class Pinned(val process: PinnedProcess) : PinOutcome

        data class Failure(val error: DaemonResponse.Error) : PinOutcome
    }

    private fun pinProcess(backend: AppSessionBackend, pid: Long): PinOutcome =
        try {
            PinOutcome.Pinned(backend.pin(pid))
        } catch (exception: AppSessionBackendException) {
            PinOutcome.Failure(
                openPinFailure(
                    exception.wireCode,
                    exception.message ?: exception.wireCode,
                )
            )
        } catch (exception: AppSessionException) {
            PinOutcome.Failure(appSessionError(exception))
        } catch (exception: IOException) {
            PinOutcome.Failure(
                openPinFailure(null, exception.message ?: "could not pin process $pid")
            )
        } catch (exception: IllegalArgumentException) {
            PinOutcome.Failure(
                openPinFailure(null, exception.message ?: "could not pin process $pid")
            )
        } catch (exception: IllegalStateException) {
            PinOutcome.Failure(
                openPinFailure(null, exception.message ?: "could not pin process $pid")
            )
        }

    /** Returns null when the session is not an app session so attached handling can proceed. */
    fun findNodes(request: DaemonRequest.FindAppNode): DaemonResponse? {
        val session = synchronized(lock) { sessionsById[request.sessionId] } ?: return null
        val automator = session.automator as? AppSessionAutomator ?: return null
        return try {
            when (val result = automator.findAppNodes(request)) {
                is AppSessionAutomator.FindResult.Nodes ->
                    DaemonResponse.AppNodes(request.sessionId, result.nodes, result.notes)
                is AppSessionAutomator.FindResult.Error -> result.response
            }
        } catch (exception: AppSessionException) {
            appSessionError(exception)
        } catch (exception: IOException) {
            DaemonResponse.Error(
                DaemonErrorCode.OperationFailed,
                exception.message ?: "app session find failed",
            )
        }
    }

    fun act(request: DaemonRequest.Act): DaemonResponse? {
        val session = synchronized(lock) { sessionsById[request.sessionId] } ?: return null
        val automator = session.automator as? AppSessionAutomator ?: return null
        return try {
            when (val result = automator.act(request)) {
                is AppSessionAutomator.ActResult.Outcome -> {
                    val outcome = result.outcome
                    DaemonResponse.Acted(
                        sessionId = request.sessionId,
                        submission = outcome.submission.wireName,
                        effect = outcome.effect.wireName,
                        sideEffects =
                            outcome.sideEffects.map { effect ->
                                when (effect) {
                                    dev.sebastiano.spectre.core.app.ActionSideEffect.Activation ->
                                        DaemonResponse.ActionSideEffectResult("activation")
                                    dev.sebastiano.spectre.core.app.ActionSideEffect.FocusChange ->
                                        DaemonResponse.ActionSideEffectResult("focus-change")
                                    is dev.sebastiano.spectre.core.app.ActionSideEffect.CleanupFailed ->
                                        DaemonResponse.ActionSideEffectResult(
                                            "cleanup-failed",
                                            effect.detail,
                                        )
                                }
                            },
                    )
                }
                is AppSessionAutomator.ActResult.Error -> result.response
            }
        } catch (exception: AppSessionException) {
            appSessionError(exception)
        } catch (exception: AppSessionBackendException) {
            DaemonResponse.Error(
                DaemonErrorCode.OperationFailed,
                "${exception.wireCode}: ${exception.message}",
                category = exception.wireCode,
            )
        } catch (exception: IOException) {
            DaemonResponse.Error(
                DaemonErrorCode.OperationFailed,
                exception.message ?: "app session act failed",
            )
        }
    }

    fun windows(request: DaemonRequest.Windows): DaemonResponse? {
        val session = synchronized(lock) { sessionsById[request.sessionId] } ?: return null
        val automator = session.automator as? AppSessionAutomator ?: return null
        return try {
            val list = automator.appWindows()
            DaemonResponse.AppWindows(
                sessionId = request.sessionId,
                discovery = list.discovery,
                windows = list.windows,
                notes = list.notes,
            )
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
                DaemonErrorCode.OperationFailed,
                exception.message ?: "app session windows failed",
            )
        }
    }

    /** Returns null when the session is not an app session so attached handling can proceed. */
    fun accessibilityTree(request: DaemonRequest.AccessibilityTree): DaemonResponse? {
        val sessionId = request.sessionId ?: return null
        val appSession =
            synchronized(lock) {
                if (isShutdown()) return shuttingDown()
                val session = sessionsById[sessionId]
                if (session?.automator is AppSessionAutomator) {
                    session.activeAccessibility.incrementAndGet()
                    session
                } else {
                    null
                }
            } ?: return null
        return try {
            (appSession.automator as AppSessionAutomator).accessibilitySnapshot(request)
        } finally {
            appSession.finishAccessibility()
        }
    }

    private fun openPinFailure(wireCode: String?, message: String): DaemonResponse.Error =
        if (wireCode == null) {
            DaemonResponse.Error(DaemonErrorCode.OperationFailed, message)
        } else {
            DaemonResponse.Error(
                DaemonErrorCode.OperationFailed,
                "$wireCode: $message",
                category = wireCode,
            )
        }

    private fun shuttingDown(): DaemonResponse.Error =
        DaemonResponse.Error(
            DaemonErrorCode.ShutdownInProgress,
            "daemon shutdown is already in progress",
        )
}
