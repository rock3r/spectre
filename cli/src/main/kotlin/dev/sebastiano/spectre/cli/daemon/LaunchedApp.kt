package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.recording.locateAccessibilityHelper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** What the native launcher needs to start one app. */
internal data class AppLaunchSpec(
    val command: List<String>,
    val directory: String?,
    val environment: Map<String, String>,
    val stdout: Path,
    val stderr: Path,
)

/** An app Spectre started. [close] stops it, with every process in its group or Job. */
internal interface LaunchedApp : AutoCloseable {
    val pid: Long

    /** Null while the app runs. */
    val exit: AppExit?

    override fun close()
}

/** [code] is null when a signal ended the app. */
internal data class AppExit(val code: Int?)

/**
 * The native `app-launcher` helper, which owns the app's process group (Unix) or Job (Windows). It
 * stops the app when its stdin closes or when this daemon dies.
 */
internal class NativeLaunchedApp
private constructor(
    private val launcher: Process,
    override val pid: Long,
    reader: LauncherReplies,
) : LaunchedApp {
    private val ended = reader.ended

    override val exit: AppExit?
        get() = ended.getNow(null)

    override fun close() {
        runCatching { launcher.outputStream.close() }
        if (!launcher.waitFor(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            launcher.destroyForcibly()
            throw IOException("the app launcher did not stop process $pid in time")
        }
    }

    /** Reads `{"ok":…}` and then `{"exited":…}` from the launcher. */
    private class LauncherReplies(launcher: Process) {
        val started = CompletableFuture<JsonObject>()
        val ended = CompletableFuture<AppExit>()

        init {
            Thread(
                    {
                        runCatching {
                            launcher.inputStream.bufferedReader().useLines { lines ->
                                lines.forEach { accept(Json.parseToJsonElement(it).jsonObject) }
                            }
                        }
                        // A launcher that is gone can no longer own the app.
                        started.completeExceptionally(IOException("the app launcher exited"))
                        ended.complete(AppExit(null))
                    },
                    "spectre-app-launcher-reader",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        }

        private fun accept(reply: JsonObject) {
            if (!started.complete(reply)) {
                ended.complete(AppExit((reply["exited"] as? JsonPrimitive)?.intOrNull))
            }
        }
    }

    companion object {
        private const val START_TIMEOUT_MS: Long = 15_000
        /** The launcher itself allows the app two seconds before it kills the group. */
        private const val STOP_TIMEOUT_MS: Long = 10_000

        fun start(spec: AppLaunchSpec): LaunchedApp =
            start(spec, listOf(locateAccessibilityHelper().toString(), "app-launcher"))

        internal fun start(
            spec: AppLaunchSpec,
            launcherCommand: List<String>,
            startTimeoutMs: Long = START_TIMEOUT_MS,
        ): LaunchedApp {
            val launcher =
                ProcessBuilder(launcherCommand)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start()
            val replies = LauncherReplies(launcher)
            try {
                launcher.outputStream.write((requestLine(spec) + "\n").toByteArray())
                launcher.outputStream.flush()
                val reply = replies.started.get(startTimeoutMs, TimeUnit.MILLISECONDS)
                val pid = (reply["pid"] as? JsonPrimitive)?.longOrNull
                if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull != true || pid == null) {
                    val reason = (reply["error"] as? JsonPrimitive)?.contentOrNull
                    throw IOException(reason ?: "the app launcher gave no reason")
                }
                return NativeLaunchedApp(launcher, pid, replies)
            } catch (exception: ExecutionException) {
                abandon(launcher)
                throw IOException(exception.cause?.message, exception)
            } catch (exception: TimeoutException) {
                abandon(launcher)
                throw IOException("the app launcher did not answer in time", exception)
            } catch (exception: IOException) {
                abandon(launcher)
                throw exception
            }
        }

        /** Closing stdin first lets the launcher stop an app whose start we did not hear about. */
        private fun abandon(launcher: Process) {
            runCatching { launcher.outputStream.close() }
            if (!launcher.waitFor(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                launcher.destroyForcibly()
            }
        }

        private fun requestLine(spec: AppLaunchSpec): String = buildJsonObject {
            putJsonArray("command") {
                val program = resolveProgram(spec)
                (listOf(program) + spec.command.drop(1)).forEach { add(JsonPrimitive(it)) }
            }
            put("directory", spec.directory)
            putJsonObject("environment") { spec.environment.forEach { put(it.key, it.value) } }
            put("stdout", spec.stdout.toString())
            put("stderr", spec.stderr.toString())
            put("daemonPid", ProcessHandle.current().pid())
        }
            .toString()

        /**
         * Finds a bare program name on the caller's PATH. The launcher runs with the daemon's PATH,
         * which can differ. An unresolved name is passed on, so the OS reports the error.
         */
        internal fun resolveProgram(spec: AppLaunchSpec): String {
            val program = spec.command.first()
            val base = Path.of(spec.directory.orEmpty())
            if ('/' in program || '\\' in program) {
                return base.resolve(program).normalize().toString()
            }
            val path = spec.environment.entries.firstOrNull { it.key.equals("PATH", true) }?.value
            val names = if (isWindows()) listOf("$program.exe", program) else listOf(program)
            return path
                .orEmpty()
                .split(java.io.File.pathSeparatorChar)
                // On Unix an empty entry means the current directory.
                .filter { it.isNotBlank() || !isWindows() }
                .flatMap { entry ->
                    names.map { name -> runCatching { base.resolve(entry).resolve(name) } }
                }
                .mapNotNull { it.getOrNull() }
                .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
                ?.normalize()
                ?.toString() ?: program
        }

        private fun isWindows(): Boolean =
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    }
}
