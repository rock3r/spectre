package dev.sebastiano.spectre.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.convert
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.eagerOption
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.FrameLimits
import dev.sebastiano.spectre.agent.transport.NodeSnapshotDto
import dev.sebastiano.spectre.agent.transport.WindowSummaryDto
import dev.sebastiano.spectre.cli.daemon.AccessibilitySnapshot
import dev.sebastiano.spectre.cli.daemon.AppWindowDiscovery
import dev.sebastiano.spectre.cli.daemon.CaptureSessionReport
import dev.sebastiano.spectre.cli.daemon.DaemonAppSummary
import dev.sebastiano.spectre.cli.daemon.DaemonCaptureSource
import dev.sebastiano.spectre.cli.daemon.DaemonClient
import dev.sebastiano.spectre.cli.daemon.DaemonEndpoint
import dev.sebastiano.spectre.cli.daemon.DaemonErrorCode
import dev.sebastiano.spectre.cli.daemon.DaemonJvmProcessSummary
import dev.sebastiano.spectre.cli.daemon.DaemonProcessLauncher
import dev.sebastiano.spectre.cli.daemon.DaemonProtocol
import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import dev.sebastiano.spectre.cli.daemon.DaemonSessionSummary
import dev.sebastiano.spectre.cli.guide.GUIDE_HELP_FOOTER
import dev.sebastiano.spectre.cli.guide.GUIDE_USAGE_HINT
import dev.sebastiano.spectre.cli.guide.GuideCommand
import dev.sebastiano.spectre.cli.guide.guideHint
import dev.sebastiano.spectre.cli.guide.guideTopicFor
import dev.sebastiano.spectre.cli.mcp.SpectreMcpServer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Protocol-only command-line facade over the local Spectre daemon. */
public class SpectreCli(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val shutdownRequest: () -> DaemonResponse = { request(DaemonRequest.Shutdown) },
    private val output: Appendable = System.out,
    private val errorOutput: Appendable = System.err,
    private val mcpRequest: (DaemonRequest) -> DaemonResponse = request,
) {
    /**
     * Source and binary compatible constructor retained for embedders from before MCP diagnostics.
     */
    public constructor(
        request: (DaemonRequest) -> DaemonResponse,
        shutdownRequest: () -> DaemonResponse,
        output: Appendable,
        errorOutput: Appendable,
    ) : this(request, shutdownRequest, output, errorOutput, request)

    /** Creates a CLI client that auto-starts the per-user daemon when needed. */
    public constructor(
        output: Appendable = System.out,
        errorOutput: Appendable = System.err,
        socketPath: Path? = null,
    ) : this(
        request =
            daemonRequest(
                socketPath,
                warningSink = { warning -> errorOutput.appendLine("warning: $warning") },
            ),
        mcpRequest = daemonRequest(socketPath, retainDiagnostics = true),
        shutdownRequest = daemonShutdownRequest(socketPath),
        output = output,
        errorOutput = errorOutput,
    )

    /** Parses and executes one CLI invocation, returning zero when it succeeds. */
    public fun run(arguments: List<String>): Int {
        val command = RootCommand(request, mcpRequest, shutdownRequest, output, errorOutput)
        return try {
            command.parse(versionFlagAsCommand(arguments))
            EXIT_SUCCESS
        } catch (exception: ProgramResult) {
            // Intentional early exit with a custom status (e.g. permissions denied → 1). Do not
            // treat as a usage error or print Clikt help — the command already wrote its output.
            exception.statusCode
        } catch (exception: CliktError) {
            if (exception.statusCode == EXIT_SUCCESS) {
                output.append(command.getFormattedHelp(exception))
                output.appendLine()
                EXIT_SUCCESS
            } else {
                usageFailure(command, exception, arguments)
            }
        } catch (exception: CliOutputException) {
            outputFailure(exception.message ?: "failed to write command output")
        } catch (exception: DaemonCommandException) {
            daemonFailure(
                exception.message ?: "daemon command failed",
                exitCodeFor(exception.code),
                guideTopicFor(exception.code),
            )
        } catch (exception: IOException) {
            daemonFailure(exception.message ?: "I/O failure")
        } catch (exception: IllegalArgumentException) {
            daemonFailure(exception.message ?: "invalid daemon endpoint")
        }
    }

    /**
     * `spectre --version` / `spectre -v` (optionally with `--json`) run the `version` command, so
     * both spellings share one implementation and its `--json` output.
     */
    private fun versionFlagAsCommand(arguments: List<String>): List<String> {
        val flags = arguments.filter { it != JSON_FLAG }
        return if (flags.size == 1 && flags.single() in VERSION_FLAGS) {
            listOf(VERSION_COMMAND) + arguments.filter { it == JSON_FLAG }
        } else {
            arguments
        }
    }

    /**
     * Prints a usage error with "maybe you meant" hints for unknown commands and options (#560).
     * With `--json` the error is a [UsageErrorJson] object instead of Clikt's text.
     */
    private fun usageFailure(
        command: RootCommand,
        exception: CliktError,
        arguments: List<String>,
    ): Int {
        val (reportedCommand, reportedError) =
            unknownCommandError(command, arguments) ?: (command to exception)
        val formattedHelp = reportedCommand.getFormattedHelp(reportedError).orEmpty()
        val hints = usageHints(reportedError, registeredCommandPaths(reportedCommand))
        if (JSON_FLAG in arguments.takeWhile { it != "--" }) {
            errorOutput.append(
                CLI_JSON.encodeToString(
                    UsageErrorJson(
                        error = usageErrorMessage(formattedHelp, reportedError),
                        hint = hints.firstOrNull(),
                    )
                )
            )
        } else {
            errorOutput.append(formattedHelp.trimEnd())
            hints.forEach { hint ->
                errorOutput.appendLine()
                errorOutput.append("hint: $hint")
            }
            // A hint from CommandHints may already point at `spectre guide --search`.
            if (hints.none { "spectre guide" in it }) {
                errorOutput.appendLine()
                errorOutput.append(GUIDE_USAGE_HINT)
            }
        }
        errorOutput.appendLine()
        return EXIT_USAGE_FAILURE
    }

    /**
     * Clikt reports `spectre keys pid-42 Enter` as "unexpected extra arguments", hiding the unknown
     * command name. When the arguments name an unknown command, re-parse only up to that name with
     * a throwaway root, so Clikt reports "no such subcommand" for it. The throwaway root cannot
     * reach the daemon or the real output streams, and parsing stops at the unknown name, so no
     * command runs.
     */
    private fun unknownCommandError(
        command: RootCommand,
        arguments: List<String>,
    ): Pair<RootCommand, CliktError>? {
        val index = unknownCommandIndex(command, arguments) ?: return null
        val probe =
            RootCommand(
                request = { error("usage probe must not contact the daemon") },
                mcpRequest = { error("usage probe must not contact the daemon") },
                shutdownRequest = { error("usage probe must not contact the daemon") },
                output = StringBuilder(),
                errorOutput = StringBuilder(),
            )
        return try {
            probe.parse(arguments.subList(0, index + 1))
            null
        } catch (exception: CliktError) {
            probe to exception
        }
    }

    private fun daemonFailure(
        message: String,
        exitCode: Int = EXIT_DAEMON_FAILURE,
        guideTopic: String = guideTopicFor(null),
    ): Int {
        errorOutput.append("Spectre daemon error: $message")
        errorOutput.appendLine()
        errorOutput.append(guideHint(guideTopic))
        errorOutput.appendLine()
        return exitCode
    }

    private fun outputFailure(message: String): Int {
        errorOutput.append("Spectre output error: $message")
        errorOutput.appendLine()
        return EXIT_OUTPUT_FAILURE
    }
}

/** Runs the Spectre CLI with its default per-user daemon endpoint. */
public fun main(arguments: Array<String>) {
    useUtf8Output()
    // MCP stdio requires protocol-clean stdout. kotlin-logging (transitive via the MCP SDK)
    // prints "kotlin-logging: initializing..." to System.out unless disabled before first use.
    // Property is read once during KotlinLoggingConfiguration class init — set it before any
    // code loads io.github.oshai.kotlinlogging.KotlinLogging.
    if (System.getProperty("kotlin-logging.logStartupMessage") == null) {
        System.setProperty("kotlin-logging.logStartupMessage", "false")
    }
    exitProcess(
        minimumJdkPreflightError()?.let { message ->
            System.err.println(message)
            EXIT_DAEMON_FAILURE
        } ?: SpectreCli().run(arguments.asList())
    )
}

internal fun jdkPreflightError(
    featureVersion: Int = Runtime.version().feature(),
    hasAttachModule: Boolean = ModuleLayer.boot().findModule("jdk.attach").isPresent,
): String? =
    when {
        featureVersion < MINIMUM_JDK_FEATURE_VERSION ->
            "Spectre requires JDK $MINIMUM_JDK_FEATURE_VERSION or later; found Java $featureVersion."
        !hasAttachModule ->
            "Spectre requires a full JDK with the jdk.attach module; the current Java runtime does not provide it."
        else -> null
    }

internal fun minimumJdkPreflightError(featureVersion: Int = Runtime.version().feature()): String? =
    if (featureVersion < MINIMUM_JDK_FEATURE_VERSION) {
        "Spectre requires JDK $MINIMUM_JDK_FEATURE_VERSION or later; found Java $featureVersion."
    } else {
        null
    }

// Matches AttachRuntimePreflight. JDK 25+ additionally gets the Leyden AOT cache
// (see SpectreBootstrap/AotCache); JDK 21-24 run the CLI and its daemon uncached.
private const val MINIMUM_JDK_FEATURE_VERSION: Int = 21

private class RootCommand(
    request: (DaemonRequest) -> DaemonResponse,
    mcpRequest: (DaemonRequest) -> DaemonResponse,
    shutdownRequest: () -> DaemonResponse,
    output: Appendable,
    errorOutput: Appendable,
) : CliktCommand(name = "spectre") {
    init {
        subcommands(
            GuideCommand(output),
            AttachCommand(request, output),
            OpenCommand(request, output),
            DetachCommand(request, output),
            LaunchCommand(request, output, errorOutput),
            WindowsCommand(request, output),
            TreeCommand(request, output),
            AccessibilityCommand(request, output, errorOutput),
            FindCommand(request, output, errorOutput),
            FindByTextCommand(request, output),
            WaitForNodeCommand(request, output),
            WaitUntilGoneCommand(request, output),
            WaitForVisualIdleCommand(request, output),
            WaitCommand(request, output),
            ActCommand(request, output),
            ClickCommand(request, output),
            DoubleClickCommand(request, output),
            LongClickCommand(request, output),
            SwipeCommand(request, output),
            ScrollWheelCommand(request, output),
            PressKeyCommand(request, output),
            FocusWindowCommand(request, output),
            TypeCommand(request, output),
            ScreenshotCommand(request, output),
            CaptureCommand(request, output, errorOutput),
            CapturesCommand(request, output),
            RecordCommand(request, output),
            PermissionsCommand(output),
            PsCommand(request, output),
            DaemonCommand(request, shutdownRequest, output),
            InputLockCommand.default(output),
            McpCommand(mcpRequest),
            VersionCommand(output),
        )
        eagerOption(VERSION_FLAGS, help = "Print the Spectre CLI version and exit.") {
            throw PrintMessage(HUMAN_VERSION)
        }
    }

    /**
     * IPC frame write budget for this invocation, and for the daemon if this invocation starts it.
     *
     * A daemon that is already running keeps the budget it booted with, so asking for a different
     * one is refused at the handshake rather than half-applied — see `frameBudgetMismatchFailure`.
     * Scoped to one invocation: each `run` re-resolves from the environment before applying it.
     */
    private val maxFrameBytes: Int? by
        option(
                "--max-frame-bytes",
                help =
                    "Largest IPC frame payload, e.g. 64MiB (default) or 256MiB. Raise it for " +
                        "multi-monitor HiDPI fullscreen screenshots. Overrides " +
                        "\$SPECTRE_MAX_FRAME_BYTES. Applies to a daemon this command starts; " +
                        "against an already-running daemon on another budget it fails rather " +
                        "than half-applying (run `spectre daemon kill` first).",
            )
            .convert { raw ->
                FrameLimits.parseMaxFrameBytes(raw)
                    ?: throw CliktError(
                        "--max-frame-bytes must be a positive size (e.g. 64MiB), got '$raw'"
                    )
            }

    override fun helpEpilog(context: Context): String = GUIDE_HELP_FOOTER

    override fun run() {
        // Re-resolve per invocation: SpectreCli.run can be called repeatedly in one process, and a
        // --max-frame-bytes from an earlier call would otherwise leave this one silently requesting
        // a budget it never asked for — enough to fail the daemon handshake or boot a daemon on it.
        val explicitBudget = maxFrameBytes
        if (explicitBudget == null) {
            FrameLimits.resetToEnvironment()
        } else {
            try {
                FrameLimits.configure(explicitBudget)
            } catch (exception: IllegalArgumentException) {
                throw CliktError(exception.message ?: "invalid --max-frame-bytes", exception)
            }
        }
    }
}

private class AccessibilityCommand(
    request: (DaemonRequest) -> DaemonResponse,
    output: Appendable,
    errorOutput: Appendable,
) : CliktCommand(name = "a11y") {
    init {
        subcommands(AccessibilityTreeCommand(request, output, errorOutput))
    }

    override fun run() = Unit
}

private class AccessibilityTreeCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
    private val errorOutput: Appendable,
) : CliktCommand(name = "tree") {
    private val pid: Long? by option("--pid").long()
    private val windowTitle: String? by option("--window")
    private val sessionId: String? by option("--session")
    private val windowIndex: Int by option("--window-index").int().default(0)
    private val maximumDepth: Int by option("--maximum-depth").int().default(64)
    private val maximumNodeCount: Int by option("--maximum-node-count").int().default(10_000)
    private val timeoutMs: Long by option("--timeout-ms").long().default(750)
    private val allowAccessibilityEnable: Boolean by
        option("--allow-accessibility-enable").flag(default = false)

    override fun run() {
        if (listOf(pid, windowTitle, sessionId).count { it != null } != 1) {
            throw CliktError("exactly one of --pid, --window, or --session is required")
        }
        require(windowIndex >= 0) { "--window-index must not be negative" }
        require(maximumDepth > 0 && maximumNodeCount > 0 && timeoutMs > 0) {
            "accessibility traversal budgets must be positive"
        }
        when (
            val response =
                request(
                    DaemonRequest.AccessibilityTree(
                        pid,
                        windowTitle,
                        sessionId,
                        windowIndex,
                        maximumDepth,
                        maximumNodeCount,
                        timeoutMs,
                        allowAccessibilityEnable,
                    )
                )
        ) {
            is DaemonResponse.AccessibilitySnapshotResult -> printSnapshot(response.snapshot)
            is DaemonResponse.AccessibilityErrorResult -> {
                response.error.partialSnapshot?.let(::printSnapshot)
                throw DaemonCommandException(
                    DaemonResponse.Error(
                        DaemonErrorCode.OperationFailed,
                        "${response.error.rawCode ?: response.error.code}: ${response.error.message}",
                    )
                )
            }
            is DaemonResponse.Error -> throw DaemonCommandException(response)
            else -> error("Daemon returned an unexpected response to accessibility tree")
        }
    }

    private fun printSnapshot(snapshot: AccessibilitySnapshot) {
        snapshot.notes.forEach { errorOutput.appendLine("notice: $it") }
        output.append(CLI_JSON.encodeToString(snapshot)).appendLine()
    }
}

private class VersionCommand(private val output: Appendable) :
    CliktCommand(name = VERSION_COMMAND) {
    private val json: Boolean by option(JSON_FLAG).flag(default = false)

    override fun help(context: Context): String = "Print the Spectre CLI version."

    override fun run() {
        if (json) {
            output.append(
                CLI_JSON.encodeToString(VersionJson(spectreVersion = SpectreBuildMetadata.version))
            )
        } else {
            output.append(HUMAN_VERSION)
        }
        output.appendLine()
    }
}

/** `--json` body for a usage error, written to stderr. [hint] is `null` when there is none. */
@Serializable
private data class UsageErrorJson(
    val version: Int = JSON_VERSION,
    val error: String,
    val hint: String?,
)

@Serializable
private data class VersionJson(val version: Int = JSON_VERSION, val spectreVersion: String)

private class McpCommand(private val request: (DaemonRequest) -> DaemonResponse) :
    CliktCommand(name = "mcp") {
    override fun run(): Unit = SpectreMcpServer.run(request)
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class TypeCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "type") {
    private val sessionId: String by argument()
    private val text: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (val response = request(DaemonRequest.TypeText(sessionId, text))) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to type")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Typed text.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class ScreenshotCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "screenshot") {
    private val sessionId: String by argument()
    private val outputPath: Path? by option("--output").path()
    private val windowIndex: Int? by
        option(
                "--window",
                help =
                    "Window index of an app session (default 0). Unsupported on an attached " +
                        "session (fails closed; occlusion/privacy risk) — use --fullscreen there.",
            )
            .int()
    private val surfaceId: String? by
        option(
            "--surface",
            help =
                "Tracked surface id from `spectre windows --json`. Currently unsupported on " +
                    "attach (fails closed) — use --fullscreen instead.",
        )
    private val fullscreen: Boolean by
        option(
                "--fullscreen",
                help =
                    "Capture the full virtual desktop (explicit opt-in; the only whole-desktop " +
                        "mode on this CLI path). The PNG is screen-pixel sized, not dp sized.",
            )
            .flag(default = false)
    private val json: Boolean by option("--json").flag(default = false)

    override fun help(context: Context): String =
        "Capture a PNG. An app session captures one window. On an attached session, " +
            "window/surface targets (default) fail closed because attach cannot produce an " +
            "occlusion-safe native window still (#359). Pass --fullscreen for an explicit " +
            "full-desktop capture."

    override fun run() {
        if (fullscreen && (windowIndex != null || surfaceId != null)) {
            throw CliktError(
                "screenshot: --fullscreen cannot be combined with --window or --surface"
            )
        }
        val pngBytes =
            when (
                val response =
                    request(
                        DaemonRequest.Screenshot(
                            sessionId = sessionId,
                            windowIndex = windowIndex,
                            surfaceId = surfaceId,
                            fullscreen = fullscreen,
                        )
                    )
            ) {
                is DaemonResponse.Screenshot -> response.pngBytes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to screenshot")
            }
        val path =
            try {
                val destination = outputPath ?: Files.createTempFile("spectre-screenshot-", ".png")
                Files.write(destination, pngBytes)
                destination
            } catch (exception: IOException) {
                throw CliOutputException(exception)
            }
        if (json) output.append(CLI_JSON.encodeToString(ScreenshotJson(path = path.toString())))
        else output.append(path.toString())
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class CaptureCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
    private val errorOutput: Appendable,
) : CliktCommand(name = "capture") {
    private val sessionId: String by argument()
    private val windowIndex: Int by option("--window").int().default(0)
    private val outDir: Path? by option("--out-dir").path()
    private val source: DaemonCaptureSource by
        option("--source")
            .convert { raw ->
                when (raw) {
                    "compose" -> DaemonCaptureSource.Compose
                    "accessibility" -> DaemonCaptureSource.Accessibility
                    else -> throw CliktError("--source must be compose or accessibility")
                }
            }
            .default(DaemonCaptureSource.Compose)
    private val json: Boolean by option("--json").flag(default = false)
    private val allowAccessibilityEnable: Boolean by
        option("--allow-accessibility-enable").flag(default = false)

    override fun run() {
        if (allowAccessibilityEnable && source != DaemonCaptureSource.Accessibility) {
            throw CliktError("--allow-accessibility-enable requires --source accessibility")
        }
        val response =
            request(
                DaemonRequest.Capture(
                    sessionId = sessionId,
                    windowIndex = windowIndex,
                    outDir = outDir?.toAbsolutePath()?.normalize()?.toString(),
                    source = source,
                    allowAccessibilityEnable = allowAccessibilityEnable,
                )
            )
        val capture =
            when (response) {
                is DaemonResponse.Capture -> response
                is DaemonResponse.AccessibilityErrorResult ->
                    throw DaemonCommandException(
                        DaemonResponse.Error(
                            DaemonErrorCode.OperationFailed,
                            "${response.error.rawCode ?: response.error.code}: ${response.error.message}",
                        )
                    )
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to capture")
            }
        capture.notes.forEach { errorOutput.appendLine("notice: $it") }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    CaptureJson(
                        directory = capture.directory,
                        captureJson = capture.captureJsonPath,
                        screenshotPng = capture.screenshotPngPath,
                        schemaVersion = capture.schemaVersion,
                        windowIndex = capture.windowIndex,
                        nodeCount = capture.nodeCount,
                        taggedNodeCount = capture.taggedNodeCount,
                        textedNodeCount = capture.textedNodeCount,
                        imageWidth = capture.imageWidth,
                        imageHeight = capture.imageHeight,
                        captureDurationMs = capture.captureDurationMs,
                        skillHint = CaptureSessionReport.CAPTURE_SKILL_NAME,
                    )
                )
            )
        } else {
            output.append("Captured ${capture.nodeCount} nodes → ${capture.directory}")
            output.appendLine()
            output.append(
                "See agent skill `${CaptureSessionReport.CAPTURE_SKILL_NAME}` for capture.json / jq workflows."
            )
        }
        output.appendLine()
    }
}

private class RecordCommand(request: (DaemonRequest) -> DaemonResponse, output: Appendable) :
    CliktCommand(name = "record") {
    init {
        subcommands(
            RecordStartCommand(request, output),
            RecordStopCommand(request, output),
            RecordStatusCommand(request, output),
        )
    }

    override fun run(): Unit = Unit
}

private class RecordStartCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "start") {
    private val sessionId: String by argument()
    private val outputPath: Path? by option("--output").path()
    /** Prefer `--window`; `--window-index` is kept as a compatibility alias. */
    private val windowIndex: Int? by option("--window", "--window-index").int()
    private val fullscreen: Boolean by
        option(
                "--fullscreen",
                help =
                    "Record the full primary display instead of a tracked window " +
                        "(multi-monitor desktops are not supported yet)",
            )
            .flag(default = false)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        if (fullscreen && windowIndex != null) {
            throw CliktError(
                "record start: --fullscreen cannot be combined with --window / --window-index"
            )
        }
        // Null --output: daemon allocates under the capture root (ledger + live prune).
        val destination =
            try {
                outputPath?.toAbsolutePath()?.normalize()?.toString()
            } catch (exception: IOException) {
                throw CliOutputException(exception)
            }
        val recording =
            when (
                val response =
                    request(
                        DaemonRequest.StartRecording(
                            sessionId = sessionId,
                            outputPath = destination,
                            windowIndex = windowIndex ?: 0,
                            fullscreen = fullscreen,
                        )
                    )
            ) {
                is DaemonResponse.RecordingStarted -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to record start")
            }
        printRecording(recording.sessionId, recording.outputPath, json, output, "Recording to")
    }
}

private class RecordStopCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "stop") {
    private val sessionId: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val recording =
            when (val response = request(DaemonRequest.StopRecording(sessionId))) {
                is DaemonResponse.RecordingStopped -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to record stop")
            }
        printRecording(
            recording.sessionId,
            recording.outputPath,
            json,
            output,
            "Recording saved to",
            recording.diagnostics ?: DaemonResponse.RecordingDiagnostics(),
        )
    }
}

private class RecordStatusCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "status") {
    private val sessionId: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val status =
            when (val response = request(DaemonRequest.RecordingStatus(sessionId))) {
                is DaemonResponse.RecordingStatus -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to record status")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    RecordingStatusJson(
                        sessionId = status.sessionId,
                        active = status.active,
                        path = status.outputPath,
                        captureDirectory = status.captureDirectory,
                    )
                )
            )
            output.appendLine()
            return
        }
        if (!status.active) {
            output.append("No active recording for session ${status.sessionId}")
            output.appendLine()
            return
        }
        output.append("Recording active: ${status.outputPath}")
        status.captureDirectory?.let { output.append(" (capture dir $it)") }
        output.appendLine()
    }
}

@Serializable
private data class RecordingStatusJson(
    val sessionId: String,
    val active: Boolean,
    val path: String? = null,
    val captureDirectory: String? = null,
)

private val APP_ACTIONS: Set<String> =
    setOf(
        "press",
        "toggle",
        "focus",
        "set-value",
        "expand",
        "collapse",
        "increment",
        "decrement",
        "scroll-into-view",
        "show-menu",
    )

private class ActCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "act") {
    private val sessionId: String by argument()
    private val ref: String by argument()
    private val action: String by argument()
    private val value: String? by argument().optional()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        if (action !in APP_ACTIONS) {
            throw CliktError(
                "unknown action '$action'; expected one of ${APP_ACTIONS.joinToString()}"
            )
        }
        val acted =
            when (val response = request(DaemonRequest.Act(sessionId, ref, action, value))) {
                is DaemonResponse.Acted -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to act")
            }
        if (json) {
            output.append(CLI_JSON.encodeToString(acted.toJson(sessionId)))
        } else {
            val sideEffects =
                acted.sideEffects.joinToString(",") { effect ->
                    if (effect.detail == null) effect.kind else "${effect.kind}=${effect.detail}"
                }
            output.append(
                "mechanism=${acted.mechanism} submission=${acted.submission} " +
                    "effect=${acted.effect} sideEffects=[$sideEffects]"
            )
        }
        output.appendLine()
    }

    private fun DaemonResponse.Acted.toJson(sessionId: String) =
        ActJson(
            id = sessionId,
            mechanism = mechanism,
            submission = submission,
            effect = effect,
            sideEffects = sideEffects,
        )
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class ClickCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "click") {
    private val sessionId: String by argument()
    private val nodeKey: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (val response = request(DaemonRequest.Click(sessionId, nodeKey))) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to click")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Clicked $nodeKey.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class DoubleClickCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "double-click") {
    private val sessionId: String by argument()
    private val nodeKey: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (val response = request(DaemonRequest.DoubleClick(sessionId, nodeKey))) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to double-click")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Double-clicked $nodeKey.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class LongClickCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "long-click") {
    private val sessionId: String by argument()
    private val nodeKey: String by argument()
    private val holdForMs: Long by option("--hold-ms").long().default(500)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (
                val response =
                    request(DaemonRequest.LongClick(sessionId, nodeKey, holdForMs = holdForMs))
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to long-click")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Long-clicked $nodeKey (${holdForMs}ms).")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class SwipeCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "swipe") {
    private val sessionId: String by argument()
    private val fromNodeKey: String? by option("--from")
    private val toNodeKey: String? by option("--to")
    private val startX: Int? by option("--start-x").int()
    private val startY: Int? by option("--start-y").int()
    private val endX: Int? by option("--end-x").int()
    private val endY: Int? by option("--end-y").int()
    private val steps: Int by option("--steps").int().default(12)
    private val durationMs: Long by option("--duration-ms").long().default(200)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (
                val response =
                    request(
                        DaemonRequest.Swipe(
                            sessionId = sessionId,
                            fromNodeKey = fromNodeKey,
                            toNodeKey = toNodeKey,
                            startX = startX,
                            startY = startY,
                            endX = endX,
                            endY = endY,
                            steps = steps,
                            durationMs = durationMs,
                        )
                    )
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to swipe")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Swipe completed.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class ScrollWheelCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "scroll-wheel") {
    private val sessionId: String by argument()
    private val nodeKey: String by argument()
    private val wheelClicks: Int by argument().int()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (
                val response = request(DaemonRequest.ScrollWheel(sessionId, nodeKey, wheelClicks))
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to scroll-wheel")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Scrolled $nodeKey by $wheelClicks wheel clicks.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class PressKeyCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "press-key") {
    private val sessionId: String by argument()
    private val key: KeyChord by
        argument(
                name = "key",
                help =
                    "Key name (Enter, Tab, Escape, A, Digit7, F5, PageDown, /), chord (Ctrl+Shift+P, " +
                        "Cmd+K), or integer java.awt.event.KeyEvent code",
            )
            .convert { raw ->
                try {
                    parseKeyChord(raw)
                } catch (exception: IllegalArgumentException) {
                    fail(exception.message ?: "invalid key '$raw'")
                }
            }
    private val extraModifiers: Int by
        option(
                "--modifiers",
                help =
                    "Modifier names (shift, ctrl/control, alt/option, meta/cmd/command; comma- " +
                        "or '+'-separated) or an integer java.awt.event.InputEvent mask",
            )
            .convert { raw ->
                try {
                    parseModifiers(raw)
                } catch (exception: IllegalArgumentException) {
                    fail(exception.message ?: "invalid modifiers '$raw'")
                }
            }
            .default(0)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val keyCode = key.keyCode
        val modifiers = key.modifiers or extraModifiers
        val completedSessionId =
            when (val response = request(DaemonRequest.PressKey(sessionId, keyCode, modifiers))) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to press-key")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Pressed key $keyCode (modifiers=$modifiers).")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class FocusWindowCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "focus-window") {
    private val sessionId: String by argument()
    private val windowIndex: Int by
        option("--window", help = "Window index from `spectre windows` (default 0).")
            .int()
            .default(0)
    private val json: Boolean by option("--json").flag(default = false)

    override fun help(context: Context): String =
        "Raise and focus a window of an attached session. Only real OS input needs this " +
            "before press-key or type."

    override fun run() {
        val completedSessionId =
            when (val response = request(DaemonRequest.FocusWindow(sessionId, windowIndex))) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to focus-window")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Focused window $windowIndex.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class FindCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
    private val errorOutput: Appendable,
) : CliktCommand(name = "find") {
    private val sessionId: String by argument()
    private val testTag: String? by argument().optional()
    private val id: String? by option("--id")
    private val role: String? by option("--role")
    private val name: String? by option("--name")
    private val states: List<String> by option("--state").multiple()
    private val window: String? by option("--window")
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val appSelectorUsed =
            id != null || role != null || name != null || states.isNotEmpty() || window != null
        if (testTag != null && appSelectorUsed) {
            throw CliktError("a Compose test tag cannot be combined with app selectors")
        }
        val tag = testTag
        when {
            tag != null -> findCompose(tag)
            appSelectorUsed -> findApp()
            else ->
                throw CliktError(
                    "find requires a test tag or an app selector (--id/--role/--name/--state/--window)"
                )
        }
    }

    private fun findCompose(tag: String) {
        val nodes =
            when (val response = request(DaemonRequest.FindByTestTag(sessionId, tag))) {
                is DaemonResponse.Nodes -> response.nodes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to find")
            }
        if (json) output.append(CLI_JSON.encodeToString(TreeJson(nodes = nodes.map(::NodeJson))))
        else output.append(nodes.joinToString("\n", transform = ::formatNodeLine))
        output.appendLine()
    }

    private fun formatAppNodeLine(
        node: dev.sebastiano.spectre.cli.daemon.AccessibilityNode
    ): String =
        listOfNotNull(
                node.key,
                node.ref,
                node.role ?: node.platformRole,
                node.name?.let { "\"$it\"" },
                node.id?.let { "#$it" },
            )
            .joinToString(" ")

    private fun findApp() {
        val nodes =
            when (
                val response =
                    request(
                        DaemonRequest.FindAppNode(
                            sessionId = sessionId,
                            id = id,
                            role = role,
                            name = name,
                            states = states,
                            window = window,
                        )
                    )
            ) {
                is DaemonResponse.AppNodes -> {
                    response.notes.forEach { errorOutput.appendLine("notice: $it") }
                    response.nodes
                }
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                is DaemonResponse.AccessibilityErrorResult ->
                    throw DaemonCommandException(
                        DaemonResponse.Error(
                            DaemonErrorCode.OperationFailed,
                            "${response.error.rawCode ?: response.error.code}: ${response.error.message}",
                        )
                    )
                else -> error("Daemon returned an unexpected response to find")
            }
        if (json) {
            output.append(CLI_JSON.encodeToString(AppNodesJson(nodes = nodes)))
        } else {
            output.append(nodes.joinToString("\n", transform = ::formatAppNodeLine))
        }
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class FindByTextCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "find-text") {
    private val sessionId: String by argument()
    private val text: String by argument()
    private val substring: Boolean by option("--substring").flag(default = false)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val nodes =
            when (
                val response =
                    request(
                        DaemonRequest.FindByText(
                            sessionId = sessionId,
                            text = text,
                            exact = !substring,
                        )
                    )
            ) {
                is DaemonResponse.Nodes -> response.nodes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to find-text")
            }
        if (json) output.append(CLI_JSON.encodeToString(TreeJson(nodes = nodes.map(::NodeJson))))
        else output.append(nodes.joinToString("\n", transform = ::formatNodeLine))
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class WaitForNodeCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "wait-for-node") {
    private val sessionId: String by argument()
    private val tag: String? by option("--tag")
    private val text: String? by option("--text")
    private val timeoutMs: Long by option("--timeout-ms").long().default(5_000)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val nodes =
            when (
                val response =
                    request(
                        DaemonRequest.WaitForNode(
                            sessionId = sessionId,
                            tag = tag,
                            text = text,
                            timeoutMs = timeoutMs,
                        )
                    )
            ) {
                is DaemonResponse.Nodes -> response.nodes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to wait-for-node")
            }
        if (json) output.append(CLI_JSON.encodeToString(TreeJson(nodes = nodes.map(::NodeJson))))
        else
            output.append(
                nodes.joinToString("\n") { node ->
                    "${node.key} ${node.testTag ?: node.role ?: "Node"}"
                }
            )
        output.appendLine()
    }
}

/**
 * `spectre wait-until-gone <session> --tag/--text` — wait for absence (#438).
 *
 * The absence counterpart to `wait-for-node`: it returns once nothing matches, and on timeout the
 * daemon error already names the selector, the timeout, and how many matching nodes were still
 * present, so the command lets that message through rather than restating it.
 */
@OptIn(ExperimentalSpectreAgentApi::class)
private class WaitUntilGoneCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "wait-until-gone") {
    private val sessionId: String by argument()
    private val tag: String? by option("--tag")
    private val text: String? by option("--text")
    private val timeoutMs: Long by option("--timeout-ms").long().default(5_000)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (
                val response =
                    request(
                        DaemonRequest.WaitUntilGone(
                            sessionId = sessionId,
                            tag = tag,
                            text = text,
                            timeoutMs = timeoutMs,
                        )
                    )
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to wait-until-gone")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Selector gone for session $completedSessionId.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class WaitForVisualIdleCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "wait-for-visual-idle") {
    private val sessionId: String by argument()
    private val timeoutMs: Long by option("--timeout-ms").long().default(5_000)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val completedSessionId =
            when (
                val response =
                    request(
                        DaemonRequest.WaitForVisualIdle(
                            sessionId = sessionId,
                            timeoutMs = timeoutMs,
                        )
                    )
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to wait-for-visual-idle")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Visual idle for session $completedSessionId.")
        output.appendLine()
    }
}

/**
 * `spectre wait --reload-settled <session>` — await Compose Hot Reload settle (#211).
 *
 * Only meaningful on reload-aware sessions; non-HR targets fail closed immediately with
 * `hotReloadUnavailable`.
 */
@OptIn(ExperimentalSpectreAgentApi::class)
private class WaitCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "wait") {
    private val sessionId: String by argument(help = "Attached session id")
    private val reloadSettled: Boolean by
        option(
                "--reload-settled",
                help =
                    "Wait until a Compose Hot Reload completes (request → result → UIRendered → Ping/Ack).",
            )
            .flag(default = false)
    private val timeoutMs: Long by option("--timeout-ms").long().default(60_000)
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        if (!reloadSettled) {
            throw CliktError(
                "Specify --reload-settled (the only wait mode supported by this command). Other " +
                    "commands already wait for the UI to be idle; to wait for UI state, use " +
                    "'spectre wait-for-node', 'spectre wait-until-gone', or " +
                    "'spectre wait-for-visual-idle'."
            )
        }
        val completedSessionId =
            when (
                val response =
                    request(
                        DaemonRequest.WaitForReloadSettled(
                            sessionId = sessionId,
                            timeoutMs = timeoutMs,
                        )
                    )
            ) {
                is DaemonResponse.Completed -> response.sessionId
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to wait --reload-settled")
            }
        if (json) output.append(CLI_JSON.encodeToString(CompletionJson(id = completedSessionId)))
        else output.append("Reload settled for session $completedSessionId.")
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class TreeCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "tree") {
    private val sessionId: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val nodes =
            when (val response = request(DaemonRequest.AllNodes(sessionId))) {
                is DaemonResponse.Nodes -> response.nodes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to tree")
            }
        if (json) output.append(CLI_JSON.encodeToString(TreeJson(nodes = nodes.map(::NodeJson))))
        else output.append(nodes.joinToString("\n", transform = ::formatNodeLine))
        output.appendLine()
    }
}

@OptIn(ExperimentalSpectreAgentApi::class)
private class WindowsCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "windows") {
    private val sessionId: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        when (val response = request(DaemonRequest.Windows(sessionId))) {
            is DaemonResponse.Windows -> printWindows(response.windows)
            is DaemonResponse.AppWindows -> printAppWindows(response)
            is DaemonResponse.Error -> throw DaemonCommandException(response)
            else -> error("Daemon returned an unexpected response to windows")
        }
    }

    private fun printWindows(
        windows: List<dev.sebastiano.spectre.agent.transport.WindowSummaryDto>
    ) {
        if (json) {
            output.append(CLI_JSON.encodeToString(WindowsJson(windows = windows.map(::WindowJson))))
        } else {
            output.append(
                windows.joinToString("\n") { window ->
                    "${window.index} ${window.title ?: "(untitled)"}"
                }
            )
        }
        output.appendLine()
    }

    private fun printAppWindows(response: DaemonResponse.AppWindows) {
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    AppWindowsJson(
                        discovery =
                            when (response.discovery) {
                                AppWindowDiscovery.Complete -> "complete"
                                AppWindowDiscovery.Partial -> "partial"
                            },
                        windows = response.windows.map(::toAppWindowJson),
                        notes = response.notes,
                    )
                )
            )
        } else {
            output.append(
                if (response.windows.isEmpty()) "No windows."
                else response.windows.joinToString("\n", transform = ::humanAppWindow)
            )
            if (response.discovery == AppWindowDiscovery.Partial) {
                output.appendLine()
                output.append("Window discovery is partial.")
                response.notes.forEach { note ->
                    output.appendLine()
                    output.append("  $note")
                }
            }
        }
        output.appendLine()
    }

    private fun toAppWindowJson(
        window: dev.sebastiano.spectre.cli.daemon.AppWindowSummary
    ): AppWindowJson =
        AppWindowJson(
            index = window.index,
            providerKey = window.providerKey,
            nativeId = window.nativeId,
            title = window.title,
            outerFrame = window.outerFrame?.let { RectJson(it.x, it.y, it.width, it.height) },
            contentFrame = window.contentFrame?.let { RectJson(it.x, it.y, it.width, it.height) },
            scale = window.scale,
            display = window.display,
            boundsSpace = window.boundsSpace,
            providerState = window.providerState,
            bindings = window.bindings,
        )

    private fun humanAppWindow(window: dev.sebastiano.spectre.cli.daemon.AppWindowSummary): String =
        "${window.index} ${window.nativeId ?: "(no native id)"} " +
            "${window.title ?: "(untitled)"} [${window.bindings.joinToString(",")}]"
}

private class DetachCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "detach") {
    private val sessionId: String by argument()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val detached =
            when (val response = request(DaemonRequest.Detach(sessionId))) {
                is DaemonResponse.Detached -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to detach")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    DetachJson(
                        id = detached.sessionId,
                        finalizedRecordingPath = detached.finalizedRecordingPath,
                        diagnostics = detached.diagnostics,
                        recordingError = detached.recordingError,
                        captureCount = detached.captureCount,
                        captureBytes = detached.captureBytes,
                        capturePaths = detached.capturePaths,
                        pruneCommand = detached.pruneCommand,
                        skillHint = detached.skillHint,
                    )
                )
            )
        } else {
            output.append("Detached ${detached.sessionId}.")
            detached.finalizedRecordingPath?.let { path ->
                output.appendLine()
                output.append("Finalized active recording: $path")
                detached.diagnostics?.let { output.appendDiagnostics(it) }
            }
            detached.recordingError?.let { output.appendLine().append(it) }
            if (detached.captureCount > 0) {
                output.appendLine()
                output.append(
                    "This session wrote ${detached.captureCount} captures, " +
                        formatCaptureMegabytes(detached.captureBytes) +
                        " MB:"
                )
                detached.capturePaths.forEach { path ->
                    output.appendLine()
                    output.append("  $path")
                }
                detached.pruneCommand?.let { command ->
                    output.appendLine()
                    output.append("Prune with: $command")
                }
                detached.skillHint?.let { skill ->
                    output.appendLine()
                    output.append("See agent skill `$skill` for capture.json / jq workflows.")
                }
            }
        }
        output.appendLine()
    }
}

private class OpenCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "open") {
    private val pidOption: Long? by option("--pid").long()
    private val window: String? by option("--window")
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val pid = pidOption ?: throw CliktError("--pid is required")
        if (pid <= 0) throw CliktError("--pid must be positive")
        window?.let { if (it.isBlank()) throw CliktError("--window must not be blank") }
        val opened =
            when (val response = request(DaemonRequest.Open(pid = pid, window = window))) {
                is DaemonResponse.Opened -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to open")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(AttachJson(id = opened.sessionId, pid = opened.targetPid))
            )
        } else {
            output.append(
                humanSession(DaemonSessionSummary(opened.sessionId, opened.targetPid, null))
            )
        }
        output.appendLine()
    }
}

private class AttachCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "attach") {
    private val targetPid: Long by argument().long()
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val session =
            when (val response = request(DaemonRequest.Attach(targetPid))) {
                is DaemonResponse.Attached -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to attach")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    AttachJson(
                        id = session.sessionId,
                        pid = session.targetPid,
                        sessionInfo = session.sessionInfo,
                    )
                )
            )
        } else {
            output.append(
                humanSession(
                    DaemonSessionSummary(
                        session.sessionId,
                        session.targetPid,
                        session.sessionInfo,
                    )
                )
            )
        }
        output.appendLine()
    }
}

private class PsCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "ps") {
    private val json: Boolean by option("--json").flag(default = false)
    private val apps: Boolean by
        option("--apps", help = "List processes that own visible windows, not only JVMs")
            .flag(default = false)

    override fun run() {
        if (apps) return listApps()
        val processes =
            when (
                val response =
                    request(DaemonRequest.ListJvmProcesses(ProcessHandle.current().pid()))
            ) {
                is DaemonResponse.JvmProcesses -> response.processes
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to list JVM processes")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(PsJson(processes = processes.map(::PsProcessJson)))
            )
        } else {
            output.append(
                if (processes.isEmpty()) "No attachable JVM processes."
                else processes.joinToString("\n", transform = ::humanProcess)
            )
        }
        output.appendLine()
    }

    private fun listApps() {
        val response =
            when (val response = request(DaemonRequest.ListApps)) {
                is DaemonResponse.Apps -> response
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to list apps")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    PsAppsJson(
                        apps = response.apps,
                        discovery = response.discovery,
                        notes = response.notes,
                    )
                )
            )
        } else {
            val lines =
                response.apps.map { app ->
                    listOf(app.pid.toString(), app.name ?: "(unknown)")
                        .plus(app.windowTitles.map { "\"$it\"" })
                        .joinToString(" ")
                } + response.notes.map { "note: $it" }
            output.append(lines.ifEmpty { listOf("No processes with windows.") }.joinToString("\n"))
        }
        output.appendLine()
    }
}

private class DaemonCommand(
    request: (DaemonRequest) -> DaemonResponse,
    shutdownRequest: () -> DaemonResponse,
    output: Appendable,
) : CliktCommand(name = "daemon") {
    init {
        subcommands(
            DaemonStatusCommand(request, output),
            DaemonKillCommand(shutdownRequest, output),
        )
    }

    override fun run(): Unit = Unit
}

private class DaemonKillCommand(
    private val shutdownRequest: () -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "kill") {
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val recordings =
            when (val response = shutdownRequest()) {
                DaemonResponse.ShuttingDown -> emptyList()
                is DaemonResponse.ShuttingDownWithRecordings -> response.recordings
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> error("Daemon returned an unexpected response to shutdown")
            }
        if (json) {
            output.append(CLI_JSON.encodeToString(DaemonKillJson(recordings = recordings)))
        } else {
            output.append("Daemon stopped.")
            recordings.forEach { recording ->
                output.appendLine()
                if (recording.error == null) {
                    output.append(
                        "Finalized active recording for ${recording.sessionId}: " +
                            recording.outputPath
                    )
                    recording.diagnostics?.let { output.appendDiagnostics(it) }
                } else {
                    output.append(
                        "Failed to finalize active recording for ${recording.sessionId} at " +
                            "${recording.outputPath}: ${recording.error}"
                    )
                }
            }
        }
        output.appendLine()
    }
}

private class DaemonStatusCommand(
    private val request: (DaemonRequest) -> DaemonResponse,
    private val output: Appendable,
) : CliktCommand(name = "status") {
    private val json: Boolean by option("--json").flag(default = false)

    override fun run() {
        val sessions =
            when (val response = request(DaemonRequest.ListSessions)) {
                is DaemonResponse.Sessions -> response.sessions
                is DaemonResponse.Error -> throw DaemonCommandException(response)
                else -> throw CliktError("Daemon returned an unexpected response to list sessions")
            }
        if (json) {
            output.append(
                CLI_JSON.encodeToString(
                    DaemonStatusJson(sessions = sessions.map(::DaemonSessionJson))
                )
            )
            output.appendLine()
        } else {
            output.append(
                if (sessions.isEmpty()) "No daemon sessions."
                else sessions.joinToString("\n", transform = ::humanSession)
            )
            output.appendLine()
        }
    }
}

@Serializable
private data class DaemonStatusJson(
    val version: Int = JSON_VERSION,
    val sessions: List<DaemonSessionJson>,
)

@Serializable
private data class DaemonKillJson(
    val version: Int = JSON_VERSION,
    val stopped: Boolean = true,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val recordings: List<DaemonResponse.FinalizedRecording> = emptyList(),
)

/** [sessionId] repeats [id] under the key `record status --json` and MCP use (#560). */
@Serializable
private data class DaemonSessionJson(val id: String, val sessionId: String = id, val pid: Long)

/** [sessionId] repeats [id] under the key `record status --json` and MCP use (#560). */
@Serializable
private data class AttachJson(
    val version: Int = JSON_VERSION,
    val id: String,
    val sessionId: String = id,
    val pid: Long,
    val sessionInfo: dev.sebastiano.spectre.cli.daemon.DaemonSessionInfo? = null,
)

@Serializable
private data class DetachJson(
    val version: Int = JSON_VERSION,
    val id: String,
    val finalizedRecordingPath: String? = null,
    val diagnostics: DaemonResponse.RecordingDiagnostics? = null,
    val recordingError: String? = null,
    val captureCount: Int = 0,
    val captureBytes: Long = 0L,
    val capturePaths: List<String> = emptyList(),
    val pruneCommand: String? = null,
    val skillHint: String? = null,
)

@Serializable
private data class ActJson(
    val version: Int = JSON_VERSION,
    val id: String,
    val mechanism: String,
    val submission: String,
    val effect: String,
    val sideEffects: List<DaemonResponse.ActionSideEffectResult> = emptyList(),
)

@Serializable private data class CompletionJson(val version: Int = JSON_VERSION, val id: String)

@Serializable private data class ScreenshotJson(val version: Int = JSON_VERSION, val path: String)

@Serializable
private data class CaptureJson(
    val version: Int = JSON_VERSION,
    val directory: String,
    val captureJson: String,
    val screenshotPng: String,
    val schemaVersion: Int,
    val windowIndex: Int,
    val nodeCount: Int,
    val taggedNodeCount: Int,
    val textedNodeCount: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val captureDurationMs: Long,
    val skillHint: String = CaptureSessionReport.CAPTURE_SKILL_NAME,
)

@Serializable
private data class WindowsJson(val version: Int = JSON_VERSION, val windows: List<WindowJson>)

@Serializable
private data class TreeJson(val version: Int = JSON_VERSION, val nodes: List<NodeJson>)

@Serializable
private data class AppNodesJson(
    val version: Int = JSON_VERSION,
    val nodes: List<dev.sebastiano.spectre.cli.daemon.AccessibilityNode>,
)

/**
 * `--json` shape of one node. Fields after [bounds] were added in #576; they are appended so the
 * existing key order stays stable.
 */
@Serializable
private data class NodeJson(
    val key: String,
    val testTag: String?,
    val texts: List<String>,
    val editableText: String?,
    val role: String?,
    val contentDescription: String?,
    val isFocused: Boolean,
    val isVisible: Boolean,
    val bounds: RectJson,
    val isDisabled: Boolean,
    val isSelected: Boolean,
    val isClickable: Boolean,
    val toggleableState: String?,
    val progress: ProgressJson?,
    val parentKey: String?,
    val childKeys: List<String>,
    val boundsInWindow: RectJson?,
)

@Serializable
private data class ProgressJson(
    val current: Float,
    val min: Float,
    val max: Float,
    val steps: Int,
)

@Serializable
private data class WindowJson(
    val index: Int,
    val surfaceId: String,
    val title: String?,
    val isPopup: Boolean,
    val bounds: RectJson,
)

@Serializable private data class RectJson(val x: Int, val y: Int, val width: Int, val height: Int)

@Serializable
private data class AppWindowsJson(
    val version: Int = JSON_VERSION,
    val discovery: String,
    val windows: List<AppWindowJson>,
    val notes: List<String> = emptyList(),
)

@Serializable
private data class AppWindowJson(
    val index: Int,
    val providerKey: String? = null,
    val nativeId: String? = null,
    val title: String? = null,
    val outerFrame: RectJson? = null,
    val contentFrame: RectJson? = null,
    val scale: Double? = null,
    val display: String? = null,
    val boundsSpace: String? = null,
    val providerState: String? = null,
    val bindings: List<String> = emptyList(),
)

@Serializable
private data class PsJson(val version: Int = JSON_VERSION, val processes: List<PsProcessJson>)

@Serializable
private data class PsAppsJson(
    val version: Int = JSON_VERSION,
    val apps: List<DaemonAppSummary>,
    val discovery: AppWindowDiscovery,
    val notes: List<String>,
)

@Serializable private data class PsProcessJson(val pid: Long, val displayName: String)

private fun DaemonSessionJson(summary: DaemonSessionSummary): DaemonSessionJson =
    DaemonSessionJson(id = summary.sessionId, pid = summary.targetPid)

private fun humanSession(summary: DaemonSessionSummary): String = buildString {
    append("${summary.sessionId} (pid ${summary.targetPid})")
    summary.sessionInfo?.let { info ->
        append(
            ", driver=${info.driverKind}, lease=${info.inputLeasePolicy}, " +
                "core=${info.coreProvenance}@${info.coreVersion ?: "unversioned"}"
        )
        info.warnings.forEach { append("\nWarning: $it") }
    }
}

private fun PsProcessJson(summary: DaemonJvmProcessSummary): PsProcessJson =
    PsProcessJson(pid = summary.pid, displayName = summary.displayName)

private fun humanProcess(summary: DaemonJvmProcessSummary): String =
    "${summary.pid} ${summary.displayName}"

@OptIn(ExperimentalSpectreAgentApi::class)
private fun WindowJson(window: WindowSummaryDto): WindowJson =
    WindowJson(
        index = window.index,
        surfaceId = window.surfaceId,
        title = window.title,
        isPopup = window.isPopup,
        bounds =
            RectJson(window.bounds.x, window.bounds.y, window.bounds.width, window.bounds.height),
    )

@OptIn(ExperimentalSpectreAgentApi::class)
private fun NodeJson(node: NodeSnapshotDto): NodeJson =
    NodeJson(
        key = node.key,
        testTag = node.testTag,
        texts = node.texts,
        editableText = node.editableText,
        role = node.role,
        contentDescription = node.contentDescription,
        isFocused = node.isFocused,
        isVisible = node.isVisible,
        bounds = RectJson(node.bounds.x, node.bounds.y, node.bounds.width, node.bounds.height),
        isDisabled = node.isDisabled,
        isSelected = node.isSelected,
        isClickable = node.isClickable,
        toggleableState = node.toggleableState,
        progress = node.progress?.let { ProgressJson(it.current, it.min, it.max, it.steps) },
        parentKey = node.parentKey,
        childKeys = node.childKeys,
        boundsInWindow = node.boundsInWindow?.let { RectJson(it.x, it.y, it.width, it.height) },
    )

internal fun daemonRequest(
    socketPath: Path?,
    attachPreflight: (DaemonRequest) -> String? = ::attachStartupPreflight,
    warningSink: (String) -> Unit = {},
    retainDiagnostics: Boolean = false,
): (DaemonRequest) -> DaemonResponse = daemonRequest@{ request ->
    val resolvedSocketPath = socketPath ?: DaemonEndpoint.defaultSocketPath()
    if (
        socketPath == null &&
            DaemonProtocol.minimumDaemonVersion(request).minor < DaemonProtocol.CurrentVersion.minor
    ) {
        for (legacySocketPath in DaemonEndpoint.legacySocketPaths()) {
            if (!Files.exists(legacySocketPath)) continue
            try {
                return@daemonRequest DaemonClient(
                        legacySocketPath,
                        warningSink,
                        retainDiagnostics,
                    )
                    .use { client -> client.request(request) }
            } catch (_: IOException) {
                // A stale legacy socket must not prevent probing older endpoints or new
                // startup.
            }
        }
    }
    DaemonClient(resolvedSocketPath, warningSink, retainDiagnostics).use { client ->
        if (request == DaemonRequest.ListSessions) {
            try {
                client.requestIfPresent(request)
            } catch (_: NoSuchFileException) {
                DaemonResponse.Sessions(emptyList())
            }
        } else {
            daemonRequestWithLifecycle(client, resolvedSocketPath, request, attachPreflight)
        }
    }
}

private fun daemonRequestWithLifecycle(
    client: DaemonClient,
    socketPath: Path,
    request: DaemonRequest,
    attachPreflight: (DaemonRequest) -> String?,
): DaemonResponse {
    val launcher = DaemonProcessLauncher(socketPath)
    try {
        return client
            .requestOrStart(
                request = request,
                start = { launcher.start() },
                onAbsent = {
                    attachPreflight(request)?.let { message ->
                        DaemonResponse.Error(DaemonErrorCode.AttachFailed, message)
                    }
                },
            )
            .also { launcher.discardStartupError() }
    } catch (exception: IOException) {
        launcher.consumeStartupError()?.let { diagnostic ->
            throw IOException("Daemon startup failed: $diagnostic", exception)
        }
        throw exception
    }
}

private fun attachStartupPreflight(request: DaemonRequest): String? =
    if (request is DaemonRequest.Attach || request is DaemonRequest.ListJvmProcesses) {
        jdkPreflightError()
    } else {
        null
    }

private fun daemonShutdownRequest(socketPath: Path?): () -> DaemonResponse = daemonShutdownRequest@{
    val resolvedSocketPath = socketPath ?: DaemonEndpoint.defaultSocketPath()
    if (
        socketPath == null &&
            DaemonProtocol.minimumDaemonVersion(DaemonRequest.Shutdown).minor <
                DaemonProtocol.CurrentVersion.minor
    ) {
        for (legacySocketPath in DaemonEndpoint.legacySocketPaths()) {
            if (!Files.exists(legacySocketPath)) continue
            try {
                return@daemonShutdownRequest DaemonClient(legacySocketPath).use { client ->
                    client.request(DaemonRequest.Shutdown)
                }
            } catch (_: IOException) {
                // A stale legacy socket must not prevent probing another endpoint.
            }
        }
    }
    DaemonClient(resolvedSocketPath).use { client -> client.request(DaemonRequest.Shutdown) }
}

private const val EXIT_SUCCESS: Int = 0
private const val EXIT_OUTPUT_FAILURE: Int = 1
private const val EXIT_USAGE_FAILURE: Int = 2
private const val EXIT_ATTACH_FAILURE: Int = 3
private const val EXIT_TARGET_NOT_FOUND: Int = 4
private const val EXIT_DAEMON_FAILURE: Int = 5
internal const val JSON_VERSION: Int = 1
private const val JSON_FLAG: String = "--json"
private const val VERSION_COMMAND: String = "version"
private val VERSION_FLAGS: List<String> = listOf("--version", "-v")
private val HUMAN_VERSION: String
    get() = "spectre ${SpectreBuildMetadata.version}"
internal val CLI_JSON: Json = Json { encodeDefaults = true }

internal class CliOutputException(cause: IOException) : IOException(cause.message, cause)

internal class DaemonCommandException(response: DaemonResponse.Error) :
    IOException(response.message) {
    val code: DaemonErrorCode = response.code
}

private fun exitCodeFor(code: DaemonErrorCode): Int =
    when (code) {
        DaemonErrorCode.AttachFailed -> EXIT_ATTACH_FAILURE
        DaemonErrorCode.SessionNotFound -> EXIT_TARGET_NOT_FOUND
        DaemonErrorCode.ProtocolError,
        DaemonErrorCode.ShutdownInProgress,
        DaemonErrorCode.OperationFailed,
        DaemonErrorCode.HotReloadUnavailable,
        DaemonErrorCode.ReloadFailed,
        DaemonErrorCode.Timeout,
        DaemonErrorCode.UnsupportedForSession -> EXIT_DAEMON_FAILURE
    }
