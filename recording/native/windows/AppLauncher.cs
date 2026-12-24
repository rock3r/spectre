using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;

/// <summary>
/// Runs one app for <c>spectre launch --app</c> inside a Job object that kills it on close.
///
/// The protocol matches the Linux and macOS helpers: one request line on stdin, then
/// <c>{"ok":true,"pid":N}</c> and finally <c>{"exited":CODE}</c>. The job ends when stdin closes,
/// when a further line arrives, when the daemon exits, or when this launcher dies: it holds the
/// only handle to the job, and no process inherits a copy.
/// </summary>
internal static class AppLauncher
{
    private sealed record Request(string[] Command, string? Directory, Dictionary<string, string>? Environment,
        string Stdout, string Stderr, int DaemonPid);

    public static int Run() => Run(Console.In, Console.Out, Process.GetCurrentProcess().StartTime);

    /// <param name="startedAt">When this launcher started. A daemon pid that began later was reused.</param>
    internal static int Run(TextReader input, TextWriter output, DateTime startedAt)
    {
        void Reply(object value)
        {
            // The daemon may be gone when the last reply is written.
            try { output.WriteLine(JsonSerializer.Serialize(value)); output.Flush(); } catch (IOException) { }
        }

        try
        {
            var request = JsonSerializer.Deserialize<Request>(input.ReadLine() ?? "",
                new JsonSerializerOptions(JsonSerializerDefaults.Web)) ?? throw new JsonException("empty request");
            if (request.Command is not { Length: > 0 }) throw new JsonException("command must not be empty");
            // Hold the daemon before the app exists, so its exit cannot be missed.
            using var daemon = Process.GetProcessById(request.DaemonPid);
            if (daemon.StartTime > startedAt || daemon.HasExited)
                throw new InvalidOperationException("the daemon exited before the app was started");
            using var job = CreateKillOnCloseJob();
            using var app = Start(request, job, out var pid);
            Reply(new { ok = true, pid });

            using var stop = new ManualResetEvent(false);
            new Thread(() =>
            {
                try { input.ReadLine(); } catch (Exception e) when (e is IOException or ObjectDisposedException) { }
                try { stop.Set(); } catch (ObjectDisposedException) { }
            }) { IsBackground = true }.Start();
            using var appExit = new ProcessWait(app);
            using var daemonExit = new ProcessWait(daemon.SafeHandle);
            WaitHandle.WaitAny([appExit, stop, daemonExit]);
            // The app may exit and leave children in the job, so the job is ended either way.
            var ended = appExit.WaitOne(0);
            TerminateJobObject(job, 1);
            appExit.WaitOne(5_000);
            GetExitCodeProcess(app, out var code);
            Reply(new { exited = ended ? (int?)unchecked((int)code) : null });
        }
        catch (Exception e) when (e is JsonException or ArgumentException or InvalidOperationException or Win32Exception
            or IOException or UnauthorizedAccessException)
        {
            Reply(new { ok = false, error = e.Message });
        }
        return 0;
    }

    private static SafeFileHandle CreateKillOnCloseJob()
    {
        var job = CreateJobObjectW(IntPtr.Zero, null);
        if (job.IsInvalid) throw new Win32Exception();
        var limits = new ExtendedLimits { Flags = JobObjectLimitKillOnJobClose };
        if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, ref limits, Marshal.SizeOf<ExtendedLimits>()))
        {
            var error = new Win32Exception();
            job.Dispose();
            throw error;
        }
        return job;
    }

    private static SafeProcessHandle Start(Request request, SafeFileHandle job, out int pid)
    {
        using var stdin = File.OpenHandle("NUL", FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
        using var stdout = File.OpenHandle(request.Stdout, FileMode.Create, FileAccess.Write, FileShare.Read);
        using var stderr = File.OpenHandle(request.Stderr, FileMode.Create, FileAccess.Write, FileShare.Read);
        SafeFileHandle[] streams = [stdin, stdout, stderr];
        foreach (var stream in streams)
            if (!SetHandleInformation(stream, HandleFlagInherit, HandleFlagInherit)) throw new Win32Exception();

        nint size = 0;
        InitializeProcThreadAttributeList(IntPtr.Zero, 2, 0, ref size);
        var attributes = Marshal.AllocHGlobal(size);
        var jobs = Marshal.AllocHGlobal(IntPtr.Size);
        var inherited = Marshal.AllocHGlobal(IntPtr.Size * streams.Length);
        try
        {
            if (!InitializeProcThreadAttributeList(attributes, 2, 0, ref size)) throw new Win32Exception();
            try
            {
                // The app is created inside the job, so it never runs outside it, and it inherits
                // only its own streams.
                Marshal.WriteIntPtr(jobs, job.DangerousGetHandle());
                Marshal.Copy(streams.Select(s => s.DangerousGetHandle()).ToArray(), 0, inherited, streams.Length);
                if (!UpdateProcThreadAttribute(attributes, 0, ProcThreadAttributeJobList, jobs, IntPtr.Size, 0, 0) ||
                    !UpdateProcThreadAttribute(attributes, 0, ProcThreadAttributeHandleList, inherited,
                        IntPtr.Size * streams.Length, 0, 0)) throw new Win32Exception();
                var startup = new StartupInfoEx
                {
                    Size = Marshal.SizeOf<StartupInfoEx>(), Flags = StartfUseStdHandles, Attributes = attributes,
                    Stdin = stdin.DangerousGetHandle(), Stdout = stdout.DangerousGetHandle(), Stderr = stderr.DangerousGetHandle(),
                };
                if (!CreateProcessW(null, new StringBuilder(CommandLine(request.Command)), 0, 0, true,
                        ExtendedStartupInfoPresent | CreateUnicodeEnvironment | CreateNoWindow,
                        EnvironmentBlock(request.Environment), request.Directory, ref startup, out var created))
                    throw new Win32Exception();
                CloseHandle(created.Thread);
                pid = created.ProcessId;
                return new SafeProcessHandle(created.Process, true);
            }
            finally { DeleteProcThreadAttributeList(attributes); }
        }
        finally
        {
            Marshal.FreeHGlobal(inherited);
            Marshal.FreeHGlobal(jobs);
            Marshal.FreeHGlobal(attributes);
        }
    }

    /// <summary>Quotes arguments so that the C runtime's parser gives the same list back.</summary>
    internal static string CommandLine(IEnumerable<string> arguments) => string.Join(' ', arguments.Select(argument =>
    {
        if (argument.Length > 0 && !argument.Any(c => char.IsWhiteSpace(c) || c == '"')) return argument;
        var quoted = new StringBuilder("\"");
        var slashes = 0;
        foreach (var c in argument)
        {
            if (c == '\\') { slashes++; continue; }
            // Backslashes only need doubling in front of a quote.
            quoted.Append('\\', c == '"' ? slashes * 2 + 1 : slashes).Append(c);
            slashes = 0;
        }
        return quoted.Append('\\', slashes * 2).Append('"').ToString();
    }));

    private static string EnvironmentBlock(Dictionary<string, string>? added)
    {
        var variables = new SortedDictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (System.Collections.DictionaryEntry entry in Environment.GetEnvironmentVariables())
            variables[(string)entry.Key] = (string?)entry.Value ?? "";
        foreach (var (name, value) in added ?? []) variables[name] = value;
        return string.Concat(variables.Select(v => $"{v.Key}={v.Value}\0")) + "\0";
    }

    private sealed class ProcessWait : WaitHandle
    {
        public ProcessWait(SafeHandle process) => SafeWaitHandle = new SafeWaitHandle(process.DangerousGetHandle(), false);
    }

    private const uint JobObjectLimitKillOnJobClose = 0x2000;
    private const int JobObjectExtendedLimitInformation = 9;
    private const uint HandleFlagInherit = 1;
    private const int StartfUseStdHandles = 0x100;
    private const uint ExtendedStartupInfoPresent = 0x80000, CreateUnicodeEnvironment = 0x400, CreateNoWindow = 0x08000000;
    private const nint ProcThreadAttributeHandleList = 0x20002, ProcThreadAttributeJobList = 0x2000D;

    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimits
    {
        public long ProcessTime, JobTime;
        public uint Flags;
        public nuint MinimumWorkingSet, MaximumWorkingSet;
        public uint ActiveProcesses;
        public nuint Affinity;
        public uint Priority, Scheduling;
        public ulong Io1, Io2, Io3, Io4, Io5, Io6;
        public nuint ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfoEx
    {
        public int Size;
        public nint Reserved, Desktop, Title;
        public int X, Y, Width, Height, Columns, Rows, Fill, Flags;
        public short ShowWindow, Reserved2Size;
        public nint Reserved2, Stdin, Stdout, Stderr, Attributes;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInformation { public nint Process, Thread; public int ProcessId, ThreadId; }

    [DllImport("kernel32", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern SafeFileHandle CreateJobObjectW(nint security, string? name);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool SetInformationJobObject(SafeFileHandle job, int kind, ref ExtendedLimits limits, int size);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool TerminateJobObject(SafeFileHandle job, uint exitCode);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool GetExitCodeProcess(SafeProcessHandle process, out uint exitCode);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool SetHandleInformation(SafeFileHandle handle, uint mask, uint flags);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool InitializeProcThreadAttributeList(nint list, int count, int flags, ref nint size);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool UpdateProcThreadAttribute(nint list, uint flags, nint attribute, nint value, nint size, nint previous, nint returned);
    [DllImport("kernel32")]
    private static extern void DeleteProcThreadAttributeList(nint list);
    [DllImport("kernel32")]
    private static extern bool CloseHandle(nint handle);
    [DllImport("kernel32", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CreateProcessW(string? application, StringBuilder commandLine, nint processSecurity,
        nint threadSecurity, bool inheritHandles, uint flags, string environment, string? directory,
        ref StartupInfoEx startup, out ProcessInformation created);
}
