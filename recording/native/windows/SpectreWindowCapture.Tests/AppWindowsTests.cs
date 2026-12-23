using Xunit;

public sealed class AppWindowsTests
{
    [Fact]
    public void SixHwndRuneCaseKeepsOnlyTheVisibleUncloakedAppWindow()
    {
        var candidates = new[]
        {
            new WindowsWindowCandidate((IntPtr)1, 42, Visible: true, Cloaked: false, 720, 480, "Rune kit-gallery"),
            new WindowsWindowCandidate((IntPtr)2, 42, Visible: false, Cloaked: false, 720, 480, null),
            new WindowsWindowCandidate((IntPtr)3, 42, Visible: true, Cloaked: true, 720, 480, null),
            new WindowsWindowCandidate((IntPtr)4, 42, Visible: true, Cloaked: false, 0, 0, "Console"),
            new WindowsWindowCandidate((IntPtr)5, 99, Visible: true, Cloaked: false, 400, 300, "Other process"),
            new WindowsWindowCandidate((IntPtr)6, 42, Visible: true, Cloaked: false, 720, 480, null),
        };

        var filtered = WindowsAppWindowRules.Filter(candidates, 42);

        Assert.Equal([(IntPtr)1, (IntPtr)6], filtered.Select(candidate => candidate.Handle).ToArray());
    }

    [Fact]
    public void DelayedDestroyDeliveryInvalidatesBindingBeforeNextUse()
    {
        var lease = new WindowsWindowBindingLease();
        var oldHandle = (IntPtr)0x100;
        lease.Refresh([oldHandle]);
        Assert.True(lease.IsBound(oldHandle, isWindow: true, ownerMatches: true));

        // The same process recreates its window, and destroy delivery is still queued when the
        // next check begins. Draining before the check must invalidate the old binding even if
        // IsWindow and the owner check would still pass on a recycled handle.
        lease.RecordDestroy(oldHandle);
        Assert.False(lease.IsBound(oldHandle, isWindow: true, ownerMatches: true));

        var newHandle = (IntPtr)0x200;
        lease.Refresh([newHandle]);
        Assert.True(lease.IsBound(newHandle, isWindow: true, ownerMatches: true));
        Assert.False(lease.IsBound(oldHandle, isWindow: true, ownerMatches: true));
    }


}
