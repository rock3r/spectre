/// <summary>
/// Aborts a window recording when its window closes before a stop was requested.
///
/// A window that closes at or after the stop request must not cost the caller the recording. That
/// happens when the program that started both the app and this helper dies: the app is stopped and
/// this helper's stdin closes at the same moment, in either order.
/// </summary>
internal static class WindowCloseMonitor
{
    private static readonly TimeSpan PollInterval = TimeSpan.FromMilliseconds(100);
    internal static readonly TimeSpan StopGrace = TimeSpan.FromMilliseconds(500);

    public static async Task RunAsync(
        Func<bool> windowClosed, CancellationTokenSource abort, CancellationToken stopRequested, CancellationToken finished)
    {
        using var done = CancellationTokenSource.CreateLinkedTokenSource(stopRequested, finished);
        try
        {
            while (!windowClosed())
                await Task.Delay(PollInterval, done.Token);
            await Task.Delay(StopGrace, done.Token);
            abort.Cancel();
        }
        catch (OperationCanceledException) when (done.IsCancellationRequested) { }
    }
}
