using System.Diagnostics;
using System.IO.Pipes;
using System.Text.Json;
using Xunit;

public sealed class AppLauncherTests : IDisposable
{
    private readonly string directory = Directory.CreateTempSubdirectory("spectre-launcher-").FullName;

    public void Dispose() => Directory.Delete(directory, true);

    // The app starts a child of its own, so stopping only the app would leave the child running.
    private const string Tree =
        "$c = Start-Process -PassThru -WindowStyle Hidden ping -ArgumentList '-n','60','127.0.0.1'; " +
        "Set-Content child $c.Id; ";

    [Fact]
    public void ClosingStdinStopsTheAppAndItsChildrenOnly()
    {
        using var bystander = Process.Start(new ProcessStartInfo("ping", "-n 60 127.0.0.1") { CreateNoWindow = true })!;
        using var launcher = Launch("Write-Output $env:SPECTRE_PROBE; " + Tree + "Start-Sleep 60", Environment.ProcessId);
        var app = launcher.Reply().GetProperty("pid").GetInt32();
        var child = ReadPid("child");
        Assert.True(Alive(app) && Alive(child));

        launcher.CloseInput();

        WaitUntil(() => !Alive(app) && !Alive(child));
        Assert.Equal(JsonValueKind.Null, launcher.Reply().GetProperty("exited").ValueKind);
        Assert.False(bystander.HasExited, "a process outside the job was stopped");
        Assert.Contains("set", File.ReadAllText(Path.Combine(directory, "out")));
        bystander.Kill();
    }

    [Fact]
    public void AnAppThatExitsReportsItsCodeAndLeavesNoChildren()
    {
        using var launcher = Launch(Tree + "exit 7", Environment.ProcessId);
        Assert.True(launcher.Reply().GetProperty("ok").GetBoolean());

        Assert.Equal(7, launcher.Reply().GetProperty("exited").GetInt32());
        WaitUntil(() => !Alive(ReadPid("child")));
    }

    [Fact]
    public void KillingTheDaemonStopsTheApp()
    {
        using var daemon = Process.Start(new ProcessStartInfo("ping", "-n 60 127.0.0.1") { CreateNoWindow = true })!;
        using var launcher = Launch(Tree + "Start-Sleep 60", daemon.Id);
        var app = launcher.Reply().GetProperty("pid").GetInt32();
        var child = ReadPid("child");

        daemon.Kill();

        WaitUntil(() => !Alive(app) && !Alive(child));
    }

    [Fact]
    public void FailuresToStartAreReported()
    {
        using var daemon = Process.Start(new ProcessStartInfo("ping", "-n 60 127.0.0.1") { CreateNoWindow = true })!;
        using var reused = Launch("exit 0", daemon.Id, startedAt: DateTime.Now.AddDays(-1));
        Assert.Contains("daemon exited", reused.Reply().GetProperty("error").GetString());
        daemon.Kill();
        using var missing = new Launcher(Request(["spectre-no-such-app.exe"], Environment.ProcessId), DateTime.MaxValue);
        Assert.False(missing.Reply().GetProperty("ok").GetBoolean());
    }

    [Fact]
    public void ArgumentsAreQuotedForTheWindowsParser() =>
        Assert.Equal(@"app plain """" ""two words"" ""say \""hi\"""" ""end slash\\"" C:\dir\file",
            AppLauncher.CommandLine(["app", "plain", "", "two words", "say \"hi\"", @"end slash\", @"C:\dir\file"]));

    private Launcher Launch(string script, int daemonPid, DateTime? startedAt = null) =>
        new(Request(["powershell.exe", "-NoProfile", "-Command", script], daemonPid), startedAt ?? DateTime.MaxValue);

    private string Request(string[] command, int daemonPid) => JsonSerializer.Serialize(new
    {
        command, directory, daemonPid, environment = new { SPECTRE_PROBE = "set" },
        stdout = Path.Combine(directory, "out"), stderr = Path.Combine(directory, "err"),
    });

    private int ReadPid(string name)
    {
        var pid = 0;
        WaitUntil(() =>
        {
            try { return int.TryParse(File.ReadAllText(Path.Combine(directory, name)), out pid); }
            catch (IOException) { return false; }
        });
        return pid;
    }

    private static bool Alive(int pid)
    {
        try { using var process = Process.GetProcessById(pid); return !process.HasExited; }
        catch (ArgumentException) { return false; }
    }

    private static void WaitUntil(Func<bool> condition) =>
        Assert.True(SpinWait.SpinUntil(condition, TimeSpan.FromSeconds(20)), "timed out");

    private sealed class Launcher : IDisposable
    {
        private readonly AnonymousPipeServerStream input = new(PipeDirection.Out);
        private readonly AnonymousPipeServerStream output = new(PipeDirection.In);
        private readonly StreamReader replies;
        private readonly Task run;

        public Launcher(string request, DateTime startedAt)
        {
            replies = new StreamReader(output);
            var reader = new StreamReader(new AnonymousPipeClientStream(PipeDirection.In, input.ClientSafePipeHandle));
            var writer = new StreamWriter(new AnonymousPipeClientStream(PipeDirection.Out, output.ClientSafePipeHandle));
            run = Task.Run(() => AppLauncher.Run(reader, writer, startedAt));
            var sender = new StreamWriter(input) { AutoFlush = true };
            sender.WriteLine(request);
        }

        public JsonElement Reply()
        {
            var line = replies.ReadLineAsync();
            Assert.True(line.Wait(TimeSpan.FromSeconds(20)), "no reply");
            return JsonDocument.Parse(line.Result!).RootElement;
        }

        public void CloseInput() => input.Dispose();

        public void Dispose()
        {
            input.Dispose();
            Assert.True(run.Wait(TimeSpan.FromSeconds(20)), "the launcher did not finish");
            replies.Dispose();
        }
    }
}
