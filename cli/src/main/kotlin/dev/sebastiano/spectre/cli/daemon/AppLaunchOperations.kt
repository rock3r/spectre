package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.PinnedProcess
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Starts an app for `launch --app` and waits until it can be inspected. */
internal class AppLaunchOperations(
    private val backendFactory: () -> AppSessionBackend,
    private val isShutdown: () -> Boolean,
    private val startApp: (AppLaunchSpec) -> LaunchedApp = NativeLaunchedApp::start,
    private val descendants: (Long) -> Set<Long> = ::descendantPids,
    private val createDirectory: () -> Path = { Files.createTempDirectory("spectre-app-launch-") },
    private val isLinux: Boolean = System.getProperty("os.name").startsWith("Linux", true),
) {
    /**
     * [openSession] takes ownership of the app when it answers [DaemonResponse.Opened]. In every
     * other case the app is stopped before this returns.
     */
    fun launch(
        request: DaemonRequest.LaunchApp,
        openSession: (PinnedProcess, AutoCloseable) -> DaemonResponse,
    ): DaemonResponse {
        if (request.command.isEmpty() || request.timeoutMs <= 0) {
            return DaemonResponse.Error(
                DaemonErrorCode.ProtocolError,
                "launch needs a command and a positive timeout",
            )
        }
        val directory =
            try {
                requireUsableDiscovery(request)
                createDirectory()
            } catch (exception: IOException) {
                return failure(exception, logs = "")
            } catch (exception: IllegalArgumentException) {
                return failure(exception, logs = "")
            }
        val launch = Launch(request, directory)
        return try {
            launch.run(openSession)
        } catch (exception: IOException) {
            failure(launch.stopAfter(exception), launch.logs)
        } catch (exception: IllegalArgumentException) {
            failure(launch.stopAfter(exception), launch.logs)
        } finally {
            launch.removeReadyDirectory()
        }
    }

    /** Checked before the app starts: without a window list, only the tree can prove readiness. */
    private fun requireUsableDiscovery(request: DaemonRequest.LaunchApp) {
        val discovery = backendFactory().use { it.apps().discovery }
        if (isLinux && discovery == AppWindowDiscovery.Partial && !request.requireTree) {
            throw AppSessionBackendException(
                "tree-required",
                "On Wayland, Spectre can only see windows through the accessibility tree. " +
                    "Add --require-tree.",
            )
        }
    }

    private fun failure(exception: Exception, logs: String): DaemonResponse.Error {
        val category = (exception as? AppSessionBackendException)?.wireCode
        val message = exception.message ?: "could not launch the app"
        return DaemonResponse.Error(
            DaemonErrorCode.OperationFailed,
            listOfNotNull(category, message).joinToString(": ") + logs,
            category = category,
        )
    }

    private inner class Launch(
        private val request: DaemonRequest.LaunchApp,
        directory: Path,
    ) {
        private val stdout = directory.resolve("stdout.log")
        private val stderr = directory.resolve("stderr.log")
        private val readyDirectory = directory.resolve("ready").takeIf { request.runeReady }
        private val deadline = deadlineAfterMillis(request.timeoutMs)
        private var app: LaunchedApp? = null
        val logs = " (stdout=$stdout stderr=$stderr)"

        fun run(openSession: (PinnedProcess, AutoCloseable) -> DaemonResponse): DaemonResponse {
            readyDirectory?.let(Files::createDirectory)
            val ready = readyDirectory?.let { mapOf(RUNE_READY_DIR to it.toString()) }.orEmpty()
            val app =
                try {
                    startApp(
                        AppLaunchSpec(
                            request.command,
                            request.directory,
                            request.environment + ready,
                            stdout,
                            stderr,
                        )
                    )
                } catch (exception: IOException) {
                    throw AppSessionBackendException(
                        "launch-failed",
                        exception.message ?: "could not start the app",
                        exception,
                    )
                }
            this.app = app
            val owner = awaitWindow(app)
            val source = awaitRuneReady(app)
            val (pinned, provider) = awaitProvider(app, owner)
            if (request.requireTree && provider.state != AppProviderState.Settled) {
                throw AppSessionBackendException(
                    "tree-not-settled",
                    "the accessibility tree is ${provider.state.name.lowercase()}" +
                        provider.detail?.let { ": $it" }.orEmpty(),
                )
            }
            val opened = openSession(pinned, app)
            if (opened !is DaemonResponse.Opened) {
                app.close()
                return opened
            }
            return DaemonResponse.AppLaunched(
                sessionId = opened.sessionId,
                launchedPid = app.pid,
                targetPid = pinned.pid,
                provider = provider.state,
                providerDetail = provider.detail,
                runeReady = source,
                stdoutPath = stdout.toString(),
                stderrPath = stderr.toString(),
            )
        }

        fun stopAfter(cause: Exception): Exception =
            try {
                app?.close()
                cause
            } catch (exception: IOException) {
                AppSessionBackendException(
                    "stop-failed",
                    "${cause.message}; then ${exception.message}",
                    cause,
                )
            }

        fun removeReadyDirectory() {
            val directory = readyDirectory?.takeIf(Files::isDirectory) ?: return
            runCatching {
                directory.listDirectoryEntries().forEach { it.deleteIfExists() }
                directory.deleteIfExists()
            }
        }

        private fun awaitWindow(app: LaunchedApp): Long =
            backendFactory().use { probe ->
                poll(app, "no visible window appeared") {
                    val owners = probe.apps().apps.map { it.pid }.toSet()
                    (listOf(app.pid) + descendants(app.pid)).firstOrNull(owners::contains)
                }
            }

        /** Rune writes `<bundle id>.<pid>` into the directory after its first window is ready. */
        private fun awaitRuneReady(app: LaunchedApp): String? {
            val directory = readyDirectory ?: return null
            return poll(app, "Rune did not report readiness") {
                val pids = descendants(app.pid) + app.pid
                directory
                    .listDirectoryEntries()
                    .filter {
                        it.fileName.toString().substringAfterLast('.').toLongOrNull() in pids
                    }
                    .firstNotNullOfOrNull(::readySource)
            }
        }

        private fun readySource(receipt: Path): String? = runCatching {
            Json.parseToJsonElement(receipt.readText()) as? JsonObject
        }
            .getOrNull()
            ?.let { (it["source"] as? JsonPrimitive)?.contentOrNull ?: "unspecified" }

        private fun <T : Any> poll(app: LaunchedApp, missing: String, read: () -> T?): T {
            while (true) {
                requireRunning(app)
                read()?.let {
                    return it
                }
                if (!hasTimeRemaining(deadline)) {
                    throw AppSessionBackendException(
                        "readiness-timeout",
                        "$missing within ${request.timeoutMs} ms, so the app was stopped",
                    )
                }
                Thread.sleep(POLL_MS)
            }
        }

        private fun requireRunning(app: LaunchedApp) {
            if (isShutdown()) throw IOException("the daemon is shutting down")
            app.exit?.let {
                val how = it.code?.let { code -> "with code $code" } ?: "without an exit code"
                throw AppSessionBackendException(
                    "app-exited",
                    "the app exited $how before it was ready",
                )
            }
        }

        /** `settled` is a heuristic: two equal node counts at least [SETTLE_MS] apart. */
        private fun awaitProvider(app: LaunchedApp, owner: Long): Pair<PinnedProcess, Provider> {
            val limit =
                if (request.requireTree) deadline
                else minOf(deadline, deadlineAfterMillis(PROVIDER_BUDGET_MS))
            var probe = backendFactory()
            try {
                val pinned = probe.pin(owner)
                // The first read makes some apps start building their tree, so it never counts.
                var reading = read(probe, pinned)
                var warmedUp = false
                while (reading.provider.state != AppProviderState.Denied) {
                    requireRunning(app)
                    if (!hasTimeRemaining(limit)) break
                    if (reading.provider.state == AppProviderState.Timeout) {
                        // A timed-out read can leave the helper closed.
                        probe.close()
                        probe = backendFactory()
                        if (probe.pin(owner) != pinned) throw IOException("process $owner changed")
                    }
                    Thread.sleep(SETTLE_MS)
                    val next = read(probe, pinned)
                    if (warmedUp && next.nodes > 0 && next.nodes == reading.nodes) {
                        return pinned to Provider(AppProviderState.Settled, null)
                    }
                    warmedUp = true
                    reading = next
                }
                return pinned to reading.provider
            } finally {
                probe.close()
            }
        }

        private fun read(probe: AppSessionBackend, pinned: PinnedProcess): Reading =
            when (
                val response =
                    probe.snapshot(
                        pinned,
                        maximumDepth = MAXIMUM_DEPTH,
                        maximumNodeCount = MAXIMUM_NODES,
                        timeoutMs = SNAPSHOT_TIMEOUT_MS,
                        allowAccessibilityEnable = false,
                    )
            ) {
                is AccessibilitySnapshotResponse.Success ->
                    response.snapshot.nodes.size.let { nodes ->
                        if (nodes == 0) Reading(0, Provider(AppProviderState.Absent, null))
                        else Reading(nodes, Provider(AppProviderState.Pending, "still changing"))
                    }
                is AccessibilitySnapshotResponse.Failure -> failedReading(response.error)
            }

        private fun failedReading(error: AccessibilityError): Reading {
            val state =
                when (error.code) {
                    AccessibilityErrorCode.PermissionMissing,
                    AccessibilityErrorCode.AccessibilityDisabled -> AppProviderState.Denied
                    AccessibilityErrorCode.NoAccessibilityTree,
                    AccessibilityErrorCode.UnsupportedTarget -> AppProviderState.Absent
                    AccessibilityErrorCode.Timeout -> AppProviderState.Timeout
                    AccessibilityErrorCode.LimitReached -> AppProviderState.Pending
                    AccessibilityErrorCode.TargetNotFound,
                    AccessibilityErrorCode.TargetExited,
                    AccessibilityErrorCode.RestoreFailed,
                    AccessibilityErrorCode.Unknown -> throw IOException(error.message)
                }
            return Reading(0, Provider(state, error.message))
        }
    }

    private data class Provider(val state: AppProviderState, val detail: String?)

    private data class Reading(val nodes: Int, val provider: Provider)

    private companion object {
        const val RUNE_READY_DIR: String = "RUNE_READY_DIR"
        const val POLL_MS: Long = 200
        const val SETTLE_MS: Long = 250
        const val SNAPSHOT_TIMEOUT_MS: Long = 2_000
        /** Without `--require-tree` the window is what counts, so a slow tree is only reported. */
        const val PROVIDER_BUDGET_MS: Long = 5_000
        const val MAXIMUM_DEPTH: Int = 64
        const val MAXIMUM_NODES: Int = 10_000
    }
}

private fun descendantPids(pid: Long): Set<Long> =
    ProcessHandle.of(pid)
        .map { handle -> handle.descendants().use { all -> all.map { it.pid() }.toList().toSet() } }
        .orElse(emptySet())
