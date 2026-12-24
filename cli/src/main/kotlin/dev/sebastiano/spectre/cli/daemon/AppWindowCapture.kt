package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.recording.LinuxNativeScreenshotter
import dev.sebastiano.spectre.recording.LinuxX11Recorder
import dev.sebastiano.spectre.recording.RecordingHandle
import dev.sebastiano.spectre.recording.RecordingOptions
import dev.sebastiano.spectre.recording.screencapturekit.ScreenCaptureKitRecorder
import dev.sebastiano.spectre.recording.screencapturekit.ScreenCaptureKitScreenshotter
import dev.sebastiano.spectre.recording.windows.WindowsGraphicsCaptureRecorder
import dev.sebastiano.spectre.recording.windows.WindowsWindowScreenshotter
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import javax.imageio.ImageIO

/** Stills and recordings of one window of [pid], selected by its native window id. */
internal class AppWindowCapture(private val pid: Long) {
    fun screenshot(nativeId: Long): ByteArray {
        val image =
            try {
                when {
                    isMacOs() -> ScreenCaptureKitScreenshotter().captureWindowById(nativeId, pid)
                    isWindows() -> WindowsWindowScreenshotter().captureWindowById(nativeId, pid)
                    else -> LinuxNativeScreenshotter().captureWindowByXid(nativeId)
                }
            } catch (exception: IllegalArgumentException) {
                // Thrown before any capture, for example on Wayland, which has no XID capture.
                throw AppSessionException(
                    AppSessionErrorCode.UnsupportedForBinding,
                    exception.message ?: "this window cannot be captured by its native id",
                    exception,
                )
            } catch (exception: IllegalStateException) {
                // The helper failed. The daemon reports an IOException as a failed operation.
                throw IOException(
                    exception.message ?: "the window could not be captured",
                    exception,
                )
            }
        return encodePng(image)
    }

    fun startRecording(nativeId: Long, destination: Path): RecordingHandle =
        when {
            isMacOs() ->
                ScreenCaptureKitRecorder()
                    .startWindowById(
                        nativeId,
                        pid,
                        destination,
                        RecordingOptions(),
                    )
            isWindows() ->
                WindowsGraphicsCaptureRecorder()
                    .startWindowById(
                        nativeId,
                        pid,
                        destination,
                        RecordingOptions(),
                    )
            else -> LinuxX11Recorder().startWindowByXid(nativeId, destination, RecordingOptions())
        }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun encodePng(image: BufferedImage): ByteArray {
        val bytes = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", bytes)) { "PNG encoder is unavailable" }
        return bytes.toByteArray()
    }

    private fun isMacOs(): Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)
}
