package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.AtomicCaptureResult
import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.NodeSnapshotDto
import dev.sebastiano.spectre.agent.transport.WindowIdentityDto
import dev.sebastiano.spectre.agent.transport.WindowSummaryDto
import dev.sebastiano.spectre.core.app.ActionOutcome
import dev.sebastiano.spectre.core.app.AppNodeSelector
import dev.sebastiano.spectre.core.app.AppNodeSelectorTarget
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.core.app.PinnedProcess
import dev.sebastiano.spectre.core.app.ProviderFrameId
import dev.sebastiano.spectre.core.app.SnapshotRef
import dev.sebastiano.spectre.core.app.WindowBinding
import dev.sebastiano.spectre.recording.LinuxNativeScreenshotter
import dev.sebastiano.spectre.recording.LinuxX11Recorder
import dev.sebastiano.spectre.recording.RecordingOptions
import dev.sebastiano.spectre.recording.RecordingResult
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/** Parsed `open --window` selector for an app-session window. */
internal sealed interface AppWindowSelector {
    data class Index(val index: Int) : AppWindowSelector

    data class Title(val title: String) : AppWindowSelector

    data class NativeId(val id: String) : AppWindowSelector

    companion object {
        fun parse(raw: String): AppWindowSelector {
            require(raw.isNotBlank()) { "window selector must not be blank" }
            return when {
                raw.startsWith("id:") ->
                    NativeId(
                        raw.removePrefix("id:").also {
                            require(it.isNotBlank()) { "window id selector must not be blank" }
                        }
                    )
                raw.startsWith("title:") ->
                    Title(
                        raw.removePrefix("title:").also {
                            require(it.isNotBlank()) { "window title selector must not be blank" }
                        }
                    )
                raw.startsWith("index:") -> {
                    val value = raw.removePrefix("index:")
                    Index(
                        value.toIntOrNull()?.takeIf { it >= 0 }
                            ?: throw IllegalArgumentException(
                                "window index selector must be a non-negative integer"
                            )
                    )
                }
                raw.all(Char::isDigit) && raw.isNotEmpty() -> Index(raw.toInt())
                else -> Title(raw)
            }
        }
    }
}

/**
 * App-session automator (#683). Tree reads go through the pinned helper backend; Compose-only
 * operations fail with `unsupported-for-session` rather than pretending to work.
 */
@OptIn(ExperimentalSpectreAgentApi::class)
@Suppress(
    "TooManyFunctions"
) // Implements DaemonSessionAutomator; unsupported entries still name op.
internal class AppSessionAutomator(
    val sessionId: String,
    val pinnedProcess: PinnedProcess,
    private val backend: AppSessionBackend,
    private val windowSelector: AppWindowSelector?,
    private val recording: DaemonSessionRecording =
        DaemonSessionRecording(
            sessionId = sessionId,
            targetPid = pinnedProcess.pid,
            windowIdentities = { error("app sessions select windows by native id") },
        ),
) : DaemonSessionAutomator {
    private val closed = AtomicBoolean(false)

    fun accessibilitySnapshot(request: DaemonRequest.AccessibilityTree): DaemonResponse {
        if (closed.get()) return detachedError()
        val response =
            try {
                backend.snapshot(
                    pinned = pinnedProcess,
                    maximumDepth = request.maximumDepth,
                    maximumNodeCount = request.maximumNodeCount,
                    timeoutMs = request.timeoutMs,
                    allowAccessibilityEnable = request.allowAccessibilityEnable,
                )
            } catch (exception: AppSessionException) {
                return DaemonResponse.Error(
                    code = appErrorCode(exception.code),
                    message = exception.message ?: exception.code.wireName,
                    category = exception.code.wireName,
                )
            } catch (exception: AppSessionBackendException) {
                return DaemonResponse.Error(
                    code = DaemonErrorCode.OperationFailed,
                    message = "${exception.wireCode}: ${exception.message}",
                    category = exception.wireCode,
                )
            } catch (exception: IOException) {
                if (closed.get()) return detachedError()
                return DaemonResponse.Error(
                    code = DaemonErrorCode.OperationFailed,
                    message = exception.message ?: "app session helper failed",
                )
            }
        if (closed.get()) return detachedError()
        return when (response) {
            is AccessibilitySnapshotResponse.Success ->
                selectWindow(response.snapshot, request, response.snapshotId ?: 0L)
            is AccessibilitySnapshotResponse.Failure -> {
                val error = response.error
                val filtered =
                    error.partialSnapshot?.let { partial ->
                        when (val choice = chooseWindow(partial, request)) {
                            is WindowChoice.Selected -> filterSnapshot(partial, choice.window)
                            is WindowChoice.Failed -> null
                        }
                    }
                DaemonResponse.AccessibilityErrorResult(error.copy(partialSnapshot = filtered))
            }
        }
    }

    private sealed interface WindowChoice {
        data class Selected(val window: AccessibilityWindow) : WindowChoice

        data class Failed(val message: String) : WindowChoice
    }

    fun appWindows(): AppSessionWindowList {
        if (closed.get()) throw IOException("app session is detached")
        return backend.windows(pinnedProcess)
    }

    private fun selectWindow(
        snapshot: AccessibilitySnapshot,
        request: DaemonRequest.AccessibilityTree,
        snapshotId: Long,
    ): DaemonResponse =
        when (val choice = chooseWindow(snapshot, request)) {
            is WindowChoice.Failed -> windowFailure(choice.message)
            is WindowChoice.Selected -> {
                val filtered = filterSnapshot(snapshot, choice.window)
                val withRefs =
                    filtered.copy(
                        nodes =
                            filtered.nodes.map { node ->
                                node.copy(ref = refFor(snapshotId, choice.window.key, node.key))
                            }
                    )
                DaemonResponse.AccessibilitySnapshotResult(withRefs)
            }
        }

    private fun refFor(snapshotId: Long, windowKey: String, nodeKey: String): String =
        AppSnapshotRefCodec.encode(
            SnapshotRef(
                sessionId = sessionId,
                windowBinding = WindowBinding.ProviderFrame(ProviderFrameId(windowKey)),
                snapshotId = snapshotId,
                nodeKey = nodeKey,
            )
        )

    sealed interface ActResult {
        data class Outcome(val outcome: ActionOutcome) : ActResult

        data class Error(val response: DaemonResponse) : ActResult
    }

    fun act(request: DaemonRequest.Act): ActResult {
        if (closed.get()) return ActResult.Error(detachedError())
        val decoded =
            try {
                AppSnapshotRefCodec.decode(request.ref)
            } catch (exception: IllegalArgumentException) {
                return ActResult.Error(staleRef("invalid snapshot ref: ${exception.message}"))
            }
        if (decoded.sessionId != sessionId) {
            return ActResult.Error(staleRef("snapshot ref belongs to another session"))
        }
        return try {
            ActResult.Outcome(
                backend.act(
                    snapshotId = decoded.snapshotId,
                    nodeKey = decoded.nodeKey,
                    action = request.action,
                    value = request.value,
                    timeoutMs = request.timeoutMs,
                )
            )
        } catch (exception: AppSessionException) {
            ActResult.Error(appSessionError(exception))
        } catch (exception: AppSessionBackendException) {
            ActResult.Error(
                DaemonResponse.Error(
                    DaemonErrorCode.OperationFailed,
                    "${exception.wireCode}: ${exception.message}",
                    category = exception.wireCode,
                )
            )
        } catch (exception: IOException) {
            if (closed.get()) ActResult.Error(detachedError())
            else
                ActResult.Error(
                    DaemonResponse.Error(
                        DaemonErrorCode.OperationFailed,
                        exception.message ?: "app session action failed",
                    )
                )
        }
    }

    private fun staleRef(message: String): DaemonResponse.Error =
        DaemonResponse.Error(
            DaemonErrorCode.OperationFailed,
            message,
            category = AppSessionErrorCode.StaleRef.wireName,
        )

    sealed interface FindResult {
        data class Nodes(val nodes: List<AccessibilityNode>) : FindResult

        data class Error(val response: DaemonResponse) : FindResult
    }

    private sealed interface SnapshotLoad {
        data class Loaded(val snapshot: AccessibilitySnapshot, val snapshotId: Long) : SnapshotLoad

        data class Failed(val response: DaemonResponse) : SnapshotLoad
    }

    private fun loadSnapshot(
        maximumDepth: Int,
        maximumNodeCount: Int,
        timeoutMs: Long,
        allowAccessibilityEnable: Boolean,
    ): SnapshotLoad {
        if (closed.get()) return SnapshotLoad.Failed(detachedError())
        val response =
            try {
                backend.snapshot(
                    pinned = pinnedProcess,
                    maximumDepth = maximumDepth,
                    maximumNodeCount = maximumNodeCount,
                    timeoutMs = timeoutMs,
                    allowAccessibilityEnable = allowAccessibilityEnable,
                )
            } catch (exception: AppSessionException) {
                return SnapshotLoad.Failed(
                    DaemonResponse.Error(
                        code = appErrorCode(exception.code),
                        message = exception.message ?: exception.code.wireName,
                        category = exception.code.wireName,
                    )
                )
            } catch (exception: AppSessionBackendException) {
                return SnapshotLoad.Failed(
                    DaemonResponse.Error(
                        code = DaemonErrorCode.OperationFailed,
                        message = "${exception.wireCode}: ${exception.message}",
                        category = exception.wireCode,
                    )
                )
            } catch (exception: IOException) {
                if (closed.get()) return SnapshotLoad.Failed(detachedError())
                return SnapshotLoad.Failed(
                    DaemonResponse.Error(
                        code = DaemonErrorCode.OperationFailed,
                        message = exception.message ?: "app session helper failed",
                    )
                )
            }
        if (closed.get()) return SnapshotLoad.Failed(detachedError())
        return when (response) {
            is AccessibilitySnapshotResponse.Success ->
                SnapshotLoad.Loaded(response.snapshot, response.snapshotId ?: 0L)
            is AccessibilitySnapshotResponse.Failure ->
                SnapshotLoad.Failed(DaemonResponse.AccessibilityErrorResult(response.error))
        }
    }

    fun findAppNodes(request: DaemonRequest.FindAppNode): FindResult {
        val load =
            loadSnapshot(
                request.maximumDepth,
                request.maximumNodeCount,
                request.timeoutMs,
                request.allowAccessibilityEnable,
            )
        if (load is SnapshotLoad.Failed)
            return FindResult.Error(restrictPartial(load.response, request))
        val loaded = load as SnapshotLoad.Loaded
        val snapshot = loaded.snapshot
        val snapshotId = loaded.snapshotId
        val sessionWindow =
            if (request.window != null) null else resolveSessionWindowKey(snapshot, request)
        if (sessionWindow is SessionWindowKey.Failed) {
            return FindResult.Error(
                DaemonResponse.AccessibilityErrorResult(
                    AccessibilityError(AccessibilityErrorCode.TargetNotFound, sessionWindow.message)
                )
            )
        }
        val selector =
            try {
                AppNodeSelector(
                    id = request.id,
                    role = request.role,
                    name = request.name,
                    states = request.states.toSet(),
                    window = request.window,
                )
            } catch (exception: IllegalArgumentException) {
                return FindResult.Error(
                    DaemonResponse.AccessibilityErrorResult(
                        AccessibilityError(
                            AccessibilityErrorCode.Unknown,
                            exception.message ?: "invalid app node selector",
                            rawCode = "invalid-request",
                        )
                    )
                )
            }
        val sessionWindowKey = (sessionWindow as? SessionWindowKey.Resolved)?.key
        val matches =
            snapshot.nodes.mapNotNull { node ->
                val window =
                    snapshot.windows.firstOrNull { candidate ->
                        node.key == candidate.key || node.key.startsWith("${candidate.key}/")
                    } ?: return@mapNotNull null
                if (sessionWindowKey != null && window.key != sessionWindowKey)
                    return@mapNotNull null
                val target = nodeSelectorTarget(node, window, snapshot.windows.indexOf(window))
                if (!selector.matches(target)) return@mapNotNull null
                node.copy(ref = refFor(snapshotId, window.key, node.key))
            }
        return FindResult.Nodes(matches)
    }

    /** Keeps nodes outside the session's selected window out of partial error snapshots. */
    private fun restrictPartial(
        response: DaemonResponse,
        request: DaemonRequest.FindAppNode,
    ): DaemonResponse {
        if (response !is DaemonResponse.AccessibilityErrorResult || windowSelector == null) {
            return response
        }
        val partial = response.error.partialSnapshot ?: return response
        val key = (resolveSessionWindowKey(partial, request) as? SessionWindowKey.Resolved)?.key
        val window = partial.windows.firstOrNull { it.key == key }
        return DaemonResponse.AccessibilityErrorResult(
            response.error.copy(partialSnapshot = window?.let { filterSnapshot(partial, it) })
        )
    }

    private sealed interface SessionWindowKey {
        data class Resolved(val key: String?) : SessionWindowKey

        data class Failed(val message: String) : SessionWindowKey
    }

    private fun resolveSessionWindowKey(
        snapshot: AccessibilitySnapshot,
        request: DaemonRequest.FindAppNode,
    ): SessionWindowKey {
        if (windowSelector == null) return SessionWindowKey.Resolved(null)
        val treeRequest =
            DaemonRequest.AccessibilityTree(
                sessionId = request.sessionId,
                windowIndex = 0,
                maximumDepth = request.maximumDepth,
                maximumNodeCount = request.maximumNodeCount,
                timeoutMs = request.timeoutMs,
                allowAccessibilityEnable = request.allowAccessibilityEnable,
            )
        return when (val choice = chooseWindow(snapshot, treeRequest)) {
            is WindowChoice.Selected -> SessionWindowKey.Resolved(choice.window.key)
            is WindowChoice.Failed -> SessionWindowKey.Failed(choice.message)
        }
    }

    private fun nodeSelectorTarget(
        node: AccessibilityNode,
        window: AccessibilityWindow,
        windowIndex: Int,
    ): AppNodeSelectorTarget =
        object : AppNodeSelectorTarget {
            override val key: String = node.key
            override val windowKey: String = window.key
            override val windowTitle: String? = window.title
            override val windowIndex: Int = windowIndex
            override val id: String? = node.id
            override val role: String? = node.role
            override val platformRole: String? = node.platformRole
            override val name: String? = node.name
            override val states: List<String> = node.states
        }

    private fun chooseWindow(
        snapshot: AccessibilitySnapshot,
        request: DaemonRequest.AccessibilityTree,
    ): WindowChoice {
        val windows = snapshot.windows
        if (windows.isEmpty()) {
            return WindowChoice.Failed("accessibility snapshot has no windows")
        }
        val selector = windowSelector ?: AppWindowSelector.Index(request.windowIndex)
        if (selector is AppWindowSelector.Title) {
            return chooseByTitle(windows, selector.title)
        }
        return chooseNativeWindow(windows, selector, request)
    }

    private fun chooseProviderIndexFallback(
        windows: List<AccessibilityWindow>,
        selector: AppWindowSelector,
    ): WindowChoice =
        when (selector) {
            is AppWindowSelector.Index -> {
                val matches = listOfNotNull(windows.getOrNull(selector.index))
                if (matches.size == 1) WindowChoice.Selected(matches.single())
                else
                    WindowChoice.Failed(
                        "window selector ${describe(selector)} did not match any window; " +
                            "candidates: ${candidates(windows)}"
                    )
            }
            else ->
                WindowChoice.Failed(
                    "window selector ${describe(selector)} requires native window enumeration"
                )
        }

    private fun chooseNativeWindow(
        windows: List<AccessibilityWindow>,
        selector: AppWindowSelector,
        request: DaemonRequest.AccessibilityTree,
    ): WindowChoice {
        val native =
            try {
                backend.windows(pinnedProcess, request.allowAccessibilityEnable)
            } catch (exception: AppSessionBackendException) {
                if (exception.wireCode == "invalid-request" || exception.wireCode == "unknown") {
                    return chooseProviderIndexFallback(windows, selector)
                }
                return WindowChoice.Failed(
                    "could not resolve native window selector ${describe(selector)}: " +
                        "${exception.wireCode}: ${exception.message}"
                )
            } catch (exception: IOException) {
                return WindowChoice.Failed(
                    "could not resolve native window selector ${describe(selector)}: " +
                        (exception.message ?: "helper failed")
                )
            }
        val nativeMatches =
            when (selector) {
                is AppWindowSelector.Index ->
                    listOfNotNull(native.windows.getOrNull(selector.index))
                is AppWindowSelector.NativeId ->
                    native.windows.filter { it.nativeId == selector.id }
                is AppWindowSelector.Title -> error("handled above")
            }
        if (nativeMatches.size != 1) {
            val reason =
                if (nativeMatches.isEmpty()) {
                    "window selector ${describe(selector)} did not match any native window"
                } else {
                    "window selector ${describe(selector)} matched ${nativeMatches.size} native windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${nativeCandidates(native.windows)}")
        }
        return correlateProviderWindow(windows, nativeMatches.single(), selector)
    }

    private fun correlateProviderWindow(
        windows: List<AccessibilityWindow>,
        chosen: AppWindowSummary,
        selector: AppWindowSelector,
    ): WindowChoice {
        val providerKey = chosen.providerKey
        val providerMatches =
            if (providerKey != null) windows.filter { it.key == providerKey } else emptyList()
        val matches =
            if (providerMatches.size == 1) {
                providerMatches
            } else {
                val titleCandidates =
                    if (chosen.title == null) emptyList()
                    else windows.filter { it.title == chosen.title }
                if (titleCandidates.size == 1) {
                    titleCandidates
                } else {
                    windows.filter { window ->
                        val outer = chosen.outerFrame
                        val content = chosen.contentFrame
                        (outer != null && window.bounds.matches(outer)) ||
                            (content != null && window.bounds.matches(content))
                    }
                }
            }
        if (matches.size != 1) {
            val reason =
                if (matches.isEmpty()) {
                    "native window ${describe(selector)} could not be correlated with an " +
                        "accessibility window"
                } else {
                    "native window ${describe(selector)} matched ${matches.size} accessibility " +
                        "windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${candidates(windows)}")
        }
        return WindowChoice.Selected(matches.single())
    }

    private fun chooseByTitle(windows: List<AccessibilityWindow>, title: String): WindowChoice {
        val matches = windows.filter { it.title == title }
        if (matches.size != 1) {
            val reason =
                if (matches.isEmpty()) {
                    "window selector title \"$title\" did not match any window"
                } else {
                    "window selector title \"$title\" matched ${matches.size} windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${candidates(windows)}")
        }
        return WindowChoice.Selected(matches.single())
    }

    private fun AccessibilityRect.matches(rect: AccessibilityRect): Boolean =
        x == rect.x && y == rect.y && width == rect.width && height == rect.height

    private fun nativeCandidates(windows: List<AppWindowSummary>): String =
        windows.joinToString(prefix = "[", postfix = "]") { window ->
            "${window.index} ${window.providerKey ?: window.nativeId ?: "(no id)"} " +
                "${window.title ?: "(untitled)"}"
        }

    private fun filterSnapshot(
        snapshot: AccessibilitySnapshot,
        selected: AccessibilityWindow,
    ): AccessibilitySnapshot {
        val nodes =
            snapshot.nodes.filter { node ->
                node.key == selected.key || node.key.startsWith("${selected.key}/")
            }
        return snapshot.copy(windows = listOf(selected), nodes = nodes)
    }

    private fun windowFailure(message: String): DaemonResponse =
        DaemonResponse.AccessibilityErrorResult(
            AccessibilityError(AccessibilityErrorCode.TargetNotFound, message)
        )

    private fun candidates(windows: List<AccessibilityWindow>): String =
        windows.joinToString(prefix = "[", postfix = "]") { window ->
            "${window.key} ${window.title ?: "(untitled)"}"
        }

    private fun describe(selector: AppWindowSelector): String =
        when (selector) {
            is AppWindowSelector.Index -> "index ${selector.index}"
            is AppWindowSelector.Title -> "title \"${selector.title}\""
            is AppWindowSelector.NativeId -> "id \"${selector.id}\""
        }

    private fun detachedError(): DaemonResponse.Error =
        DaemonResponse.Error(
            code = DaemonErrorCode.OperationFailed,
            message = "unknown: app session detached while the tree read was in flight",
            category = "unknown",
        )

    private fun appErrorCode(code: AppSessionErrorCode): DaemonErrorCode =
        when (code) {
            AppSessionErrorCode.UnsupportedForSession -> DaemonErrorCode.UnsupportedForSession
            AppSessionErrorCode.UnsupportedForBinding -> DaemonErrorCode.UnsupportedForSession
            else -> DaemonErrorCode.OperationFailed
        }

    private fun unsupported(operation: String): Nothing =
        throw AppSessionException(
            AppSessionErrorCode.UnsupportedForSession,
            "$operation is not offered for app sessions",
        )

    override fun windows(): List<WindowSummaryDto> = unsupported("windows")

    override fun windowIdentities(windowIndex: Int?): List<WindowIdentityDto> =
        unsupported("windowIdentities")

    override fun beginWindowChangeCapture(): Long = unsupported("beginWindowChangeCapture")

    override fun endWindowChangeCapture(token: Long): Long = unsupported("endWindowChangeCapture")

    override fun allNodes(): List<NodeSnapshotDto> = unsupported("allNodes")

    override fun findByTestTag(tag: String): List<NodeSnapshotDto> = unsupported("findByTestTag")

    override fun findByText(text: String, exact: Boolean): List<NodeSnapshotDto> =
        unsupported("findByText")

    override fun findByContentDescription(description: String): List<NodeSnapshotDto> =
        unsupported("findByContentDescription")

    override fun findByRole(role: String): List<NodeSnapshotDto> = unsupported("findByRole")

    override fun waitForNode(
        tag: String?,
        text: String?,
        timeoutMs: Long,
        pollIntervalMs: Long,
    ): NodeSnapshotDto = unsupported("waitForNode")

    override fun waitUntilGone(
        tag: String?,
        text: String?,
        timeoutMs: Long,
        pollIntervalMs: Long,
    ): Unit = unsupported("waitUntilGone")

    override fun waitForVisualIdle(timeoutMs: Long, stableFrames: Int, pollIntervalMs: Long): Unit =
        unsupported("waitForVisualIdle")

    override fun click(nodeKey: String): Unit = unsupported("click")

    override fun doubleClick(nodeKey: String): Unit = unsupported("doubleClick")

    override fun longClick(nodeKey: String, holdForMs: Long): Unit = unsupported("longClick")

    override fun swipe(
        fromNodeKey: String?,
        toNodeKey: String?,
        startX: Int?,
        startY: Int?,
        endX: Int?,
        endY: Int?,
        steps: Int,
        durationMs: Long,
    ): Unit = unsupported("swipe")

    override fun scrollWheel(nodeKey: String, wheelClicks: Int): Unit = unsupported("scrollWheel")

    override fun pressKey(keyCode: Int, modifiers: Int): Unit = unsupported("pressKey")

    override fun typeText(text: String): Unit = unsupported("typeText")

    override fun focusWindow(nodeKey: String): Unit = unsupported("focusWindow")

    override fun screenshot(windowIndex: Int?, surfaceId: String?, fullscreen: Boolean): ByteArray {
        if (fullscreen) unsupported("fullscreen screenshot")
        if (surfaceId != null) {
            throw AppSessionException(
                AppSessionErrorCode.UnsupportedForBinding,
                "app sessions have no Compose surfaces; select a window instead of a surface id",
            )
        }
        val xid = resolveNativeXid(windowIndex ?: 0)
        val image =
            try {
                LinuxNativeScreenshotter().captureWindowByXid(xid)
            } catch (exception: IllegalArgumentException) {
                // Thrown before any capture, for example on Wayland, which has no XID capture.
                throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForBinding,
                    exception.message ?: "this window cannot be captured by its native id",
                    exception,
                )
            }
        return encodePng(image)
    }

    private fun encodePng(image: BufferedImage): ByteArray {
        val bytes = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", bytes)) { "PNG encoder is unavailable" }
        return bytes.toByteArray()
    }

    private fun resolveNativeXid(windowIndex: Int): Long {
        val windows =
            try {
                backend.windows(pinnedProcess).windows
            } catch (exception: IOException) {
                throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForBinding,
                    "cannot resolve native window binding: ${exception.message ?: "helper failed"}",
                    exception,
                )
            }
        val chosen =
            when (val selector = windowSelector) {
                null -> windows.getOrNull(windowIndex)
                is AppWindowSelector.Index -> windows.getOrNull(selector.index)
                is AppWindowSelector.Title -> windows.singleOrNull { it.title == selector.title }
                is AppWindowSelector.NativeId -> windows.singleOrNull { it.nativeId == selector.id }
            }
                ?: throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForBinding,
                    "the selected window has no native-window binding",
                )
        if ("native-window" !in chosen.bindings) {
            throw AppSessionException(
                AppSessionErrorCode.UnsupportedForBinding,
                "the selected window has no native-window binding",
            )
        }
        return chosen.nativeId?.toLongOrNull()?.takeIf { it != 0L }
            ?: throw AppSessionException(
                AppSessionErrorCode.UnsupportedForBinding,
                "the native window binding has no usable X11 XID",
            )
    }

    /**
     * No backend can prove that a still and a tree belong to the same window instance (#695), so
     * this never falls back to pairing them by title or frame.
     */
    override fun capture(windowIndex: Int): AtomicCaptureResult =
        throw AppSessionException(
            AppSessionErrorCode.UnsupportedForBinding,
            "capture needs a window still and an accessibility tree that are proven to come from " +
                "the same window, and no platform can prove that yet. Use screenshot and tree " +
                "as separate commands.",
        )

    override fun startRecording(
        outputPath: String?,
        windowIndex: Int,
        fullscreen: Boolean,
    ): String {
        if (fullscreen) {
            throw AppSessionException(
                AppSessionErrorCode.UnsupportedForBinding,
                "fullscreen recording is not offered for app sessions",
            )
        }
        val xid = resolveNativeXid(windowIndex)
        return recording.startWith(outputPath) { destination ->
            LinuxX11Recorder().startWindowByXid(xid, destination, RecordingOptions())
        }
    }

    override fun stopRecording(liveSessionIds: Set<String>): RecordingResult =
        recording.stop(liveSessionIds)

    override fun recordingStatus(): RecordingStatus = recording.status()

    override fun finalizeRecording(remainingLiveSessionIds: Set<String>): RecordingResult? =
        recording.finalizeIfActive(remainingLiveSessionIds)

    /** Stops the accessibility helper so a stuck call ends. A recording keeps running. */
    fun cancelHelper() {
        if (closed.compareAndSet(false, true)) backend.close()
    }

    override fun close() {
        try {
            // The registry finalizes first with the real live sessions; this covers other callers.
            recording.finalizeIfActive(liveSessionIds = emptySet())
        } finally {
            cancelHelper()
        }
    }
}
