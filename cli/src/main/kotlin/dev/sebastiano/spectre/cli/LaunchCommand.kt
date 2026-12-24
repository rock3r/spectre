package dev.sebastiano.spectre.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.launch.LaunchAndAttach
import dev.sebastiano.spectre.agent.launch.LaunchException
import dev.sebastiano.spectre.agent.launch.LaunchSpec
import dev.sebastiano.spectre.agent.launch.LaunchedSession
import dev.sebastiano.spectre.cli.daemon.AppProviderState
import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import dev.sebastiano.spectre.cli.daemon.EmbeddedAgentRuntime
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable

/**
 * Launch a command, wait through staged readiness, attach Spectre, print a summary, then tear down
 * when the command exits this process (or when `--once` finishes the first window check).
 *
 * Prefer prod-like launches. Gradle `run` / `hotRun` are supported but warn loudly.
 *
 * Examples:
 * ```
 * spectre launch -- java -jar app/build/libs/app.jar
 * spectre launch -C /path/to/repo -- ./gradlew :app:run
 * spectre launch --once -- java -cp fixture.jar FixtureMain
 * ```
 */
@OptIn(ExperimentalSpectreAgentApi::class)
internal class LaunchCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
    private val errorOutput: Appendable,
) : CliktCommand(name = "launch") {
    private val workingDirectory: Path? by
        option("-C", "--directory", help = "Working directory for the launched process")
            .path(mustExist = true, canBeFile = false, canBeDir = true)
    private val nameFilter: String? by
        option(
            "--app-name",
            help =
                "Substring of the app JVM display name for Gradle-ish launches " +
                    "(recommended when using ./gradlew)",
        )
    private val once: Boolean by
        option(
                "--once",
                help =
                    "Exit after staged readiness succeeds (print windows count) instead of holding " +
                        "the session open until stdin EOF / interrupt",
            )
            .flag(default = false)
    private val app: Boolean by
        option(
                "--app",
                help =
                    "Launch any app, not only a JVM, and open an app session on it. The command " +
                        "returns once a window is visible; `spectre detach` stops the app",
            )
            .flag(default = false)
    private val requireTree: Boolean by
        option(
                "--require-tree",
                help = "With --app: fail unless the accessibility tree settles (needed on Wayland)",
            )
            .flag(default = false)
    private val runeReady: Boolean by
        option("--rune-ready", help = "With --app: also wait until a Rune app reports readiness")
            .flag(default = false)
    private val timeoutMs: Long? by
        option("--timeout-ms", help = "With --app: time allowed until ready (default 30000)").long()
    private val json: Boolean by
        option("--json", help = "With --app: print JSON").flag(default = false)
    private val command: List<String> by
        argument(help = "Command to launch; place after -- so flags are not consumed by spectre")
            .multiple(required = true)

    override fun run() {
        if (command.isEmpty()) {
            throw CliktError("launch requires a command after --")
        }
        if (app) return launchApp()
        if (requireTree || runeReady || timeoutMs != null || json) {
            throw CliktError("--require-tree, --rune-ready, --timeout-ms and --json need --app")
        }
        launchJvm()
    }

    private fun launchApp() {
        if (once || nameFilter != null) {
            throw CliktError("--once and --app-name are for JVM launches, not --app")
        }
        val timeout = timeoutMs ?: DEFAULT_APP_TIMEOUT_MS
        if (timeout <= 0) throw CliktError("--timeout-ms must be positive")
        val directory = (workingDirectory ?: Path.of("")).toAbsolutePath().normalize()
        val launched =
            when (
                val response =
                    request(
                        DaemonRequest.LaunchApp(
                            command = command,
                            directory = directory.toString(),
                            // Windows keeps per-drive directories in names that start with "=".
                            environment = System.getenv().filterKeys { !it.startsWith("=") },
                            timeoutMs = timeout,
                            requireTree = requireTree,
                            runeReady = runeReady,
                        )
                    )
            ) {
                is DaemonResponse.AppLaunched -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to launch")
            }
        output.append(if (json) launched.toJson() else launched.describe())
        output.appendLine()
    }

    private fun DaemonResponse.AppLaunched.toJson(): String =
        CLI_JSON.encodeToString(
            LaunchAppJson(
                id = sessionId,
                pid = targetPid,
                launchedPid = launchedPid,
                provider = provider,
                providerDetail = providerDetail,
                runeReady = runeReady,
                stdout = stdoutPath,
                stderr = stderrPath,
            )
        )

    private fun DaemonResponse.AppLaunched.describe(): String =
        listOfNotNull(
                "$sessionId pid=$targetPid launchedPid=$launchedPid",
                "tree=${provider.name.lowercase()}" + providerDetail?.let { " ($it)" }.orEmpty(),
                runeReady?.let { "rune=$it" },
                "stdout=$stdoutPath",
                "stderr=$stderrPath",
            )
            .joinToString("\n")

    private fun launchJvm() {
        val spec =
            LaunchSpec(
                command = command,
                workingDirectory = workingDirectory,
                appJvmNameFilter = nameFilter,
            )
        val sessionRef = AtomicReference<LaunchedSession?>(null)
        val shutdownHook =
            Thread(
                {
                    // Ctrl-C / JVM exit: do not rely on finally{} unwinding during halt.
                    sessionRef.getAndSet(null)?.close()
                },
                "spectre-launch-teardown",
            )
        try {
            // Register the hook before launch so a Ctrl-C during launch still reaps if a session
            // is published. IllegalStateException means the JVM is already shutting down.
            try {
                Runtime.getRuntime().addShutdownHook(shutdownHook)
            } catch (ex: IllegalStateException) {
                throw IOException("Cannot register launch teardown hook (JVM shutting down)", ex)
            }
            // Released CLI packages embed agent-runtime; ensure AttachOptions can resolve it.
            // Kept inside try so install I/O failures report as launch I/O, not daemon errors.
            installEmbeddedAgentRuntimeForLaunch()
            // Publish into sessionRef in the same expression as launch returns so a Ctrl-C
            // between "launch completed" and "ref assigned" cannot skip hook teardown.
            val session =
                LaunchAndAttach.launch(spec) { warning ->
                        errorOutput.append(warning)
                        errorOutput.appendLine()
                    }
                    .also { sessionRef.set(it) }
            try {
                output.append("launchedPid=${session.launchedPid}")
                output.append(" attachedPid=${session.attachedPid}")
                output.append(" gradleish=${session.gradleish}")
                output.appendLine()
                output.append("stdout=${session.stdoutPath}")
                output.appendLine()
                output.append("stderr=${session.stderrPath}")
                output.appendLine()
                val windows = session.automator.windows()
                output.append("windows=${windows.size}")
                output.appendLine()
                if (!once) {
                    output.append("Session open — press Enter or send EOF to detach and tear down.")
                    output.appendLine()
                    // Hold the session for interactive use; teardown on close or Ctrl-C.
                    try {
                        System.`in`.read()
                    } catch (_: IOException) {
                        // stdin closed
                    }
                }
            } finally {
                sessionRef.getAndSet(null)?.close()
            }
        } catch (ex: LaunchException) {
            errorOutput.append("Spectre launch error [${ex.stage}]: ${ex.message}")
            errorOutput.appendLine()
            throw ProgramResult(EXIT_ATTACH_FAILURE)
        } catch (ex: IOException) {
            errorOutput.append("Spectre launch I/O error: ${ex.message}")
            errorOutput.appendLine()
            throw ProgramResult(EXIT_ATTACH_FAILURE)
        } finally {
            // Drop the hook whether launch succeeded (normal teardown) or failed early.
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            // If we aborted mid-flight without the inner finally, still close any published
            // session.
            sessionRef.getAndSet(null)?.close()
        }
    }

    private companion object {
        const val EXIT_ATTACH_FAILURE: Int = 3
        const val DEFAULT_APP_TIMEOUT_MS: Long = 30_000
    }
}

@Serializable
private data class LaunchAppJson(
    val version: Int = JSON_VERSION,
    val id: String,
    val sessionId: String = id,
    val pid: Long,
    val launchedPid: Long,
    val provider: AppProviderState,
    val providerDetail: String? = null,
    val runeReady: String? = null,
    val stdout: String,
    val stderr: String,
)

private fun installEmbeddedAgentRuntimeForLaunch() {
    val prop = "dev.sebastiano.spectre.agent.runtimeJar"
    if (System.getProperty(prop) != null) return
    EmbeddedAgentRuntime.install()?.let { runtime -> System.setProperty(prop, runtime.toString()) }
}
