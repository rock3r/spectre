using System.ComponentModel;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Graphics.Canvas;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using WinRT;

internal static class Program
{
    private const int ExitArgumentsRejected = 2;
    private const int ExitWindowNotFound = 3;
    private const int ExitCaptureUnsupported = 4;
    private const int ExitCaptureFailed = 5;
    private const int ExitWindowAmbiguous = 7;
    private static readonly TimeSpan FrameTimeout = TimeSpan.FromSeconds(5);

    // A window repaint reaches Windows Graphics Capture within one or two compositor frames. A
    // still waits this long for a frame newer than the request; an unchanged window sends none.
    private static readonly TimeSpan FreshFrameWait = TimeSpan.FromMilliseconds(50);

    /// <summary>
    /// Spectre writes and reads UTF-8, but .NET uses the console's code page. Setting
    /// Console.InputEncoding instead would change the code page of a console shared with the caller.
    /// </summary>
    private static void UseUtf8Streams()
    {
        var utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
        if (Console.IsInputRedirected) Console.SetIn(new StreamReader(Console.OpenStandardInput(), utf8));
        if (Console.IsOutputRedirected)
            Console.SetOut(new StreamWriter(Console.OpenStandardOutput(), utf8) { AutoFlush = true });
        if (Console.IsErrorRedirected)
            Console.SetError(new StreamWriter(Console.OpenStandardError(), utf8) { AutoFlush = true });
    }

    [STAThread]
    private static async Task<int> Main(string[] args)
    {
        UseUtf8Streams();
        EnsurePerMonitorDpiAwareness();
        if (args is ["accessibility-snapshot"])
        {
            return AccessibilitySnapshotProtocol.Run(new WindowsUiaTreeReader());
        }
        if (args is ["accessibility-session"])
        {
            return AccessibilitySessionProtocol.Run(new WindowsUiaTreeReader());
        }
        if (args is ["app-launcher"])
        {
            return AppLauncher.Run();
        }
        Options options;
        try
        {
            options = Options.Parse(Options.NormalizeIncomingArgs(args));
        }
        catch (ArgumentException e)
        {
            // CLI rejection only. WinRT E_INVALIDARG is also an ArgumentException
            // ("Value does not fall within the expected range.") and must not be reported as argv.
            Console.Error.WriteLine(e.Message);
            return ExitArgumentsRejected;
        }

        try
        {
            if (!GraphicsCaptureSession.IsSupported())
            {
                Console.Error.WriteLine("Windows Graphics Capture is not supported on this system.");
                return ExitCaptureUnsupported;
            }

            return options.Source switch
            {
                CaptureSource.Window => await RunWindowCaptureAsync(options),
                CaptureSource.Region => await RunRegionCaptureAsync(options),
                _ => ExitArgumentsRejected,
            };
        }
        catch (Exception e)
        {
            Console.Error.WriteLine(e);
            return ExitCaptureFailed;
        }
    }

    private static async Task<int> RunWindowCaptureAsync(Options options)
    {
        var ownerPid =
            options.OwnerPid ?? throw new ArgumentException("--owner-pid is required for window capture.");
        IntPtr hwnd;
        if (options.WindowId is { } windowId)
        {
            hwnd = unchecked((IntPtr)windowId);
            if (!IsWindow(hwnd))
            {
                Console.Error.WriteLine($"Window handle {windowId} is not a live window.");
                return ExitWindowNotFound;
            }
            GetWindowThreadProcessId(hwnd, out var windowOwner);
            if (windowOwner != (uint)ownerPid)
            {
                Console.Error.WriteLine(
                    $"Window handle {windowId} is not owned by pid {ownerPid}.");
                return ExitWindowNotFound;
            }
        }
        else if (options.Frame is { } frame)
        {
            var matches = FindWindowsByFrameAndOwnerPid(frame, ownerPid);
            var described =
                $"frame {frame.X},{frame.Y} {frame.Width}x{frame.Height} (device pixels) owned by pid {ownerPid}";
            if (matches.Count == 0)
            {
                Console.Error.WriteLine($"Could not find a visible top-level window with {described}.");
                return ExitWindowNotFound;
            }
            if (matches.Count > 1)
            {
                Console.Error.WriteLine(
                    $"{matches.Count} visible top-level windows match {described}; cannot select one of them.");
                return ExitWindowAmbiguous;
            }
            hwnd = matches[0].Handle;
        }
        else
        {
            var title = options.Title ?? throw new ArgumentException("--title is required for window capture.");
            var titleMatches = FindWindowsByTitleAndOwnerPid(title, ownerPid);
            if (titleMatches.Count > 1)
            {
                Console.Error.WriteLine($"{titleMatches.Count} visible top-level windows titled \"{title}\" owned by pid {ownerPid}; cannot select one.");
                return ExitWindowAmbiguous;
            }
            hwnd = titleMatches.Count == 1 ? titleMatches[0] : IntPtr.Zero;
            if (hwnd == IntPtr.Zero)
            {
                Console.Error.WriteLine(
                    $"Could not find a top-level window titled \"{title}\" owned by pid {ownerPid}.");
                return ExitWindowNotFound;
            }
        }

        return options.Mode switch
        {
            CaptureMode.Screenshot =>
                await CaptureScreenshotAsync(hwnd, options.Output, options.CaptureCursor, options.Crop),
            CaptureMode.Recording => await RecordWindowAsync(options, hwnd),
            CaptureMode.Stills => ServeStills(hwnd, options),
            _ => ExitArgumentsRejected,
        };
    }

    /// <summary>
    /// Keeps one capture session on <paramref name="hwnd" /> and answers each still request on
    /// stdin with the latest frame (#612). Starting the helper and a capture session costs a few
    /// hundred milliseconds; a still from an open session costs one frame copy.
    /// </summary>
    private static int ServeStills(IntPtr hwnd, Options options)
    {
        using var frameSource =
            WgcFrameSource.StartWindow(hwnd, options.CaptureCursor, padToEven: false, copyOnRequest: true);
        if (frameSource.Width <= 0 || frameSource.Height <= 0)
        {
            throw new InvalidOperationException(
                $"Window has invalid dimensions: {frameSource.Width}x{frameSource.Height}.");
        }

        using (var firstFrame = new CancellationTokenSource(FrameTimeout))
        {
            if (!frameSource.WaitForFirstFrame(firstFrame.Token))
            {
                throw new TimeoutException("Timed out waiting for a Windows Graphics Capture frame.");
            }
        }

        using var stdout = Console.OpenStandardOutput();
        WriteProtocolLine(stdout, StillsProtocol.Ready);
        while (true)
        {
            switch (StillsProtocol.ParseCommand(Console.In.ReadLine()))
            {
                case StillsCommand.Quit:
                    return 0;
                case StillsCommand.Unknown:
                    continue;
                case StillsCommand.Capture:
                    // Check the target after the fresh-frame wait: the frame that arrives during
                    // the wait may be the first one after a resize.
                    var bytes = frameSource.CopyFreshFrame(FreshFrameWait);
                    var stale =
                        StaleTargetReason(hwnd, options) ??
                        (bytes is null ? "the window size changed" : null);
                    if (stale is not null || bytes is null)
                    {
                        WriteProtocolLine(stdout, StillsProtocol.StaleHeader(stale ?? "no frame"));
                        continue;
                    }

                    WriteProtocolLine(stdout, StillsProtocol.FrameHeader(frameSource.Width, frameSource.Height));
                    stdout.Write(bytes);
                    stdout.Flush();
                    break;
            }
        }
    }

    private static void WriteProtocolLine(Stream stdout, string line)
    {
        var bytes = Encoding.ASCII.GetBytes(line + "\n");
        stdout.Write(bytes);
        stdout.Flush();
    }

    /// <summary>
    /// Why the open session no longer shows the window the JVM asked for, or null. The JVM keys a
    /// session by its selector, so the selector must still match the captured window.
    /// </summary>
    private static string? StaleTargetReason(IntPtr hwnd, Options options)
    {
        if (!IsWindow(hwnd))
        {
            return "the window was closed";
        }
        if (!IsWindowVisible(hwnd))
        {
            return "the window is no longer visible";
        }

        if (options.WindowId is { } windowId)
        {
            if (hwnd != unchecked((IntPtr)windowId)) return "the window handle changed";
            GetWindowThreadProcessId(hwnd, out var owner);
            if (owner != (uint)(options.OwnerPid ?? 0)) return "the window owner changed";
        }
        else if (options.Frame is { } frame)
        {
            // Same lookup as the first one, so a second window that now shares the frame makes
            // the selector ambiguous instead of silently keeping the first window.
            var matches = FindWindowsByFrameAndOwnerPid(frame, options.OwnerPid ?? 0);
            if (matches.Count != 1 || matches[0].Handle != hwnd)
            {
                return matches.Count > 1
                    ? "another window now has the same frame"
                    : "the window frame changed";
            }
        }
        else
        {
            var matches = FindWindowsByTitleAndOwnerPid(options.Title ?? string.Empty, options.OwnerPid ?? 0);
            if (matches.Count != 1 || matches[0] != hwnd)
            {
                return matches.Count > 1
                    ? "another window now has the same title"
                    : "the window title changed";
            }
        }

        return null;
    }

    private static async Task<int> RunRegionCaptureAsync(Options options)
    {
        if (options.Mode != CaptureMode.Recording)
        {
            Console.Error.WriteLine("Region capture only supports recording mode.");
            return ExitArgumentsRejected;
        }
        await RecordRegionAsync(options);
        return 0;
    }

    private static async Task<int> CaptureScreenshotAsync(
        IntPtr hwnd,
        string output,
        bool captureCursor,
        CaptureRect? crop)
    {
        // Same crop clamp as recording, but padToEven:false so PNGs keep true pixel size
        // (H.264 even-padding is recording-only).
        using var frameSource = WgcFrameSource.StartWindow(hwnd, captureCursor, crop, padToEven: false);
        if (frameSource.Width <= 0 || frameSource.Height <= 0)
        {
            throw new InvalidOperationException(
                $"Window has invalid dimensions: {frameSource.Width}x{frameSource.Height}.");
        }

        using var stop = new CancellationTokenSource(FrameTimeout);
        var bytes = frameSource.WaitForFrameBytes(stop.Token);
        if (bytes is null)
        {
            throw new TimeoutException("Timed out waiting for a Windows Graphics Capture frame.");
        }

        using var canvasDevice = new CanvasDevice();
        using var bitmap =
            CanvasBitmap.CreateFromBytes(
                canvasDevice,
                bytes,
                frameSource.Width,
                frameSource.Height,
                DirectXPixelFormat.B8G8R8A8UIntNormalized);
        await bitmap.SaveAsync(Path.GetFullPath(output), CanvasBitmapFileFormat.Png);
        return 0;
    }

    private static async Task<int> RecordWindowAsync(Options options, IntPtr hwnd)
    {
        using var frameSource = WgcFrameSource.StartWindow(hwnd, options.CaptureCursor, options.Crop);
        if (frameSource.Width <= 0 || frameSource.Height <= 0)
        {
            throw new InvalidOperationException(
                $"Window has invalid dimensions: {frameSource.Width}x{frameSource.Height}.");
        }

        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(options.Output)) ?? ".");
        var ownerPid = options.OwnerPid!.Value;
        using var owner = OpenProcess(Synchronize, false, checked((uint)ownerPid));
        // Open the original process handle before READY so PID reuse cannot revive this capture.
        if (owner.IsInvalid)
            throw new Win32Exception(Marshal.GetLastWin32Error(), $"Cannot monitor captured window owner {ownerPid}.");
        bool WindowClosed() => frameSource.CaptureItemClosed || WaitForSingleObject(owner, 0) != WaitTimeout ||
            !IsWindow(hwnd) || !TryGetWindowThreadProcessId(hwnd, out var pid) || pid != ownerPid;

        var destination = Path.GetFullPath(options.Output);
        var temporary = Path.Combine(Path.GetDirectoryName(destination)!, $".spectre-{Guid.NewGuid():N}.mp4");
        using var abort = new CancellationTokenSource();
        using var finished = new CancellationTokenSource();
        // Not disposed: the stdin reader can still cancel it after the recording has ended.
        var stop = CancellationTokenSource.CreateLinkedTokenSource(abort.Token);
        var monitor = WindowCloseMonitor.RunAsync(WindowClosed, abort, stop.Token, finished.Token);
        try
        {
            await RecordAsync(options with { Output = temporary }, frameSource, stop, abort.Token);
            if (abort.IsCancellationRequested)
                throw new InvalidOperationException("The captured window was closed.");
            File.Move(temporary, destination, overwrite: true);
        }
        catch (Exception error) when (abort.IsCancellationRequested || WindowClosed())
        {
            throw new InvalidOperationException($"The captured window owned by pid {ownerPid} was closed.", error);
        }
        catch (Exception error) when (options.Crop != null && error.HResult == unchecked((int)0xC00D6D60))
        {
            throw new InvalidOperationException(
                $"Media Foundation could not set a stream type for the {frameSource.Width}x{frameSource.Height} " +
                "H.264 window crop (MF_E_TRANSFORM_TYPE_NOT_SET, 0xC00D6D60). Try a larger crop.", error);
        }
        finally
        {
            finished.Cancel();
            try { await monitor; }
            finally { File.Delete(temporary); }
        }
        return 0;
    }

    private const uint Synchronize = 0x00100000;
    private const uint WaitTimeout = 258;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern Microsoft.Win32.SafeHandles.SafeProcessHandle OpenProcess(
        uint access, bool inheritHandle, uint processId);

    [DllImport("kernel32.dll")]
    private static extern uint WaitForSingleObject(Microsoft.Win32.SafeHandles.SafeProcessHandle handle, uint milliseconds);

    private static async Task RecordRegionAsync(Options options)
    {
        var region = options.Region ?? throw new ArgumentException("Region capture requires --x, --y, --width, and --height.");
        using var frameSource = WgcFrameSource.StartRegion(region, options.CaptureCursor);
        if (frameSource.Width <= 0 || frameSource.Height <= 0)
        {
            throw new InvalidOperationException(
                $"Region has invalid dimensions: {frameSource.Width}x{frameSource.Height}.");
        }

        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(options.Output)) ?? ".");
        await RecordAsync(options, frameSource, new CancellationTokenSource());
    }

    private static async Task RecordAsync(
        Options options, WgcFrameSource frameSource, CancellationTokenSource stopSignal, CancellationToken abort = default)
    {
        _ = Task.Run(() => WaitForStopCommand(stopSignal));
        try
        {
            await CompressedWindowRecorder.EncodeAsync(
                options.Output,
                options.Fps,
                frameSource,
                stopSignal.Token,
                () =>
                {
                    Console.Out.WriteLine("READY");
                    Console.Out.Flush();
                }, abort);
        }
        finally
        {
            CancelStopSignal(stopSignal);
        }
    }

    private static void WaitForStopCommand(CancellationTokenSource stopSignal)
    {
        try
        {
            while (Console.In.Read() is var read && read >= 0)
            {
                if (read == 'q')
                {
                    CancelStopSignal(stopSignal);
                    return;
                }
            }

            CancelStopSignal(stopSignal);
        }
        catch (IOException)
        {
            CancelStopSignal(stopSignal);
        }
        catch (ObjectDisposedException)
        {
            CancelStopSignal(stopSignal);
        }
    }

    private static void CancelStopSignal(CancellationTokenSource stopSignal)
    {
        try
        {
            stopSignal.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // The helper is already shutting down; there is nothing left to signal.
        }
    }

    private static int Even(int value) => value % 2 == 0 ? value : value + 1;

    private static void EnsurePerMonitorDpiAwareness()
    {
        // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2. EnumDisplayMonitors and DisplayArea then
        // match a per-monitor-aware JVM. Process awareness sticks after the first Win32 call,
        // so the thread context is set as well.
        const int PerMonitorAwareV2 = -4;
        var context = new IntPtr(PerMonitorAwareV2);
        if (!SetProcessDpiAwarenessContext(context))
        {
            Console.Error.WriteLine("Per-monitor DPI awareness was already set; setting the thread.");
        }

        SetThreadDpiAwarenessContext(context);
    }

    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr value);

    [DllImport("user32.dll")]
    private static extern IntPtr SetThreadDpiAwarenessContext(IntPtr value);

    private static IReadOnlyList<IntPtr> FindWindowsByTitleAndOwnerPid(string title, long ownerPid)
    {
        var matches = new List<IntPtr>();
        bool Callback(IntPtr hwnd, IntPtr data)
        {
            if (TryGetWindowThreadProcessId(hwnd, out var actualPid) &&
                actualPid == ownerPid &&
                IsWindowVisible(hwnd) &&
                GetWindowTitle(hwnd) == title)
            {
                matches.Add(hwnd);
            }
            return true;
        }
        if (!EnumWindows(Callback, IntPtr.Zero))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "EnumWindows failed.");
        }
        return matches;
    }

    private static IReadOnlyList<WindowFrameCandidate> FindWindowsByFrameAndOwnerPid(
        CaptureRect frame,
        long ownerPid)
    {
        var candidates = new List<WindowFrameCandidate>();
        bool Callback(IntPtr hwnd, IntPtr data)
        {
            if (TryGetWindowThreadProcessId(hwnd, out var actualPid) &&
                actualPid == ownerPid &&
                IsWindowVisible(hwnd) &&
                GetWindowRect(hwnd, out var rect))
            {
                candidates.Add(
                    new WindowFrameCandidate(
                        hwnd,
                        new CaptureRect(rect.Left, rect.Top, rect.Right - rect.Left, rect.Bottom - rect.Top)));
            }

            return true;
        }

        if (!EnumWindows(Callback, IntPtr.Zero))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "EnumWindows failed.");
        }

        return WindowFrameMatch.Matching(candidates, frame);
    }

    private static string GetWindowTitle(IntPtr hwnd)
    {
        var titleLength = GetWindowTextLength(hwnd);
        if (titleLength <= 0)
        {
            return string.Empty;
        }

        var title = new StringBuilder(titleLength + 1);
        var copied = GetWindowText(hwnd, title, title.Capacity);
        return copied <= 0 ? string.Empty : title.ToString();
    }

    private static bool TryGetWindowThreadProcessId(IntPtr hwnd, out long pid)
    {
        _ = GetWindowThreadProcessId(hwnd, out var processId);
        pid = processId;
        return processId != 0;
    }

    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr hwnd, StringBuilder text, int maxCount);

    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern int GetWindowTextLength(IntPtr hwnd);

    private delegate bool WindowEnumProc(IntPtr hwnd, IntPtr data);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumWindows(WindowEnumProc callback, IntPtr data);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint processId);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool IsWindow(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetWindowRect(IntPtr hwnd, out Rect rect);

    [StructLayout(LayoutKind.Sequential)]
    private readonly struct Rect
    {
        public Rect(int left, int top, int right, int bottom)
        {
            Left = left;
            Top = top;
            Right = right;
            Bottom = bottom;
        }

        public readonly int Left;
        public readonly int Top;
        public readonly int Right;
        public readonly int Bottom;
    }

    private readonly record struct EnumeratedMonitor(IntPtr Handle, MonitorRect Bounds);

    private readonly record struct PlacedMonitor(IntPtr Monitor, CaptureRect Crop);

    private delegate bool MonitorEnumProc(
        IntPtr monitor,
        IntPtr hdcMonitor,
        ref Rect monitorBounds,
        IntPtr data);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumDisplayMonitors(
        IntPtr hdc,
        IntPtr clipRect,
        MonitorEnumProc callback,
        IntPtr data);

    private sealed class WgcFrameSource : IRecordingFrameSource, IDisposable
    {
        private readonly CanvasDevice canvasDevice;
        private readonly GraphicsCaptureItem item;
        private readonly Direct3D11CaptureFramePool framePool;
        private readonly GraphicsCaptureSession session;
        private readonly CaptureRect crop;
        private readonly AutoResetEvent frameAvailable = new(false);
        private readonly object frameLock = new();
        private readonly bool copyOnRequest;
        private byte[]? latestFrame;
        // copyOnRequest only: the newest frame, held until a newer one arrives. Its pixels are
        // copied when a still is requested, not on every arrival.
        private Direct3D11CaptureFrame? heldFrame;
        private long frameCount;
        private bool disposed;
        private volatile bool captureItemClosed;
        public bool CaptureItemClosed => captureItemClosed;
        private SizeInt32 poolSize;
        private readonly bool fitWholeWindow;

        private WgcFrameSource(
            CanvasDevice canvasDevice,
            GraphicsCaptureItem item,
            Direct3D11CaptureFramePool framePool,
            GraphicsCaptureSession session,
            CaptureRect crop,
            (int Width, int Height) outputSize,
            bool copyOnRequest,
            SizeInt32 initialPoolSize,
            bool fitWholeWindow)
        {
            this.fitWholeWindow = fitWholeWindow;
            this.canvasDevice = canvasDevice;
            this.item = item;
            this.framePool = framePool;
            this.session = session;
            this.crop = crop;
            this.copyOnRequest = copyOnRequest;
            Width = outputSize.Width;
            Height = outputSize.Height;
            poolSize = initialPoolSize;
            item.Closed += OnCaptureItemClosed;
        }

        public int Width { get; }

        public int Height { get; }

        public static WgcFrameSource StartWindow(
            IntPtr hwnd,
            bool captureCursor,
            CaptureRect? cropInWindow = null,
            bool padToEven = true,
            bool copyOnRequest = false)
        {
            var canvasDevice = new CanvasDevice();
            var item = GraphicsCaptureItemInterop.CreateForWindow(hwnd);
            var full = new CaptureRect(0, 0, item.Size.Width, item.Size.Height);
            var crop = cropInWindow is null ? full : ClampCropToItem(cropInWindow, full);
            // Recording needs even dimensions for H.264; screenshots keep exact crop size.
            var outputSize =
                padToEven
                    ? (Even(crop.Width), Even(crop.Height))
                    : (crop.Width, crop.Height);
            return Start(canvasDevice, item, captureCursor, crop, outputSize, copyOnRequest,
                fitWholeWindow: cropInWindow is null && padToEven);
        }

        private static CaptureRect ClampCropToItem(CaptureRect crop, CaptureRect itemBounds)
        {
            if (crop.Width <= 0 || crop.Height <= 0 || itemBounds.Width <= 0 || itemBounds.Height <= 0)
            {
                throw new ArgumentException("Window crop and capture item must have positive dimensions.");
            }

            long right = (long)crop.X + crop.Width;
            long bottom = (long)crop.Y + crop.Height;
            long overflow = Math.Max(
                Math.Max(Math.Max(-(long)crop.X, -(long)crop.Y), right - itemBounds.Width),
                bottom - itemBounds.Height);
            if (overflow > 1)
            {
                throw new ArgumentException(
                    $"Window crop {crop.X},{crop.Y} {crop.Width}x{crop.Height} is not fully inside " +
                    $"capture item 0,0 {itemBounds.Width}x{itemBounds.Height}; overflow={overflow}px.");
            }

            int x = Math.Max(crop.X, 0);
            int y = Math.Max(crop.Y, 0);
            long clippedRight = Math.Min(right, itemBounds.Width);
            long clippedBottom = Math.Min(bottom, itemBounds.Height);
            if (clippedRight <= x || clippedBottom <= y)
            {
                throw new ArgumentException(
                    $"Window crop {crop.X},{crop.Y} {crop.Width}x{crop.Height} has an empty intersection " +
                    $"with capture item {itemBounds.Width}x{itemBounds.Height}.");
            }

            return new CaptureRect(
                x, y, checked((int)(clippedRight - x)), checked((int)(clippedBottom - y)));
        }

        public static WgcFrameSource StartRegion(CaptureRect region, bool captureCursor)
        {
            try
            {
                return StartMonitorRegion(region, captureCursor);
            }
            catch (InvalidOperationException monitorFailure)
            {
                throw new InvalidOperationException(
                    "Screen-region capture failed. DisplayId and CreateForMonitor did not produce a " +
                    "monitor item, and region capture does not fall back to window capture. " +
                    monitorFailure.Message,
                    monitorFailure);
            }
        }

        private static WgcFrameSource StartMonitorRegion(CaptureRect region, bool captureCursor)
        {
            var placed = FindPlacedRegion(region);
            if (placed is null)
            {
                throw new InvalidOperationException(
                    $"Region {region.X},{region.Y} {region.Width}x{region.Height} does not intersect a monitor.");
            }

            var topology = ResolveMonitorTopology(region, placed.Value.Monitor);
            Console.Error.WriteLine(
                $"region {region.X},{region.Y} {region.Width}x{region.Height} " +
                $"displayArea=0x{topology.DisplayAreaId:X} " +
                $"monitorApi=0x{topology.MonitorApiId:X} " +
                $"hmonFromDisplay=0x{topology.MonitorFromDisplay.ToInt64():X} " +
                $"enumerated=0x{placed.Value.Monitor.ToInt64():X}");

            var failures = new List<string>();
            var displayIds = MonitorCaptureSelection.DisplayIds(
                topology.DisplayAreaId,
                topology.MonitorApiId,
                placed.Value.Monitor,
                topology.MonitorFromDisplay);
            var missingDisplayId = MonitorCaptureSelection.MissingDisplayIdDiagnostic(
                topology.DisplayAreaId,
                topology.MonitorApiId,
                placed.Value.Monitor,
                topology.MonitorFromDisplay);
            if (missingDisplayId is not null)
            {
                Console.Error.WriteLine(missingDisplayId);
                failures.Add(missingDisplayId);
            }

            foreach (var displayId in displayIds)
            {
                var item = GraphicsCaptureItemInterop.TryCreateFromDisplayId(displayId, out var failure);
                if (item is null)
                {
                    failures.Add(failure);
                    continue;
                }

                var crop = placed.Value.Crop;
                if (displayId == topology.DisplayAreaId && topology.DisplayCrop is CaptureRect fromDisplay)
                {
                    crop = fromDisplay;
                }

                return StartOnItem(
                    item,
                    region,
                    crop,
                    topology.MonitorFromDisplay != IntPtr.Zero
                        ? topology.MonitorFromDisplay
                        : placed.Value.Monitor,
                    displayId,
                    captureCursor);
            }

            foreach (var handle in MonitorCaptureSelection.MonitorHandles(
                         topology.MonitorFromDisplay,
                         placed.Value.Monitor))
            {
                var item = GraphicsCaptureItemInterop.TryCreateForMonitorHandle(handle, out var failure);
                if (item is null)
                {
                    failures.Add(failure);
                    continue;
                }

                var crop = placed.Value.Crop;
                if (handle == topology.MonitorFromDisplay && topology.DisplayCrop is CaptureRect fromDisplay)
                {
                    crop = fromDisplay;
                }

                return StartOnItem(item, region, crop, handle, topology.DisplayAreaId, captureCursor);
            }

            if (failures.Count == 0)
            {
                failures.Add("no DisplayId or HMONITOR was available");
            }

            throw new InvalidOperationException(
                "Windows Graphics Capture rejected every monitor candidate (" +
                string.Join("; ", failures) +
                ").");
        }

        private readonly record struct MonitorTopology(
            ulong DisplayAreaId,
            ulong MonitorApiId,
            IntPtr MonitorFromDisplay,
            CaptureRect? DisplayCrop);

        private static bool dispatcherQueueReady;

        private static void EnsureDispatcherQueue()
        {
            if (dispatcherQueueReady)
            {
                return;
            }

            dispatcherQueueReady = true;
            try
            {
                _ = Microsoft.UI.Dispatching.DispatcherQueueController.CreateOnCurrentThread();
            }
            catch (Exception e)
            {
                Console.Error.WriteLine(
                    $"DispatcherQueue was not created ({e.GetType().Name}: {e.Message}).");
            }
        }

        private static MonitorTopology ResolveMonitorTopology(CaptureRect region, IntPtr enumerated)
        {
            ulong displayAreaId = 0;
            IntPtr monitorFromDisplay = IntPtr.Zero;
            CaptureRect? displayCrop = null;
            EnsureDispatcherQueue();
            try
            {
                var area = Microsoft.UI.Windowing.DisplayArea.GetFromRect(
                    new RectInt32
                    {
                        X = region.X,
                        Y = region.Y,
                        Width = region.Width,
                        Height = region.Height,
                    },
                    Microsoft.UI.Windowing.DisplayAreaFallback.None);
                if (area is null)
                {
                    Console.Error.WriteLine("DisplayArea.GetFromRect returned no display.");
                }
                else
                {
                    displayAreaId = area.DisplayId.Value;
                    var bounds = area.OuterBounds;
                    var monitor = new MonitorRect(
                        bounds.X,
                        bounds.Y,
                        bounds.X + bounds.Width,
                        bounds.Y + bounds.Height);
                    displayCrop = RegionPlacement.Choose(new[] { monitor }, region)?.Crop;
                    try
                    {
                        monitorFromDisplay =
                            Microsoft.UI.Win32Interop.GetMonitorFromDisplayId(area.DisplayId);
                    }
                    catch (Exception e)
                    {
                        Console.Error.WriteLine(
                            $"GetMonitorFromDisplayId failed ({e.GetType().Name}: {e.Message}).");
                    }
                }
            }
            catch (Exception e)
            {
                Console.Error.WriteLine(
                    $"DisplayArea.GetFromRect failed ({e.GetType().Name}: {e.Message}).");
            }

            var monitorApiId = 0UL;
            if (enumerated != IntPtr.Zero)
            {
                try
                {
                    monitorApiId = Microsoft.UI.Win32Interop.GetDisplayIdFromMonitor(enumerated).Value;
                }
                catch (Exception e)
                {
                    Console.Error.WriteLine(
                        $"GetDisplayIdFromMonitor failed ({e.GetType().Name}: {e.Message}).");
                }
            }

            return new MonitorTopology(displayAreaId, monitorApiId, monitorFromDisplay, displayCrop);
        }

        private static WgcFrameSource StartOnItem(
            GraphicsCaptureItem item,
            CaptureRect region,
            CaptureRect crop,
            IntPtr monitor,
            ulong displayId,
            bool captureCursor)
        {
            var canvasDevice = new CanvasDevice();
            var clamped = ClampCropToItemSize(crop, item.Size.Width, item.Size.Height);
            Console.Error.WriteLine(
                $"region {region.X},{region.Y} {region.Width}x{region.Height} " +
                $"monitor=0x{monitor.ToInt64():X} displayId=0x{displayId:X} " +
                $"crop={clamped.X},{clamped.Y} {clamped.Width}x{clamped.Height} " +
                $"item={item.Size.Width}x{item.Size.Height} cursor={captureCursor}");
            return Start(
                canvasDevice,
                item,
                captureCursor,
                clamped,
                (Even(clamped.Width), Even(clamped.Height)));
        }

        private static WgcFrameSource Start(
            CanvasDevice canvasDevice,
            GraphicsCaptureItem item,
            bool captureCursor,
            CaptureRect crop,
            (int Width, int Height) outputSize,
            bool copyOnRequest = false,
            bool fitWholeWindow = false)
        {
            var initialSize = item.Size;
            if (initialSize.Width <= 0 || initialSize.Height <= 0)
            {
                throw new InvalidOperationException(
                    $"Capture item has invalid size {item.Size.Width}x{item.Size.Height}.");
            }

            var framePool =
                Direct3D11CaptureFramePool.CreateFreeThreaded(
                    canvasDevice,
                    DirectXPixelFormat.B8G8R8A8UIntNormalized,
                    numberOfBuffers: 2,
                    initialSize);
            var session = framePool.CreateCaptureSession(item);
            TrySetCursorCapture(session, captureCursor);
            try
            {
                TryDisableCaptureBorder(session);
            }
            catch (Exception e) when (e is ArgumentException or COMException or Win32Exception)
            {
                Console.Error.WriteLine($"Could not disable the capture border: {e.Message}");
            }
            var source =
                new WgcFrameSource(canvasDevice, item, framePool, session, crop, outputSize, copyOnRequest, initialSize, fitWholeWindow);
            framePool.FrameArrived += source.OnFrameArrived;
            session.StartCapture();
            return source;
        }

        public byte[]? WaitForFrameBytes(CancellationToken stopToken)
        {
            while (!stopToken.IsCancellationRequested)
            {
                if (captureItemClosed)
                {
                    throw new InvalidOperationException("The captured window was closed.");
                }
                bool hasFrame;
                try
                {
                    hasFrame = frameAvailable.WaitOne(TimeSpan.FromMilliseconds(500));
                }
                catch (ObjectDisposedException)
                {
                    return null;
                }

                if (hasFrame)
                {
                    lock (frameLock)
                    {
                        if (captureItemClosed)
                        {
                            throw new InvalidOperationException("The captured window was closed.");
                        }
                        return latestFrame?.ToArray();
                    }
                }
            }

            return null;
        }

        /// <summary>
        /// The most recent frame, or null before the first one arrives. Frame arrays are never
        /// changed after they are published, so callers may keep the reference.
        /// </summary>
        public byte[]? LatestFrameBytes()
        {
            lock (frameLock)
            {
                if (captureItemClosed)
                {
                    throw new InvalidOperationException("The captured window was closed.");
                }
                return latestFrame;
            }
        }

        public bool WaitForFirstFrame(CancellationToken stopToken)
        {
            while (!stopToken.IsCancellationRequested)
            {
                lock (frameLock)
                {
                    if (frameCount > 0)
                    {
                        return true;
                    }
                }

                try
                {
                    frameAvailable.WaitOne(TimeSpan.FromMilliseconds(50));
                }
                catch (ObjectDisposedException)
                {
                    return false;
                }
            }

            return false;
        }

        /// <summary>
        /// Waits up to <paramref name="wait" /> for a frame newer than this call, then copies the
        /// newest frame. An unchanged window delivers no new frame, so its held frame is current.
        /// Returns null when the newest frame no longer has the session's size: the window was
        /// resized, and a still cropped or padded to the old size would be wrong.
        /// </summary>
        public byte[]? CopyFreshFrame(TimeSpan wait)
        {
            lock (frameLock)
            {
                var requestedAt = frameCount;
                var deadline = DateTime.UtcNow + wait;
                while (frameCount == requestedAt)
                {
                    var remaining = deadline - DateTime.UtcNow;
                    if (remaining <= TimeSpan.Zero)
                    {
                        break;
                    }

                    Monitor.Wait(frameLock, remaining);
                }

                var frame = heldFrame ?? throw new InvalidOperationException("No frame has arrived yet.");
                if (frame.ContentSize.Width != Width || frame.ContentSize.Height != Height)
                {
                    return null;
                }

                using var bitmap = CanvasBitmap.CreateFromDirect3D11Surface(canvasDevice, frame.Surface);
                return CopyFrameBytes(bitmap, frame.ContentSize, crop, Width, Height);
            }
        }

        public void Dispose()
        {
            if (disposed)
            {
                return;
            }

            disposed = true;
            lock (frameLock)
            {
                heldFrame?.Dispose();
                heldFrame = null;
                framePool.FrameArrived -= OnFrameArrived;
                item.Closed -= OnCaptureItemClosed;
                session.Dispose();
                framePool.Dispose();
                canvasDevice.Dispose();
            }

            frameAvailable.Dispose();
        }

        private void OnCaptureItemClosed(GraphicsCaptureItem sender, object args)
        {
            lock (frameLock)
            {
                if (disposed) return;
                captureItemClosed = true;
                Monitor.PulseAll(frameLock);
                frameAvailable.Set();
            }
        }

        private void OnFrameArrived(Direct3D11CaptureFramePool sender, object args)
        {
            lock (frameLock)
            {
                if (disposed)
                {
                    return;
                }

                if (copyOnRequest)
                {
                    var next = sender.TryGetNextFrame();
                    if (next is null)
                    {
                        return;
                    }

                    heldFrame?.Dispose();
                    heldFrame = next;
                    frameCount += 1;
                    Monitor.PulseAll(frameLock);
                    frameAvailable.Set();
                    return;
                }

                SizeInt32 size;
                using (var frame = sender.TryGetNextFrame())
                {
                    if (frame is null) return;
                    size = frame.ContentSize;
                    if (size.Width <= 0 || size.Height <= 0) return;
                    if (size.Width == poolSize.Width && size.Height == poolSize.Height)
                    {
                        using var bitmap = CanvasBitmap.CreateFromDirect3D11Surface(canvasDevice, frame.Surface);
                        latestFrame = fitWholeWindow && (size.Width != crop.Width || size.Height != crop.Height)
                            ? FitResizedWindow(bitmap, size)
                            : CopyFrameBytes(bitmap, size, crop, Width, Height);
                        frameAvailable.Set();
                        return;
                    }
                }

                // Recreate only after releasing the old frame. The next frame covers the new surface.
                framePool.Recreate(canvasDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 2, size);
                poolSize = size;
            }
        }

        private byte[] FitResizedWindow(CanvasBitmap bitmap, SizeInt32 size)
        {
            // Preserve the initial video dimensions and fit the entire new window inside them.
            using var target = new CanvasRenderTarget(canvasDevice, Width, Height, 96);
            using (var drawing = target.CreateDrawingSession())
            {
                drawing.Clear(Windows.UI.Color.FromArgb(255, 0, 0, 0));
                var scale = Math.Min((double)Width / size.Width, (double)Height / size.Height);
                var width = scale * size.Width;
                var height = scale * size.Height;
                drawing.DrawImage(bitmap,
                    new Windows.Foundation.Rect((Width - width) / 2, (Height - height) / 2, width, height),
                    new Windows.Foundation.Rect(0, 0, size.Width, size.Height));
            }

            return target.GetPixelBytes();
        }

        private static byte[] CopyFrameBytes(
            CanvasBitmap bitmap,
            SizeInt32 contentSize,
            CaptureRect crop,
            int outputWidth,
            int outputHeight)
        {
            var sourceBytes = bitmap.GetPixelBytes();
            var bitmapWidth = (int)bitmap.SizeInPixels.Width;
            var bitmapHeight = (int)bitmap.SizeInPixels.Height;
            var sourceWidth =
                Math.Min(crop.Width, Math.Min(contentSize.Width, bitmapWidth) - crop.X);
            var sourceHeight =
                Math.Min(crop.Height, Math.Min(contentSize.Height, bitmapHeight) - crop.Y);
            if (sourceWidth <= 0 || sourceHeight <= 0)
            {
                return new byte[outputWidth * outputHeight * 4];
            }

            var output = new byte[outputWidth * outputHeight * 4];
            var sourceStride = bitmapWidth * 4;
            var outputStride = outputWidth * 4;
            var copyBytesPerRow = sourceWidth * 4;
            for (var y = 0; y < sourceHeight; y++)
            {
                var destinationRow = y * outputStride;
                Buffer.BlockCopy(
                    sourceBytes,
                    (crop.Y + y) * sourceStride + crop.X * 4,
                    output,
                    destinationRow,
                    copyBytesPerRow);
            }

            // Keep the encoded dimensions fixed and pad uncovered pixels after a resize.
            return output;
        }

        public static void TryDisableCaptureBorder(GraphicsCaptureSession session)
        {
            if (!Windows.Foundation.Metadata.ApiInformation.IsPropertyPresent(
                    "Windows.Graphics.Capture.GraphicsCaptureSession",
                    "IsBorderRequired"))
            {
                return;
            }

            var sessionAbi = MarshalInspectable<GraphicsCaptureSession>.FromManaged(
                session,
                unwrapObject: true);
            try
            {
                var session3Guid = IGraphicsCaptureSession3Guid;
                var hr = Marshal.QueryInterface(
                    sessionAbi,
                    ref session3Guid,
                    out var session3);
                if (hr < 0)
                {
                    Marshal.ThrowExceptionForHR(hr);
                }

                try
                {
                    hr = SetIsBorderRequired(session3, required: false);
                    if (hr < 0)
                    {
                        Marshal.ThrowExceptionForHR(hr);
                    }
                }
                finally
                {
                    Marshal.Release(session3);
                }
            }
            finally
            {
                MarshalInspectable<GraphicsCaptureSession>.DisposeAbi(sessionAbi);
            }
        }

        private static PlacedMonitor? FindPlacedRegion(CaptureRect region)
        {
            var monitors = new List<EnumeratedMonitor>();
            bool Callback(IntPtr monitor, IntPtr hdcMonitor, ref Rect bounds, IntPtr data)
            {
                monitors.Add(
                    new EnumeratedMonitor(
                        monitor,
                        new MonitorRect(bounds.Left, bounds.Top, bounds.Right, bounds.Bottom)));
                return true;
            }

            if (!EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, Callback, IntPtr.Zero) && monitors.Count == 0)
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "EnumDisplayMonitors failed.");
            }

            var placed = RegionPlacement.Choose(monitors.ConvertAll(static monitor => monitor.Bounds), region);
            if (placed is null)
            {
                return null;
            }

            var match = monitors.Find(monitor => monitor.Bounds == placed.Value.Monitor);
            return new PlacedMonitor(match.Handle, placed.Value.Crop);
        }

        private static CaptureRect ClampCropToItemSize(CaptureRect crop, int itemWidth, int itemHeight)
        {
            if (itemWidth <= 0 || itemHeight <= 0 || crop.Width <= 0 || crop.Height <= 0)
            {
                throw new InvalidOperationException("Region crop and capture item must have positive dimensions.");
            }

            long right = (long)crop.X + crop.Width;
            long bottom = (long)crop.Y + crop.Height;
            long overflow = Math.Max(
                Math.Max(Math.Max(-(long)crop.X, -(long)crop.Y), right - itemWidth),
                bottom - itemHeight);
            if (overflow > 1)
            {
                throw new InvalidOperationException(
                    $"Region crop {crop.X},{crop.Y} {crop.Width}x{crop.Height} is not fully inside " +
                    $"capture item 0,0 {itemWidth}x{itemHeight}; overflow={overflow}px.");
            }

            int x = Math.Max(crop.X, 0);
            int y = Math.Max(crop.Y, 0);
            long clippedRight = Math.Min(right, itemWidth);
            long clippedBottom = Math.Min(bottom, itemHeight);
            if (clippedRight <= x || clippedBottom <= y)
            {
                throw new InvalidOperationException(
                    $"Region crop {crop.X},{crop.Y} {crop.Width}x{crop.Height} has an empty intersection " +
                    $"with capture item {itemWidth}x{itemHeight}.");
            }

            int width = checked((int)(clippedRight - x));
            int height = checked((int)(clippedBottom - y));
            if (x != crop.X || y != crop.Y || width != crop.Width || height != crop.Height)
            {
                Console.Error.WriteLine(
                    $"clamped crop {crop.X},{crop.Y} {crop.Width}x{crop.Height} to {x},{y} {width}x{height} " +
                    $"for item {itemWidth}x{itemHeight}");
            }
            return new CaptureRect(x, y, width, height);
        }

        private static void TrySetCursorCapture(GraphicsCaptureSession session, bool captureCursor)
        {
            if (!Windows.Foundation.Metadata.ApiInformation.IsPropertyPresent(
                    "Windows.Graphics.Capture.GraphicsCaptureSession",
                    "IsCursorCaptureEnabled"))
            {
                if (!captureCursor)
                {
                    throw new PlatformNotSupportedException(
                        "This Windows build cannot disable cursor capture as requested.");
                }
                return;
            }

            try
            {
                session.IsCursorCaptureEnabled = captureCursor;
            }
            catch (ArgumentException e)
            {
                if (!captureCursor)
                {
                    throw new InvalidOperationException(
                        "Windows rejected the request to disable cursor capture.", e);
                }
                Console.Error.WriteLine($"IsCursorCaptureEnabled=true was rejected: {e.Message}");
            }
        }
    }

    private static int SetIsBorderRequired(IntPtr session3, bool required)
    {
        var vtable = Marshal.ReadIntPtr(session3);
        var setIsBorderRequiredPointer = Marshal.ReadIntPtr(vtable, IntPtr.Size * 7);
        var setIsBorderRequired =
            Marshal.GetDelegateForFunctionPointer<SetIsBorderRequiredDelegate>(
                setIsBorderRequiredPointer);
        return setIsBorderRequired(session3, required);
    }

    private static class GraphicsCaptureItemInterop
    {
        private static readonly Guid GraphicsCaptureItemGuid =
            new("79C3F95B-31F7-4EC2-A464-632EF5D30760");

        public static GraphicsCaptureItem CreateForWindow(IntPtr hwnd)
        {
            var interop = GraphicsCaptureItem.As<IGraphicsCaptureItemInterop>();
            var item = interop.CreateForWindow(hwnd, GraphicsCaptureItemGuid);
            return MarshalInterface<GraphicsCaptureItem>.FromAbi(item);
        }

        public static GraphicsCaptureItem? TryCreateFromDisplayId(ulong displayId, out string failure)
        {
            if (!Windows.Foundation.Metadata.ApiInformation.IsApiContractPresent(
                    "Windows.Foundation.UniversalApiContract",
                    12))
            {
                failure = "DisplayId capture is unavailable.";
                Console.Error.WriteLine(failure);
                return null;
            }

            return CreateItemForDisplayId(displayId, out failure);
        }

        public static GraphicsCaptureItem? TryCreateForMonitorHandle(IntPtr monitor, out string failure) =>
            CreateForMonitorHandle(monitor, out failure);

        // IGraphicsCaptureItemStatics2.TryCreateFromDisplayId. IUnknown (3) + IInspectable (3)
        // + TryCreateFromWindowId = slot 7. CsWinRT GraphicsCaptureItem.As<IInspectable>() throws
        // PlatformNotSupportedException ("Marshalling as IInspectable is not supported"), so this
        // calls the slot on the RoGetActivationFactory pointer instead.
        private const int TryCreateFromDisplayIdVtableSlot = 7;

        // IGraphicsCaptureItemInterop is IUnknown, not IInspectable: CreateForWindow is slot 3
        // and CreateForMonitor is slot 4. GraphicsCaptureItem.As<IGraphicsCaptureItemInterop>()
        // is the cast that turned a real HMONITOR into E_INVALIDARG on Mattone.
        private const int CreateForMonitorVtableSlot = 4;

        private static readonly Guid IGraphicsCaptureItemStatics2Guid =
            new("3b92acc9-e584-5862-bf5c-9c316c6d2dbb");

        private static readonly Guid IGraphicsCaptureItemInteropGuid =
            new("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356");

        private static unsafe GraphicsCaptureItem? CreateItemForDisplayId(ulong displayId, out string failure)
        {
            failure = $"TryCreateFromDisplayId(0x{displayId:X}) was not called.";
            var className = "Windows.Graphics.Capture.GraphicsCaptureItem";
            var hrString = WindowsCreateString(className, className.Length, out var classNamePtr);
            if (hrString < 0)
            {
                failure = $"WindowsCreateString failed hr=0x{hrString:X8}.";
                Console.Error.WriteLine(failure);
                return null;
            }

            try
            {
                var iid = IGraphicsCaptureItemStatics2Guid;
                var hrFactory = RoGetActivationFactory(classNamePtr, ref iid, out var factory);
                if (hrFactory < 0 || factory == IntPtr.Zero)
                {
                    if (factory != IntPtr.Zero)
                    {
                        Marshal.Release(factory);
                    }

                    failure =
                        $"RoGetActivationFactory(IGraphicsCaptureItemStatics2) failed hr=0x{hrFactory:X8}.";
                    Console.Error.WriteLine(failure);
                    return null;
                }

                try
                {
                    var vtable = Marshal.ReadIntPtr(factory);
                    var methodPtr = Marshal.ReadIntPtr(
                        vtable,
                        IntPtr.Size * TryCreateFromDisplayIdVtableSlot);
                    var tryCreate =
                        Marshal.GetDelegateForFunctionPointer<TryCreateFromDisplayIdDelegate>(methodPtr);
                    var abi = IntPtr.Zero;
                    var hr = tryCreate(factory, displayId, &abi);

                    if (hr < 0 || abi == IntPtr.Zero)
                    {
                        if (abi != IntPtr.Zero)
                        {
                            Marshal.Release(abi);
                        }

                        // S_OK with a null item is TryCreate's "no capture item" result. The
                        // previous `out IntPtr` delegate hid a written pointer on some runtimes,
                        // so this call passes the address explicitly.
                        failure = $"TryCreateFromDisplayId(0x{displayId:X}) failed hr=0x{hr:X8}.";
                        Console.Error.WriteLine(failure);
                        return null;
                    }

                    failure = string.Empty;
                    Console.Error.WriteLine($"region capture item from DisplayId 0x{displayId:X}.");
                    return MarshalInterface<GraphicsCaptureItem>.FromAbi(abi);
                }
                finally
                {
                    Marshal.Release(factory);
                }
            }
            finally
            {
                WindowsDeleteString(classNamePtr);
            }
        }

        [DllImport("combase.dll", ExactSpelling = true, PreserveSig = true)]
        private static extern int WindowsCreateString(
            [MarshalAs(UnmanagedType.LPWStr)] string sourceString,
            int length,
            out IntPtr hstring);

        [DllImport("combase.dll", ExactSpelling = true, PreserveSig = true)]
        private static extern int WindowsDeleteString(IntPtr hstring);

        [DllImport("combase.dll", ExactSpelling = true, PreserveSig = true)]
        private static extern int RoGetActivationFactory(
            IntPtr activatableClassId,
            ref Guid iid,
            out IntPtr factory);

        private static unsafe GraphicsCaptureItem? CreateForMonitorHandle(IntPtr monitor, out string failure)
        {
            failure = $"CreateForMonitor(0x{monitor.ToInt64():X}) was not called.";
            if (monitor == IntPtr.Zero)
            {
                failure = "CreateForMonitor was not called for a null HMONITOR.";
                return null;
            }

            var className = "Windows.Graphics.Capture.GraphicsCaptureItem";
            var hrString = WindowsCreateString(className, className.Length, out var classNamePtr);
            if (hrString < 0)
            {
                failure = $"WindowsCreateString failed hr=0x{hrString:X8}.";
                Console.Error.WriteLine(failure);
                return null;
            }

            try
            {
                var iid = IGraphicsCaptureItemInteropGuid;
                var hrFactory = RoGetActivationFactory(classNamePtr, ref iid, out var factory);
                if (hrFactory < 0 || factory == IntPtr.Zero)
                {
                    if (factory != IntPtr.Zero)
                    {
                        Marshal.Release(factory);
                        factory = IntPtr.Zero;
                    }

                    // RoGetActivationFactory only returns interfaces the class factory advertises.
                    // IGraphicsCaptureItemInterop is reached by QI on the statics factory, which is
                    // the same sequence as get_activation_factory().as<IGraphicsCaptureItemInterop>().
                    var staticsIid = IGraphicsCaptureItemStatics2Guid;
                    var hrStatics = RoGetActivationFactory(classNamePtr, ref staticsIid, out var statics);
                    if (hrStatics < 0 || statics == IntPtr.Zero)
                    {
                        if (statics != IntPtr.Zero)
                        {
                            Marshal.Release(statics);
                        }

                        failure =
                            $"RoGetActivationFactory(IGraphicsCaptureItemInterop) failed hr=0x{hrFactory:X8}.";
                        Console.Error.WriteLine(failure);
                        return null;
                    }

                    iid = IGraphicsCaptureItemInteropGuid;
                    var hrQi = Marshal.QueryInterface(statics, ref iid, out factory);
                    Marshal.Release(statics);
                    if (hrQi < 0 || factory == IntPtr.Zero)
                    {
                        if (factory != IntPtr.Zero)
                        {
                            Marshal.Release(factory);
                        }

                        failure = $"QueryInterface(IGraphicsCaptureItemInterop) failed hr=0x{hrQi:X8}.";
                        Console.Error.WriteLine(failure);
                        return null;
                    }
                }

                try
                {
                    var vtable = Marshal.ReadIntPtr(factory);
                    var methodPtr = Marshal.ReadIntPtr(
                        vtable,
                        IntPtr.Size * CreateForMonitorVtableSlot);
                    var create =
                        Marshal.GetDelegateForFunctionPointer<CreateForMonitorDelegate>(methodPtr);
                    var itemIid = GraphicsCaptureItemGuid;
                    var abi = IntPtr.Zero;
                    var hr = create(factory, monitor, &itemIid, &abi);
                    if (hr < 0 || abi == IntPtr.Zero)
                    {
                        if (abi != IntPtr.Zero)
                        {
                            Marshal.Release(abi);
                        }

                        failure = $"CreateForMonitor(0x{monitor.ToInt64():X}) failed hr=0x{hr:X8}.";
                        Console.Error.WriteLine(failure);
                        return null;
                    }

                    failure = string.Empty;
                    Console.Error.WriteLine($"region capture item from HMONITOR 0x{monitor.ToInt64():X}.");
                    return MarshalInterface<GraphicsCaptureItem>.FromAbi(abi);
                }
                finally
                {
                    Marshal.Release(factory);
                }
            }
            finally
            {
                WindowsDeleteString(classNamePtr);
            }
        }

        [UnmanagedFunctionPointer(CallingConvention.StdCall)]
        private unsafe delegate int TryCreateFromDisplayIdDelegate(
            IntPtr thisPtr,
            ulong displayId,
            IntPtr* item);

        [UnmanagedFunctionPointer(CallingConvention.StdCall)]
        private unsafe delegate int CreateForMonitorDelegate(
            IntPtr thisPtr,
            IntPtr monitor,
            Guid* riid,
            IntPtr* item);
    }

    [ComImport]
    [Guid("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    [ComVisible(true)]
    private interface IGraphicsCaptureItemInterop
    {
        IntPtr CreateForWindow(IntPtr window, ref Guid iid);

        IntPtr CreateForMonitor(IntPtr monitor, ref Guid iid);
    }

    private static readonly Guid IGraphicsCaptureSession3Guid =
        new("F2CDD966-22AE-5EA1-9596-3A289344C3BE");

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int SetIsBorderRequiredDelegate(
        IntPtr session,
        [MarshalAs(UnmanagedType.I1)] bool required);
}

internal static class WindowsAppSdkBootstrap
{
    [ModuleInitializer]
    public static void Initialize()
    {
        Environment.SetEnvironmentVariable(
            "MICROSOFT_WINDOWSAPPRUNTIME_BASE_DIRECTORY",
            AppContext.BaseDirectory);
    }
}
