package dev.sebastiano.spectre.recording.screencapturekit

import java.awt.Rectangle
import java.nio.file.Path

/**
 * Strongly-typed inputs to the `spectre-screencapture` Swift helper.
 *
 * The helper's CLI contract lives at the top of
 * `recording/native/macos/Sources/SpectreScreenCaptureCore/SpectreScreenCapture.swift`. This data
 * class is the single place that translates JVM-side recording intent into the exact argv shape the
 * helper accepts. Keep it in lockstep with the Swift `Arguments.parse` body — adding a flag here
 * without updating the helper (or vice versa) will surface as `exit=2` on first use.
 *
 * Construction-time preconditions mirror the helper's own validation so callers see typed Kotlin
 * failures instead of opaque `exit=2` from the subprocess.
 */
internal data class HelperArguments(
    val mode: String = "recording",
    val source: HelperSource,
    val pid: Long? = null,
    val titleContains: String? = null,
    /** Exact CGWindowID selector (`--window-id`); exclusive with title and frame. */
    val windowId: Long? = null,
    /**
     * Untitled-window selector (`--frame`): the window's frame in global points, the same space as
     * AWT bounds. Only valid for [HelperSource.Window]; mutually exclusive with [titleContains].
     */
    val frame: Rectangle? = null,
    val region: Rectangle? = null,
    /**
     * Optional window-relative crop in AWT / SCK point space (top-left origin). Only valid for
     * [HelperSource.Window]. Fixed for the recording lifetime (#186).
     */
    val crop: Rectangle? = null,
    val displayIndex: Int = 0,
    /** Destination file. Stills mode writes pixels to stdout and takes no output. */
    val output: Path?,
    val fps: Int,
    val captureCursor: Boolean,
    val discoveryTimeoutMs: Int,
) {

    init {
        require(mode == "recording" || mode == "screenshot" || mode == STILLS_MODE) {
            "mode must be recording, screenshot, or stills (got $mode)"
        }
        require((mode == STILLS_MODE) == (output == null)) {
            "stills mode takes no output; recording and screenshot need one (mode $mode)"
        }
        require(mode != STILLS_MODE || source == HelperSource.Window) {
            "stills mode only supports window source"
        }
        when (source) {
            HelperSource.Window -> {
                requireNotNull(pid) { "pid is required for window capture" }
                val selectorCount =
                    listOf(titleContains != null, frame != null, windowId != null).count { it }
                require(selectorCount == 1) {
                    "exactly one of titleContains, frame or windowId is required"
                }
                windowId?.let { require(it > 0) { "windowId must be positive" } }
                if (frame != null) {
                    require(frame.width > 0 && frame.height > 0) {
                        "frame must have a positive size; got $frame"
                    }
                } else if (windowId == null) {
                    val discriminator =
                        requireNotNull(titleContains) {
                            "titleContains, frame or windowId is required for window capture"
                        }
                    require(discriminator.isNotBlank()) {
                        "titleContains must be a non-blank substring; the helper rejects empty discriminators"
                    }
                }
                crop?.let { validateCrop(it) }
            }
            HelperSource.Region -> {
                val captureRegion =
                    requireNotNull(region) { "region capture requires a non-empty region" }
                require(captureRegion.width > 0 && captureRegion.height > 0) {
                    "region capture requires a non-empty region; got $captureRegion"
                }
                require(captureRegion.x >= 0 && captureRegion.y >= 0) {
                    "region capture requires an origin within the selected display; got $captureRegion"
                }
                require(displayIndex >= 0) {
                    "displayIndex must be non-negative (got $displayIndex)"
                }
                require(crop == null) {
                    "crop is only valid for window source; region uses --region"
                }
                require(frame == null) { "frame is only valid for window source" }
            }
        }
        require(fps > 0) { "fps must be positive (got $fps)" }
        require(discoveryTimeoutMs >= 0) {
            "discoveryTimeoutMs must be non-negative (got $discoveryTimeoutMs)"
        }
    }

    /**
     * Build the full argv. The helper path is argv[0] (matches `ProcessBuilder` convention) and the
     * output path is the final entry — the latter is purely a defensive convention so that a
     * misformed argv never lets the helper interpret the output path as a flag value.
     */
    fun toArgv(helperPath: Path): List<String> = buildList {
        add(helperPath.toString())
        add("--mode")
        add(mode)
        add("--source")
        add(source.cliValue)
        when (source) {
            HelperSource.Window -> {
                add("--pid")
                add(pid.toString())
                when {
                    frame != null -> {
                        add("--frame")
                        add(listOf(frame.x, frame.y, frame.width, frame.height).joinToString(","))
                    }
                    windowId != null -> {
                        add("--window-id")
                        add(windowId.toString())
                    }
                    else -> {
                        add("--title-contains")
                        add(titleContains.orEmpty())
                    }
                }
                crop?.let { c ->
                    add("--crop")
                    add(listOf(c.x, c.y, c.width, c.height).joinToString(","))
                }
            }
            HelperSource.Region -> {
                val captureRegion = requireNotNull(region)
                add("--region")
                add(
                    listOf(
                            captureRegion.x,
                            captureRegion.y,
                            captureRegion.width,
                            captureRegion.height,
                        )
                        .joinToString(",")
                )
                add("--display-index")
                add(displayIndex.toString())
            }
        }
        add("--fps")
        add(fps.toString())
        add("--cursor")
        add(if (captureCursor) "true" else "false")
        if (output != null) {
            add("--file-type")
            add(fileTypeFor(output, mode).cliValue)
        }
        add("--discovery-timeout-ms")
        add(discoveryTimeoutMs.toString())
        if (output != null) {
            add("--output")
            add(output.toString())
        }
    }

    private enum class RecordingFileType(val cliValue: String) {
        Mov("mov"),
        Mp4("mp4"),
    }

    internal companion object {
        /** Keeps one stream on the window and answers stills on stdin (#605). */
        const val STILLS_MODE: String = "stills"

        private fun fileTypeFor(output: Path, mode: String): RecordingFileType =
            when (
                output.fileName
                    ?.toString()
                    ?.substringAfterLast('.', missingDelimiterValue = "")
                    ?.lowercase()
            ) {
                "mp4" -> RecordingFileType.Mp4
                "mov" -> RecordingFileType.Mov
                else -> {
                    require(mode != "recording") {
                        "ScreenCaptureKit recording output must use a .mp4 or .mov extension; " +
                            "got $output."
                    }
                    RecordingFileType.Mov
                }
            }

        private fun validateCrop(crop: Rectangle) {
            require(crop.x >= 0 && crop.y >= 0) { "crop origin must be non-negative; got $crop" }
            require(crop.width > 0 && crop.height > 0) {
                "crop dimensions must be positive; got $crop"
            }
        }
    }
}

internal enum class HelperSource(val cliValue: String) {
    Window("window"),
    Region("region"),
}
