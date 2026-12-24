using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Automation;

internal readonly record struct WindowsAppRect(int X, int Y, int Width, int Height);

internal sealed record WindowsWindowCandidate(
    IntPtr Handle,
    uint OwnerPid,
    bool Visible,
    bool Cloaked,
    int Width,
    int Height,
    string? Title,
    bool Undrawn = false);

internal sealed record WindowsAppWindow(
    IntPtr Handle,
    string? Title,
    WindowsAppRect OuterFrame,
    WindowsAppRect ContentFrame,
    double Scale,
    IReadOnlyList<string> Bindings);

internal sealed record WindowsWindowOwner(uint Pid, IReadOnlyList<string> Titles);

internal static class WindowsAppWindowRules
{
    private const long ExTransparent = 0x20;
    private const long ExToolWindow = 0x80;
    private const long ExLayered = 0x80000;
    private const long ExNoActivate = 0x08000000;
    private const long EventWindowStyles = ExTransparent | ExToolWindow | ExLayered | ExNoActivate;

    /// <summary>
    /// winit gives every app an event window that counts as visible, so that it gets paint messages,
    /// but is never drawn: it is layered and never sets its layer attributes. It exists before the
    /// app's own window. An untitled click-through overlay that uses UpdateLayeredWindow reports the
    /// same, so it is left out too.
    /// </summary>
    public static bool IsUndrawn(long extendedStyle, bool hasLayerAttributes, string? title) =>
        (extendedStyle & EventWindowStyles) == EventWindowStyles && !hasLayerAttributes && title is null;

    public static List<WindowsWindowOwner> Owners(IReadOnlyCollection<WindowsWindowCandidate> candidates) =>
        candidates.Select(candidate => candidate.OwnerPid).Distinct().Order()
            .Select(pid => (pid, windows: Filter(candidates, pid)))
            .Where(owner => owner.windows.Count > 0)
            .Select(owner => new WindowsWindowOwner(owner.pid,
                owner.windows.Select(window => window.Title).OfType<string>().ToList()))
            .ToList();

    /// The 6-HWND Rune case: only normal, visible, uncloaked, non-zero windows of the pinned
    /// process remain candidates.
    public static List<WindowsWindowCandidate> Filter(IEnumerable<WindowsWindowCandidate> candidates, uint pinnedPid) =>
        candidates.Where(candidate =>
            candidate.OwnerPid == pinnedPid &&
            candidate.Visible &&
            !candidate.Cloaked &&
            !candidate.Undrawn &&
            candidate.Width > 0 &&
            candidate.Height > 0).ToList();
}

/// Tracks bound HWNDs; destroy notifications can arrive delayed, so pending destructions are drained
/// before every liveness decision.
internal sealed class WindowsWindowBindingLease
{
    private readonly HashSet<IntPtr> bound = [];
    private readonly HashSet<IntPtr> pendingDestroy = [];

    public IReadOnlyCollection<IntPtr> Bound => bound;

    public void Refresh(IEnumerable<IntPtr> currentHandles)
    {
        var current = currentHandles.ToHashSet();
        bound.IntersectWith(current);
        bound.UnionWith(current);
    }

    public void RecordDestroy(IntPtr handle)
    {
        lock (pendingDestroy) pendingDestroy.Add(handle);
    }

    public void DrainPendingDestroy()
    {
        lock (pendingDestroy)
        {
            foreach (var handle in pendingDestroy) bound.Remove(handle);
            pendingDestroy.Clear();
        }
    }

    public bool IsBound(IntPtr handle, bool isWindow, bool ownerMatches)
    {
        DrainPendingDestroy();
        return bound.Contains(handle) && isWindow && ownerMatches;
    }
}

internal sealed class WindowsAppWindowCatalog : IDisposable
{
    private const uint EventObjectDestroy = 0x8002;
    private const uint WineventOutOfContext = 0x0000;
    private const uint WineventSkipOwnProcess = 0x0002;
    private const int ObjidWindow = 0;
    private const int ChildidSelf = 0;
    private const uint PmRemove = 0x0001;
    private const int DwmwaExtendedFrameBounds = 9;
    private const int DwmwaCloaked = 14;
    private const int GwlExStyle = -20;

    private delegate void WinEventDelegate(IntPtr hook, uint eventType, IntPtr hwnd,
        int idObject, int idChild, uint eventThread, uint eventTime);
    private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential)]
    private struct RectNative { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct PointNative { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MsgNative
    {
        public IntPtr Hwnd;
        public uint Message;
        public UIntPtr WParam;
        public IntPtr LParam;
        public uint Time;
        public PointNative Point;
    }

    [DllImport("user32.dll")]
    private static extern IntPtr SetWinEventHook(uint eventMin, uint eventMax, IntPtr hmodWinEventProc,
        WinEventDelegate lpfnWinEventProc, uint idProcess, uint idThread, uint dwFlags);

    [DllImport("user32.dll")]
    private static extern bool UnhookWinEvent(IntPtr hWinEventHook);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(EnumWindowsProc callback, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint processId);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool IsWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr hwnd, out RectNative rect);

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(IntPtr hwnd, out RectNative rect);

    [DllImport("user32.dll")]
    private static extern bool ClientToScreen(IntPtr hwnd, ref PointNative point);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr hwnd, StringBuilder text, int maxCount);

    [DllImport("user32.dll")]
    private static extern int GetWindowTextLength(IntPtr hwnd);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
    private static extern IntPtr GetWindowLongPtr(IntPtr hwnd, int index);

    [DllImport("user32.dll")]
    private static extern bool GetLayeredWindowAttributes(IntPtr hwnd, out uint colorKey, out byte alpha, out uint flags);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool PeekMessage(out MsgNative msg, IntPtr hwnd, uint min, uint max, uint remove);

    [DllImport("user32.dll")]
    private static extern bool TranslateMessage(ref MsgNative msg);

    [DllImport("user32.dll")]
    private static extern IntPtr DispatchMessage(ref MsgNative msg);

    [DllImport("dwmapi.dll", EntryPoint = "DwmGetWindowAttribute")]
    private static extern int DwmGetCloaked(IntPtr hwnd, int attribute, out int value, int size);

    [DllImport("dwmapi.dll", EntryPoint = "DwmGetWindowAttribute")]
    private static extern int DwmGetRect(IntPtr hwnd, int attribute, out RectNative value, int size);

    private readonly uint pid;
    private readonly object gate = new();
    private readonly WindowsWindowBindingLease lease = new();
    private readonly WinEventDelegate hookDelegate;
    private IntPtr hook;

    private WindowsAppWindowCatalog(uint pid)
    {
        this.pid = pid;
        hookDelegate = OnWinEvent;
    }

    public static WindowsAppWindowCatalog Create(uint pid)
    {
        var catalog = new WindowsAppWindowCatalog(pid);
        // Register the destroy hook before any validation so destruction during binding is seen.
        catalog.hook = SetWinEventHook(EventObjectDestroy, EventObjectDestroy, IntPtr.Zero,
            catalog.hookDelegate, 0, 0, WineventOutOfContext | WineventSkipOwnProcess);
        if (catalog.hook == IntPtr.Zero)
            throw new AccessibilityTargetException("target-not-found",
                "failed to register EVENT_OBJECT_DESTROY hook for the window binding");
        return catalog;
    }

    private void OnWinEvent(IntPtr hookHandle, uint eventType, IntPtr hwnd, int idObject,
        int idChild, uint eventThread, uint eventTime)
    {
        if (eventType == EventObjectDestroy && idObject == ObjidWindow && idChild == ChildidSelf)
            lease.RecordDestroy(hwnd);
    }

    private void DrainPendingHookEvents()
    {
        while (PeekMessage(out var msg, IntPtr.Zero, 0, 0, PmRemove))
        {
            TranslateMessage(ref msg);
            DispatchMessage(ref msg);
        }
        lease.DrainPendingDestroy();
    }

    public List<WindowsAppWindow> Refresh()
    {
        if (hook == IntPtr.Zero)
            throw new AccessibilityTargetException("target-not-found",
                "the window destroy hook is not registered");
        DrainPendingHookEvents();
        var candidates = EnumerateCandidates();
        lease.Refresh(candidates.Select(candidate => candidate.Handle));
        var windows = new List<WindowsAppWindow>();
        var published = new List<IntPtr>();
        foreach (var candidate in candidates)
        {
            if (!ValidateCandidate(candidate.Handle)) continue;
            var outer = OuterFrame(candidate.Handle);
            var content = ContentFrame(candidate.Handle, outer);
            var provider = TryProviderElement(candidate.Handle);
            // Provider lookup can block; drain destroy notifications and revalidate the HWND,
            // owner and lease before publishing the binding.
            DrainPendingHookEvents();
            if (!ValidateCandidate(candidate.Handle)) continue;
            var bindings = new List<string> { "native-window" };
            if (provider is not null)
            {
                // Never "joined": after the HWND is destroyed and reused, calls on a retained UIA
                // element succeed again and describe the new window (measured, #695).
                bindings.Add("provider-frame");
            }
            var dpi = GetDpiForWindow(candidate.Handle);
            published.Add(candidate.Handle);
            windows.Add(new WindowsAppWindow(candidate.Handle, candidate.Title, outer, content,
                dpi == 0 ? 1.0 : dpi / 96.0, bindings));
        }
        lease.Refresh(published);
        return windows;
    }

    private bool ValidateCandidate(IntPtr handle)
    {
        var owner = 0u;
        GetWindowThreadProcessId(handle, out owner);
        return lease.IsBound(handle, IsWindow(handle), owner == pid);
    }

    /// <summary>Processes that own at least one visible window.</summary>
    public static List<WindowsWindowOwner> ListOwners() => WindowsAppWindowRules.Owners(Enumerate(null));

    private List<WindowsWindowCandidate> EnumerateCandidates() =>
        WindowsAppWindowRules.Filter(Enumerate(pid), pid);

    private static List<WindowsWindowCandidate> Enumerate(uint? onlyPid)
    {
        var raw = new List<WindowsWindowCandidate>();
        EnumWindows((hwnd, _) =>
        {
            uint owner;
            GetWindowThreadProcessId(hwnd, out owner);
            if (onlyPid is { } wanted && owner != wanted) return true;
            bool visible = IsWindowVisible(hwnd);
            bool cloaked = DwmGetCloaked(hwnd, DwmwaCloaked, out var cloakedValue, sizeof(int)) == 0 && cloakedValue != 0;
            var rect = new RectNative();
            GetWindowRect(hwnd, out rect);
            var title = WindowTitle(hwnd);
            var undrawn = WindowsAppWindowRules.IsUndrawn(GetWindowLongPtr(hwnd, GwlExStyle).ToInt64(),
                GetLayeredWindowAttributes(hwnd, out uint _, out byte _, out uint _), title);
            raw.Add(new WindowsWindowCandidate(hwnd, owner, visible, cloaked,
                rect.Right - rect.Left, rect.Bottom - rect.Top, title, undrawn));
            return true;
        }, IntPtr.Zero);
        return raw;
    }

    private static string? WindowTitle(IntPtr hwnd)
    {
        var length = GetWindowTextLength(hwnd);
        if (length <= 0) return null;
        var builder = new StringBuilder(length + 1);
        GetWindowText(hwnd, builder, builder.Capacity);
        var text = builder.ToString();
        return string.IsNullOrWhiteSpace(text) ? null : text;
    }

    private static WindowsAppRect ToRect(RectNative rect) =>
        new(rect.Left, rect.Top, rect.Right - rect.Left, rect.Bottom - rect.Top);

    private static WindowsAppRect OuterFrame(IntPtr hwnd)
    {
        if (DwmGetRect(hwnd, DwmwaExtendedFrameBounds, out var extended,
                Marshal.SizeOf<RectNative>()) == 0)
        {
            var candidate = ToRect(extended);
            if (candidate.Width > 0 && candidate.Height > 0) return candidate;
        }
        GetWindowRect(hwnd, out var rect);
        return ToRect(rect);
    }

    private static WindowsAppRect ContentFrame(IntPtr hwnd, WindowsAppRect fallback)
    {
        if (GetClientRect(hwnd, out var client))
        {
            var origin = new PointNative();
            if (ClientToScreen(hwnd, ref origin))
                return new WindowsAppRect(origin.X, origin.Y, client.Right - client.Left,
                    client.Bottom - client.Top);
        }
        return fallback;
    }

    private static AutomationElement? TryProviderElement(IntPtr hwnd)
    {
        try
        {
            // Re-fetch a full UIA element from the HWND on every request; an element retained
            // from just after launch can stay a childless proxy.
            var element = AutomationElement.FromHandle(hwnd);
            if (element is null) return null;
            if (element.Current.NativeWindowHandle != hwnd.ToInt64()) return null;
            return element;
        }
        catch (ElementNotAvailableException)
        {
            return null;
        }
        catch (System.Runtime.InteropServices.COMException)
        {
            return null;
        }
    }

    public void Dispose()
    {
        if (hook != IntPtr.Zero)
        {
            UnhookWinEvent(hook);
            hook = IntPtr.Zero;
        }
    }
}
