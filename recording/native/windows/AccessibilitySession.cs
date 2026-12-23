using System.Diagnostics;
using System.Text.Json;

/// <summary>
/// Long-lived accessibility helper session: pins one process and serves snapshots until stdin closes.
/// The pin holds a process handle and the creation time so PID reuse fails closed.
/// </summary>
internal static class AccessibilitySessionProtocol
{
    private sealed class Pinned
    {
        public required Process Process { get; init; }
        public required int Pid { get; init; }
        public required long CreationTime { get; init; }
    }

    public static int Run(IAccessibilityTreeReader reader) =>
        Run(reader, Console.In, Console.Out);

    internal static int Run(IAccessibilityTreeReader reader, TextReader input, TextWriter output)
    {
        Pinned? pinned = null;
        WindowsAppWindowCatalog? windows = null;
        long nextSnapshotId = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L;
        try
        {
            string? line;
            while ((line = input.ReadLine()) is not null)
            {
                if (string.IsNullOrWhiteSpace(line)) continue;
                output.WriteLine(Handle(reader, line, ref pinned, ref windows, ref nextSnapshotId));
                output.Flush();
            }
            return 0;
        }
        finally
        {
            windows?.Dispose();
            pinned?.Process.Dispose();
        }
    }

    private static string Handle(IAccessibilityTreeReader reader, string line, ref Pinned? pinned,
        ref WindowsAppWindowCatalog? windows, ref long nextSnapshotId)
    {
        long id = 0;
        try
        {
            using var doc = JsonDocument.Parse(line);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) throw new SessionRequestException("session request must be a JSON object");
            id = Integer(root, "id");
            var op = String(root, "op");
            return op switch
            {
                "pin" => Pin(id, root, ref pinned, ref windows),
                "snapshot" => Snapshot(reader, id, root, pinned, ref nextSnapshotId),
                "windows" => Windows(id, root, pinned, ref windows),
                _ => Error(id, "invalid-request", $"unknown accessibility session op '{op}'"),
            };
        }
        catch (JsonException e)
        {
            return Error(id, "invalid-request", $"invalid session request: {e.Message}");
        }
        catch (SessionRequestException e)
        {
            return Error(id, "invalid-request", e.Message);
        }
    }

    private static string Pin(long id, JsonElement root, ref Pinned? pinned,
        ref WindowsAppWindowCatalog? windows)
    {
        var pidValue = Integer(root, "pid");
        if (pidValue <= 0 || pidValue > int.MaxValue)
            return Error(id, "invalid-request", "pin pid must be in the positive 32-bit PID range");
        var pid = (int)pidValue;
        Process process;
        try
        {
            process = Process.GetProcessById(pid);
            if (process.HasExited)
            {
                process.Dispose();
                return Error(id, "target-not-found", $"process {pid} has already exited");
            }
            var creation = CreationTimeOrThrow(process);
            pinned?.Process.Dispose();
            windows?.Dispose();
            windows = null;
            pinned = new Pinned { Process = process, Pid = pid, CreationTime = creation };
            return JsonSerializer.Serialize(new
            {
                id,
                ok = true,
                pin = new { pid, startIdentity = creation.ToString(System.Globalization.CultureInfo.InvariantCulture) },
            }, AccessibilitySnapshotProtocol.JsonOptions);
        }
        catch (ArgumentException)
        {
            return Error(id, "target-not-found", $"process {pid} was not found");
        }
        catch (InvalidOperationException)
        {
            return Error(id, "target-not-found", $"process {pid} was not found");
        }
        catch (System.ComponentModel.Win32Exception e)
        {
            return Error(id, "target-not-found", $"process {pid} could not be pinned: {e.Message}");
        }
    }

    private static string Snapshot(IAccessibilityTreeReader reader, long id, JsonElement root, Pinned? pinned,
        ref long nextSnapshotId)
    {
        if (pinned is null)
            return Error(id, "target-exited", "process must be pinned before reading the tree");
        long liveCreation;
        try
        {
            if (pinned.Process.HasExited)
                return Error(id, "target-exited", $"pinned process {pinned.Pid} exited");
            liveCreation = CreationTimeOrThrow(pinned.Process);
        }
        catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception or NotSupportedException)
        {
            return Error(id, "target-exited", $"pinned process {pinned.Pid} exited");
        }
        if (liveCreation != pinned.CreationTime)
            return Error(id, "target-exited", $"pinned process {pinned.Pid} identity changed");
        var maximumDepth = PositiveInt(root, "maximumDepth");
        var maximumNodeCount = PositiveInt(root, "maximumNodeCount");
        var timeoutMs = PositiveLong(root, "timeoutMs");
        var watch = Stopwatch.StartNew();
        try
        {
            var windows = reader.Read(
                new AccessibilityTarget("process-id", pinned.Pid, null, null),
                new AccessibilityReadLimits(maximumDepth, maximumNodeCount, timeoutMs, () => watch.ElapsedMilliseconds));
            if (windows.Count == 0)
                return SessionError(id, "target-not-found", "No matching top-level window was found", null);
            var snapshotId = nextSnapshotId;
            nextSnapshotId += 1;
            return JsonSerializer.Serialize(new
            {
                id,
                ok = true,
                snapshotId,
                snapshot = AccessibilitySnapshotProtocol.Snapshot(windows),
            }, AccessibilitySnapshotProtocol.JsonOptions);
        }
        catch (AccessibilityLimitException e)
        {
            return SessionError(id, e.Code, e.Message, AccessibilitySnapshotProtocol.Snapshot(e.Partial));
        }
        catch (AccessibilityTargetException e)
        {
            return SessionError(id, e.Code, e.Message, null);
        }
        catch (UnauthorizedAccessException e)
        {
            return Error(id, "permission-missing", e.Message);
        }
        catch (System.Runtime.InteropServices.COMException e)
        {
            return Error(id, "no-accessibility-tree", $"UI Automation failed: {e.Message}");
        }
    }

    private static string Windows(long id, JsonElement root, Pinned? pinned,
        ref WindowsAppWindowCatalog? catalog)
    {
        if (pinned is null)
            return Error(id, "target-exited", "process must be pinned before listing windows");
        try
        {
            if (pinned.Process.HasExited)
                return Error(id, "target-exited", $"pinned process {pinned.Pid} exited");
        }
        catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception or NotSupportedException)
        {
            return Error(id, "target-exited", $"pinned process {pinned.Pid} exited");
        }
        try
        {
            catalog ??= WindowsAppWindowCatalog.Create((uint)pinned.Pid);
            var windows = catalog.Refresh();
            var payload = windows.Select((window, index) => new
            {
                index,
                nativeId = window.Handle.ToInt64().ToString(System.Globalization.CultureInfo.InvariantCulture),
                title = window.Title,
                outerFrame = RectJson(window.OuterFrame),
                contentFrame = RectJson(window.ContentFrame),
                scale = window.Scale,
                display = (string?)null,
                boundsSpace = "screen",
                providerState = (string?)null,
                bindings = window.Bindings,
            }).ToList();
            return JsonSerializer.Serialize(new
            {
                id,
                ok = true,
                discovery = "complete",
                windows = payload,
                notes = Array.Empty<string>(),
            }, AccessibilitySnapshotProtocol.JsonOptions);
        }
        catch (AccessibilityTargetException e)
        {
            return Error(id, e.Code, e.Message);
        }
    }

    private static object RectJson(WindowsAppRect rect) =>
        new { x = rect.X, y = rect.Y, width = rect.Width, height = rect.Height };

    private static long CreationTimeOrThrow(Process process) =>
        process.StartTime.ToUniversalTime().Ticks;

    private static string Error(long id, string code, string message) =>
        JsonSerializer.Serialize(new
        {
            id,
            ok = false,
            error = new { code, message, partialSnapshot = (object?)null },
        }, AccessibilitySnapshotProtocol.JsonOptions);

    private static string SessionError(long id, string code, string message, object? partial) =>
        JsonSerializer.Serialize(new
        {
            id,
            ok = false,
            error = new { code, message, partialSnapshot = partial },
        }, AccessibilitySnapshotProtocol.JsonOptions);

    private static JsonElement Required(JsonElement e, string name)
    {
        if (!e.TryGetProperty(name, out var value)) throw new SessionRequestException($"{name} is required");
        return value;
    }

    private static string String(JsonElement e, string name)
    {
        var value = Required(e, name);
        if (value.ValueKind != JsonValueKind.String || string.IsNullOrEmpty(value.GetString()))
            throw new SessionRequestException($"{name} must be a non-empty string");
        return value.GetString()!;
    }

    private static long Integer(JsonElement e, string name)
    {
        var value = Required(e, name);
        if (value.ValueKind != JsonValueKind.Number || !value.TryGetInt64(out var x))
            throw new SessionRequestException($"{name} must be an integer");
        return x;
    }

    private static int PositiveInt(JsonElement e, string name)
    {
        var x = Integer(e, name);
        if (x <= 0 || x > int.MaxValue) throw new SessionRequestException($"{name} must be positive");
        return (int)x;
    }

    private static long PositiveLong(JsonElement e, string name)
    {
        var x = Integer(e, name);
        if (x <= 0) throw new SessionRequestException($"{name} must be positive");
        return x;
    }

    private sealed class SessionRequestException(string message) : Exception(message);
}
