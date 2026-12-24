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
        await Run(() => { stop.CancelAfter(1); return true; });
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
