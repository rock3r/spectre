using Xunit;

public class WindowCloseMonitorTests
{
    private readonly CancellationTokenSource abort = new(), stop = new(), finished = new();

    private Task Run(Func<bool> windowClosed) =>
        WindowCloseMonitor.RunAsync(windowClosed, abort, stop.Token, finished.Token).WaitAsync(TimeSpan.FromSeconds(30));

    [Fact]
    public async Task AWindowThatClosesWithoutAStopRequestAbortsTheRecording()
    {
        await Run(() => true);
        Assert.True(abort.IsCancellationRequested);
    }

    [Fact]
    public async Task AWindowThatClosesAfterTheStopRequestKeepsTheRecording()
    {
        stop.Cancel();
        await Run(() => true);
        Assert.False(abort.IsCancellationRequested);
    }

    [Fact]
    public async Task AStopRequestJustAfterTheWindowClosedKeepsTheRecording()
    {
        var waited = TimeSpan.Zero;
        await WindowCloseMonitor.RunAsync(() => true, abort, stop.Token, finished.Token, (time, _) =>
        {
            waited = time;
            stop.Cancel();
            return Task.CompletedTask;
        });
        Assert.Equal(WindowCloseMonitor.StopGrace, waited);
        Assert.False(abort.IsCancellationRequested);
    }

    [Fact]
    public async Task AFinishedRecordingEndsTheMonitor()
    {
        finished.Cancel();
        await Run(() => false);
        Assert.False(abort.IsCancellationRequested);
    }
}
