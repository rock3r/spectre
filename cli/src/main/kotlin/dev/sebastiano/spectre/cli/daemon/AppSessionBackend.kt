package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.ActionEffect
import dev.sebastiano.spectre.core.app.ActionOutcome
import dev.sebastiano.spectre.core.app.ActionSideEffect
import dev.sebastiano.spectre.core.app.ActionSubmission
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.core.app.PinnedProcess
import dev.sebastiano.spectre.recording.locateAccessibilityHelper
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Structured open failure that keeps the helper's wire code for the daemon response. */
internal class AppSessionBackendException(
    val wireCode: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Helper session request exceeded its deadline. */
internal class HelperSessionTimeoutException(message: String) : IOException(message)

/** Backend that pins a process and reads its accessibility tree for one app session. */
internal interface AppSessionBackend : AutoCloseable {
    @Throws(IOException::class) fun pin(pid: Long): PinnedProcess

    @Throws(IOException::class)
    fun snapshot(
        pinned: PinnedProcess,
        maximumDepth: Int,
        maximumNodeCount: Int,
        timeoutMs: Long,
        allowAccessibilityEnable: Boolean,
    ): AccessibilitySnapshotResponse

    @Throws(IOException::class)
    fun windows(
        pinned: PinnedProcess,
        allowAccessibilityEnable: Boolean = false,
    ): AppSessionWindowList

    /** Lists processes that own visible windows. Needs no pinned process. */
    @Throws(IOException::class)
    fun apps(): AppWindowOwnerList = throw IOException("this backend cannot list apps")

    @Throws(IOException::class)
    fun act(
        snapshotId: Long,
        nodeKey: String,
        action: String,
        value: String?,
        timeoutMs: Long,
    ): ActionOutcome

    override fun close()
}

internal data class AppWindowOwnerList(
    val discovery: AppWindowDiscovery,
    val apps: List<DaemonAppSummary>,
    val notes: List<String>,
)

internal data class AppSessionWindowList(
    val discovery: AppWindowDiscovery,
    val windows: List<AppWindowSummary>,
    val notes: List<String>,
)

private const val START_TIMEOUT_MS: Long = 5_000L
private const val WINDOWS_TIMEOUT_MS: Long = 5_000L
private const val RESPONSE_GRACE_MS: Long = 250L
private const val CLOSE_WAIT_MS: Long = 250L
private const val HELPER_EOF: String = "\u0000spectre-helper-eof"

/**
 * Long-lived `accessibility-session` helper process: pins a process once, then serves snapshots
 * over newline-delimited JSON. The helper's own native calls keep their deadline; this client also
 * bounds the wait so a stuck helper is killed and fails closed.
 */
@Suppress("TooManyFunctions")
internal class HelperSessionAppSessionBackend(
    private val helperExecutable: () -> Path = ::locateAccessibilityHelper,
    private val command: (Path) -> List<String> = {
        listOf(it.toString(), "accessibility-session")
    },
    /** For `pin` and `apps`, which can be the first call and then also start the helper. */
    private val startTimeoutMs: Long = START_TIMEOUT_MS,
    private val windows: Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
) : AppSessionBackend {
    private val json = Json { ignoreUnknownKeys = true }
    private val responses = LinkedBlockingQueue<String>()
    private val nextRequestId = AtomicLong()
    private val ioLock = Any()

    @Volatile private var process: Process? = null
    @Volatile private var readerThread: Thread? = null
    @Volatile private var closed: Boolean = false
    @Volatile private var answered: Boolean = false

    override fun pin(pid: Long): PinnedProcess {
        val id = nextRequestId.incrementAndGet()
        val envelope =
            exchange(
                buildJsonObject {
                    put("id", id)
                    put("op", "pin")
                    put("pid", pid)
                },
                startTimeoutMs,
            )
        return when {
            isSuccess(envelope) -> {
                val pin =
                    envelope["pin"] as? JsonObject
                        ?: throw IllegalArgumentException("helper pin response is missing pin")
                val pinnedPid =
                    (pin["pid"] as? JsonPrimitive)?.longOrNull
                        ?: throw IllegalArgumentException("helper pin response is missing pid")
                val startIdentity =
                    (pin["startIdentity"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw IllegalArgumentException(
                            "helper pin response is missing startIdentity"
                        )
                PinnedProcess(pinnedPid, startIdentity)
            }
            else -> throw errorFrom(envelope)
        }
    }

    override fun snapshot(
        pinned: PinnedProcess,
        maximumDepth: Int,
        maximumNodeCount: Int,
        timeoutMs: Long,
        allowAccessibilityEnable: Boolean,
    ): AccessibilitySnapshotResponse {
        val id = nextRequestId.incrementAndGet()
        return try {
            val envelope =
                exchange(
                    buildJsonObject {
                        put("id", id)
                        put("op", "snapshot")
                        put("pid", pinned.pid)
                        put("maximumDepth", maximumDepth)
                        put("maximumNodeCount", maximumNodeCount)
                        put("timeoutMs", timeoutMs)
                        put("allowAccessibilityEnable", allowAccessibilityEnable)
                    },
                    timeoutMs,
                )
            decodeAccessibilityHelperResponse(envelope)
        } catch (timeout: HelperSessionTimeoutException) {
            close()
            AccessibilitySnapshotResponse.Failure(
                AccessibilityError(
                    AccessibilityErrorCode.Timeout,
                    timeout.message ?: "app session helper timed out",
                )
            )
        }
    }

    override fun windows(
        pinned: PinnedProcess,
        allowAccessibilityEnable: Boolean,
    ): AppSessionWindowList {
        val id = nextRequestId.incrementAndGet()
        return try {
            val envelope =
                exchange(
                    buildJsonObject {
                        put("id", id)
                        put("op", "windows")
                        put("pid", pinned.pid)
                        put("allowAccessibilityEnable", allowAccessibilityEnable)
                    },
                    WINDOWS_TIMEOUT_MS,
                )
            if (!isSuccess(envelope)) throw errorFrom(envelope)
            parseWindowList(envelope)
        } catch (timeout: HelperSessionTimeoutException) {
            close()
            throw AppSessionBackendException(
                "timeout",
                timeout.message ?: "app session window discovery timed out",
                timeout,
            )
        }
    }

    override fun apps(): AppWindowOwnerList {
        val envelope =
            exchange(
                buildJsonObject {
                    put("id", nextRequestId.incrementAndGet())
                    put("op", "apps")
                },
                startTimeoutMs,
            )
        if (!isSuccess(envelope)) throw errorFrom(envelope)
        val apps =
            envelope["apps"] as? JsonArray
                ?: throw IllegalArgumentException("helper apps response is missing apps")
        return AppWindowOwnerList(
            parseDiscovery(envelope),
            apps.map { element ->
                val app = element as? JsonObject
                val pid = (app?.get("pid") as? JsonPrimitive)?.longOrNull
                DaemonAppSummary(
                    pid ?: throw IllegalArgumentException("helper app entry is missing pid"),
                    windowTitles = strings(app["titles"]),
                )
            },
            strings(envelope["notes"]),
        )
    }

    private fun strings(element: Any?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
        }

    private fun parseDiscovery(envelope: JsonObject): AppWindowDiscovery =
        when (val raw = stringField(envelope, "discovery")) {
            "complete" -> AppWindowDiscovery.Complete
            "partial" -> AppWindowDiscovery.Partial
            else -> throw IllegalArgumentException("unknown window discovery '$raw'")
        }

    private fun parseWindowList(envelope: JsonObject): AppSessionWindowList {
        val discovery = parseDiscovery(envelope)
        val windowsJson =
            envelope["windows"] as? JsonArray
                ?: throw IllegalArgumentException("helper windows response is missing windows")
        val windows = windowsJson.mapIndexed { position, element ->
            val window =
                element as? JsonObject
                    ?: throw IllegalArgumentException("window $position is not an object")
            AppWindowSummary(
                index = intField(window, "index") ?: position,
                providerKey = stringField(window, "providerKey"),
                nativeId = stringField(window, "nativeId"),
                title = stringField(window, "title"),
                outerFrame = rectField(window, "outerFrame"),
                contentFrame = rectField(window, "contentFrame"),
                scale =
                    (window["scale"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull,
                display = stringField(window, "display"),
                boundsSpace = stringField(window, "boundsSpace"),
                providerState = stringField(window, "providerState"),
                bindings =
                    (window["bindings"] as? JsonArray).orEmpty().mapNotNull {
                        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    },
            )
        }
        val notes =
            (envelope["notes"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
            }
        return AppSessionWindowList(discovery, windows, notes)
    }

    private fun stringField(obj: JsonObject, name: String): String? =
        (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun intField(obj: JsonObject, name: String): Int? =
        (obj[name] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

    private fun rectField(obj: JsonObject, name: String): AccessibilityRect? {
        val rect = obj[name] as? JsonObject ?: return null
        return AccessibilityRect(
            x = intField(rect, "x") ?: return null,
            y = intField(rect, "y") ?: return null,
            width = intField(rect, "width") ?: return null,
            height = intField(rect, "height") ?: return null,
        )
    }

    @Suppress("SwallowedException")
    override fun act(
        snapshotId: Long,
        nodeKey: String,
        action: String,
        value: String?,
        timeoutMs: Long,
    ): ActionOutcome {
        val id = nextRequestId.incrementAndGet()
        val envelope =
            try {
                exchange(
                    buildJsonObject {
                        put("id", id)
                        put("op", "act")
                        put("snapshotId", snapshotId)
                        put("nodeKey", nodeKey)
                        put("action", action)
                        put("value", value)
                        put("timeoutMs", timeoutMs)
                    },
                    timeoutMs,
                )
            } catch (timeout: HelperSessionTimeoutException) {
                close()
                return ActionOutcome(ActionSubmission.Unknown, ActionEffect.NotChecked)
            } catch (exception: AppSessionBackendException) {
                throw exception
            } catch (exception: IOException) {
                close()
                return ActionOutcome(ActionSubmission.Unknown, ActionEffect.NotChecked)
            }
        if (!isSuccess(envelope)) {
            val error = errorFrom(envelope)
            val mapped =
                when (error.wireCode) {
                    "stale-ref" -> AppSessionErrorCode.StaleRef
                    "stale-node" -> AppSessionErrorCode.StaleNode
                    "target-exited" -> AppSessionErrorCode.TargetExited
                    "unsupported-for-binding" -> AppSessionErrorCode.UnsupportedForBinding
                    else -> null
                }
            if (mapped != null) {
                throw AppSessionException(mapped, error.message ?: mapped.wireName)
            }
            val message = error.message.orEmpty()
            // The macOS helper words its unknown-op error differently from Linux and Windows.
            if (
                message.contains("unknown accessibility session op 'act'") ||
                    message.contains("unknown op act")
            ) {
                throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForSession,
                    "app-session accessibility actions are not implemented by this platform's " +
                        "helper yet",
                )
            }
            throw error
        }
        return parseActionOutcome(envelope)
    }

    private fun parseActionOutcome(envelope: JsonObject): ActionOutcome {
        val outcome =
            envelope["outcome"] as? JsonObject
                ?: throw IllegalArgumentException("helper act response is missing outcome")
        return ActionOutcome(
            parseActionSubmission(stringField(outcome, "submission")),
            parseActionEffect(stringField(outcome, "effect")),
            parseActionSideEffects(outcome),
        )
    }

    private fun parseActionSubmission(raw: String?): ActionSubmission =
        when (raw) {
            "none" -> ActionSubmission.None
            "complete" -> ActionSubmission.Complete
            "partial" -> ActionSubmission.Partial
            "unknown" -> ActionSubmission.Unknown
            else -> throw IllegalArgumentException("unknown action submission '$raw'")
        }

    private fun parseActionEffect(raw: String?): ActionEffect =
        when (raw) {
            "observed" -> ActionEffect.Observed
            "not-observed" -> ActionEffect.NotObserved
            "not-checked" -> ActionEffect.NotChecked
            else -> throw IllegalArgumentException("unknown action effect '$raw'")
        }

    private fun parseActionSideEffects(outcome: JsonObject): List<ActionSideEffect> =
        (outcome["sideEffects"] as? JsonArray).orEmpty().map { element ->
            val obj =
                element as? JsonObject
                    ?: throw IllegalArgumentException("side effect is not an object")
            when (val kind = stringField(obj, "kind")) {
                "activation" -> ActionSideEffect.Activation
                "focus-change" -> ActionSideEffect.FocusChange
                "cleanup-failed" ->
                    ActionSideEffect.CleanupFailed(stringField(obj, "detail") ?: "cleanup failed")
                else -> throw IllegalArgumentException("unknown side effect '$kind'")
            }
        }

    override fun close() {
        if (closed) return
        closed = true
        val active = process
        process = null
        if (active != null) {
            runCatching {
                active.descendants().use { descendants ->
                    descendants.forEach { it.destroyForcibly() }
                }
            }
            active.destroyForcibly()
            runCatching { active.waitFor(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) }
            runCatching { active.inputStream.close() }
            runCatching { active.outputStream.close() }
            runCatching { active.errorStream?.close() }
        }
        readerThread?.interrupt()
        responses.offer(HELPER_EOF)
    }

    private fun exchange(request: JsonObject, timeoutMs: Long): JsonObject =
        synchronized(ioLock) {
            if (closed) throw IOException("app session helper is closed")
            val active = ensureStarted()
            val requestId = (request["id"] as? JsonPrimitive)?.longOrNull ?: 0L
            try {
                val writer = active.outputStream.bufferedWriter()
                writer.write(json.encodeToString(JsonObject.serializer(), request))
                writer.newLine()
                writer.flush()
            } catch (exception: IOException) {
                close()
                throw IOException("app session helper is not running", exception)
            }
            val deadlineNanos =
                System.nanoTime() +
                    (timeoutMs.coerceIn(0, Long.MAX_VALUE / 1_000_000) + RESPONSE_GRACE_MS) *
                        1_000_000L
            while (true) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) {
                    close()
                    throw HelperSessionTimeoutException(timeoutMessage(timeoutMs))
                }
                val remainingMs = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
                val line =
                    responses.poll(remainingMs, TimeUnit.MILLISECONDS)
                        ?: if (closed) throw IOException("app session helper is closed")
                        else {
                            close()
                            throw HelperSessionTimeoutException(timeoutMessage(timeoutMs))
                        }
                if (line == HELPER_EOF) {
                    throw IOException("app session helper closed its output")
                }
                val envelope = json.parseToJsonElement(line).jsonObject
                val responseId = (envelope["id"] as? JsonPrimitive)?.longOrNull
                answered = true
                if (responseId == requestId) return@synchronized envelope
                requireNotNull(responseId) { "helper session response is missing id" }
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }

    /**
     * Without its runtime, the Windows helper does not exit: Windows shows a dialog and waits, so
     * the missing answer is the only sign of it.
     */
    private fun timeoutMessage(timeoutMs: Long): String =
        when {
            answered -> "app session helper exceeded its ${timeoutMs}ms deadline"
            windows ->
                "app session helper did not answer its first request within ${timeoutMs}ms. It " +
                    "needs .NET 8 Desktop Runtime and Windows App Runtime 1.8; check that both " +
                    "are installed"
            else -> "app session helper did not answer its first request within ${timeoutMs}ms"
        }

    private fun ensureStarted(): Process {
        process?.let {
            if (it.isAlive) return it
            throw IOException("app session helper exited")
        }
        val started =
            ProcessBuilder(command(helperExecutable()))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        process = started
        val reader =
            Thread(
                    {
                        try {
                            started.inputStream.bufferedReader().useLines { lines ->
                                for (line in lines) {
                                    responses.offer(line)
                                }
                            }
                        } catch (_: IOException) {
                            // Closed by close() or helper exit; EOF sentinel unblocks waiters.
                        } finally {
                            responses.offer(HELPER_EOF)
                        }
                    },
                    "spectre-app-session-helper-reader",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        readerThread = reader
        return started
    }

    private fun isSuccess(envelope: JsonObject): Boolean =
        (envelope["ok"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull ==
            true

    private fun errorFrom(envelope: JsonObject): AppSessionBackendException {
        val error = envelope["error"] as? JsonObject
        val code =
            (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "unknown"
        val message =
            (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: "app session helper failed"
        return AppSessionBackendException(code, message)
    }
}
