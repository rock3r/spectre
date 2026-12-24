package dev.sebastiano.spectre.recording.windows

import java.awt.Rectangle
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsGraphicsCaptureArgumentsTest {

    @Test
    fun `window arguments reject an invalid or combined window id`() {
        for ((id, title) in listOf(0L to null, 4711L to "Spectre")) {
            assertFailsWith<IllegalArgumentException> {
                WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Screenshot,
                    source = WindowsGraphicsCaptureSource.Window,
                    title = title,
                    windowId = id,
                    ownerPid = 9,
                    output = Path.of("out.png"),
                    fps = 30,
                    captureCursor = false,
                )
            }
        }
    }

    @Test
    fun `recording argv includes mode title owner pid cursor fps and output`() {
        val helper = Path.of("C:/tools/spectre-window-capture.exe")
        val output = Path.of("C:/tmp/out.mp4")

        val argv =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Recording,
                    source = WindowsGraphicsCaptureSource.Window,
                    title = "Spectre",
                    ownerPid = 4242,
                    output = output,
                    fps = 60,
                    captureCursor = false,
                )
                .toArgv(helper)

        assertEquals(
            listOf(
                helper.toString(),
                "--mode",
                "recording",
                "--source",
                "window",
                "--title",
                "Spectre",
                "--owner-pid",
                "4242",
                "--fps",
                "60",
                "--cursor",
                "false",
                "--output",
                output.toString(),
            ),
            argv,
        )
    }

    @Test
    fun `screenshot argv uses screenshot mode`() {
        val argv =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Screenshot,
                    source = WindowsGraphicsCaptureSource.Window,
                    title = "Spectre",
                    ownerPid = 4242,
                    output = Path.of("C:/tmp/out.png"),
                    fps = 30,
                    captureCursor = true,
                )
                .toArgv(Path.of("helper.exe"))

        assertEquals("screenshot", argv[argv.indexOf("--mode") + 1])
    }

    @Test
    fun `region recording argv includes source and rectangle`() {
        val helper = Path.of("C:/tools/spectre-window-capture.exe")
        val output = Path.of("C:/tmp/region.mp4")

        val argv =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Recording,
                    source = WindowsGraphicsCaptureSource.Region,
                    region = Rectangle(10, 20, 300, 200),
                    output = output,
                    fps = 24,
                    captureCursor = true,
                )
                .toArgv(helper)

        assertEquals(
            listOf(
                helper.toString(),
                "--mode",
                "recording",
                "--source",
                "region",
                "--x",
                "10",
                "--y",
                "20",
                "--width",
                "300",
                "--height",
                "200",
                "--fps",
                "24",
                "--cursor",
                "true",
                "--output",
                output.toString(),
            ),
            argv,
        )
    }

    @Test
    fun `window argv includes crop flags when crop is set`() {
        val helper = Path.of("helper.exe")
        val output = Path.of("out.mp4")
        val argv =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Recording,
                    source = WindowsGraphicsCaptureSource.Window,
                    title = "Spectre",
                    ownerPid = 9,
                    crop = Rectangle(8, 40, 640, 480),
                    output = output,
                    fps = 30,
                    captureCursor = true,
                )
                .toArgv(helper)
        assertEquals("8", argv[argv.indexOf("--crop-x") + 1])
        assertEquals("40", argv[argv.indexOf("--crop-y") + 1])
        assertEquals("640", argv[argv.indexOf("--crop-width") + 1])
        assertEquals("480", argv[argv.indexOf("--crop-height") + 1])
    }

    @Test
    fun `window argv selects an untitled window by its device-pixel frame`() {
        val argv =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Screenshot,
                    source = WindowsGraphicsCaptureSource.Window,
                    frame = Rectangle(-1280, 40, 450, 300),
                    ownerPid = 9,
                    output = Path.of("out.png"),
                    fps = 30,
                    captureCursor = false,
                )
                .toArgv(Path.of("helper.exe"))

        assertEquals("-1280", argv[argv.indexOf("--frame-x") + 1])
        assertEquals("40", argv[argv.indexOf("--frame-y") + 1])
        assertEquals("450", argv[argv.indexOf("--frame-width") + 1])
        assertEquals("300", argv[argv.indexOf("--frame-height") + 1])
        assertEquals("9", argv[argv.indexOf("--owner-pid") + 1])
        assertTrue("--title" !in argv, "a frame selector must not also send a title: $argv")
    }

    @Test
    fun `window arguments reject a title and a frame together`() {
        assertFailsWith<IllegalArgumentException> {
            WindowsGraphicsCaptureArguments(
                mode = WindowsGraphicsCaptureMode.Screenshot,
                source = WindowsGraphicsCaptureSource.Window,
                title = "Spectre",
                frame = Rectangle(0, 0, 300, 200),
                ownerPid = 9,
                output = Path.of("out.png"),
                fps = 30,
                captureCursor = false,
            )
        }
    }

    @Test
    fun `exit 7 explains that several windows share the frame`() {
        val message = messageForWindowsGraphicsCaptureHelperExit(7, listOf("helper.exe"))

        assertTrue(message.contains("more than one window"), message)
    }

    @Test
    fun `windows args file launch writes tokens and passes one response file`() {
        val helper = Path.of("C:/Program Files/spectre/spectre-window-capture.exe")
        val output =
            Path.of("C:/Users/Mattone User/AppData/Local/Temp/spectre-wgc-region-smoke.mp4")
        val logical =
            WindowsGraphicsCaptureArguments(
                    mode = WindowsGraphicsCaptureMode.Recording,
                    source = WindowsGraphicsCaptureSource.Region,
                    region = Rectangle(160, 160, 360, 180),
                    output = output,
                    fps = 30,
                    captureCursor = true,
                )
                .toArgv(helper)
        val argsFile = Path.of("/tmp/spectre-wgc-args.txt")
        val written = mutableListOf<List<String>>()

        val launch =
            windowsHelperProcessArgv(logical, useArgsFile = true) { tokens ->
                written += tokens
                argsFile
            }

        assertEquals(listOf(helper.toString(), "@${argsFile.toAbsolutePath()}"), launch)
        assertEquals(logical.drop(1), written.single())
        assertTrue(written.single().none { it == helper.toString() })
    }

    @Test
    fun `argument rejection names the launch command when it differs from the logical flags`() {
        val logical =
            listOf(
                "C:/Users/rock3r/AppData/Local/spectre/helpers/" +
                    "spectre-window-capture/abc/x64/spectre-window-capture.exe",
                "--mode",
                "recording",
                "--source",
                "region",
                "--cursor",
                "true",
            )
        val launch =
            listOf(logical.first(), "@C:/Users/rock3r/AppData/Local/Temp/spectre-wgc-args-1.txt")

        val message =
            messageForWindowsGraphicsCaptureHelperExit(
                exit = 2,
                argv = logical,
                launchArgv = launch,
            )

        assertTrue(message.contains("rejected its arguments"))
        assertTrue(message.contains("Launch: $launch"))
        assertTrue(message.contains("Logical argv: $logical"))
    }

    @Test
    fun `exit 5 names IInspectable marshalling instead of a missing runtime`() {
        val stderr =
            "System.PlatformNotSupportedException: Marshalling as IInspectable is not " +
                "supported in the .NET runtime."
        val message =
            messageForWindowsGraphicsCaptureHelperExit(
                exit = 5,
                argv = listOf("helper.exe", "--mode", "recording"),
                stderr = stderr,
            )

        assertTrue(message.contains("PlatformNotSupportedException"), message)
        assertTrue(message.contains("IInspectable"), message)
        assertTrue(!message.contains("Check that .NET 8 Desktop Runtime"), message)
    }

    @Test
    fun `exit 5 without a runtime-load error points at helper stderr`() {
        val message =
            messageForWindowsGraphicsCaptureHelperExit(
                exit = 5,
                argv = listOf("helper.exe"),
                stderr = "System.InvalidOperationException: Region does not intersect a monitor.",
            )

        assertTrue(message.contains("helper stderr"), message)
        assertTrue(!message.contains("Check that .NET 8 Desktop Runtime"), message)
    }

    @Test
    fun `exit 5 names the runtime when stderr says it failed to load`() {
        val message =
            messageForWindowsGraphicsCaptureHelperExit(
                exit = 5,
                argv = listOf("helper.exe"),
                stderr =
                    "You must install or update .NET to run this application.\n" +
                        "Framework: 'Microsoft.WindowsDesktop.App', version '8.0.0'",
            )

        assertTrue(message.contains(".NET 8 Desktop Runtime"), message)
        assertTrue(message.contains("Windows App Runtime 1.8"), message)
    }

    @Test
    fun `direct launch keeps the logical argv`() {
        val logical = listOf("helper.exe", "--mode", "recording", "--output", "out.mp4")
        assertEquals(
            logical,
            windowsHelperProcessArgv(logical, useArgsFile = false) { error("no args file") },
        )
    }

    @Test
    fun `arguments reject invalid values`() {
        assertFailsWith<IllegalArgumentException> {
            WindowsGraphicsCaptureArguments(
                mode = WindowsGraphicsCaptureMode.Recording,
                source = WindowsGraphicsCaptureSource.Window,
                title = "",
                ownerPid = 1,
                output = Path.of("out.mp4"),
                fps = 30,
                captureCursor = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WindowsGraphicsCaptureArguments(
                mode = WindowsGraphicsCaptureMode.Recording,
                source = WindowsGraphicsCaptureSource.Window,
                title = "Spectre",
                ownerPid = 0,
                output = Path.of("out.mp4"),
                fps = 30,
                captureCursor = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WindowsGraphicsCaptureArguments(
                mode = WindowsGraphicsCaptureMode.Recording,
                source = WindowsGraphicsCaptureSource.Window,
                title = "Spectre",
                ownerPid = 1,
                output = Path.of("out.mp4"),
                fps = 0,
                captureCursor = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WindowsGraphicsCaptureArguments(
                mode = WindowsGraphicsCaptureMode.Recording,
                source = WindowsGraphicsCaptureSource.Region,
                region = Rectangle(0, 0, 0, 100),
                output = Path.of("out.mp4"),
                fps = 30,
                captureCursor = true,
            )
        }
    }
}
