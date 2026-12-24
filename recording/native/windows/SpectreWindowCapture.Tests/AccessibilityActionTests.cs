using System.Text.Json;
using System.Windows.Automation;
using Xunit;

public sealed class AccessibilityActionTests
{
    [Fact]
    public void DisabledAndUnsupportedActionsAreRefusedBeforeSending()
    {
        var disabled = new FakeElement { IsEnabled = false, CanInvoke = true };
        var button = new FakeElement { CanInvoke = true };

        Assert.Equal(AccessibilityActionOutcome.Refused, Run("press", disabled));
        foreach (var action in new[] { "toggle", "expand", "collapse", "increment", "scroll-into-view", "show-menu", "focus" })
            Assert.Equal(AccessibilityActionOutcome.Refused, Run(action, button));
        Assert.Empty(disabled.Sent);
        Assert.Empty(button.Sent);
    }

    [Fact]
    public void PressIsSentOnce()
    {
        var button = new FakeElement { CanInvoke = true };

        Assert.Equal(new("complete", "not-checked"), Run("press", button));
        Assert.Equal(["invoke"], button.Sent);
    }

    [Fact]
    public void ToggleReportsWhetherTheStateChanged()
    {
        var checkbox = new FakeElement { ToggleState = "Off" };

        Assert.Equal("not-observed", Run("toggle", checkbox).Effect);
        checkbox.OnSend = e => e.ToggleState = "On";
        Assert.Equal("observed", Run("toggle", checkbox).Effect);
    }

    [Fact]
    public void ExpandDoesNothingWhenAlreadyExpanded()
    {
        var node = new FakeElement { Expansion = ExpandCollapseState.Expanded };

        Assert.Equal(AccessibilityActionOutcome.AlreadyDone, Run("expand", node));
        Assert.Empty(node.Sent);
        Assert.Equal(new("complete", "observed"), Run("collapse", node));
    }

    [Theory]
    [InlineData("expand")]
    [InlineData("collapse")]
    public void PartiallyExpandedControlsStillAct(string action)
    {
        var node = new FakeElement { Expansion = ExpandCollapseState.PartiallyExpanded };

        Assert.Equal("not-observed", Run(action, new FakeElement
        {
            Expansion = ExpandCollapseState.PartiallyExpanded, IgnoresExpansion = true,
        }).Effect);
        Assert.Equal(new("complete", "observed"), Run(action, node));
    }

    [Fact]
    public void ValuesAreSetSteppedAndChecked()
    {
        var text = new FakeElement { EditableText = "old" };
        var slider = new FakeElement { EditableRange = new(98, 0, 100, 5) };

        Assert.Equal("observed", Run("set-value", text, "").Effect);
        Assert.Equal("", text.EditableText);
        Assert.Equal("observed", Run("increment", slider).Effect);
        Assert.Equal(100, slider.EditableRange!.Value.Value);
        Assert.Equal(AccessibilityActionOutcome.Refused, Run("increment", slider));
        Assert.Equal("observed", Run("set-value", slider, "7.5").Effect);
        foreach (var invalid in new[] { null, "loud", "101", "NaN" })
        {
            var error = Assert.Throws<AccessibilityActionException>(() => Run("set-value", slider, invalid));
            Assert.Equal("invalid-request", error.Code);
        }
    }

    [Fact]
    public void FailuresKeepUnknownStaleAndRefusedApart()
    {
        FakeElement Failing(Exception e) => new() { CanInvoke = true, OnSend = _ => throw e };

        Assert.Equal(AccessibilityActionOutcome.Unknown, Run("press", Failing(new TimeoutException())));
        Assert.Equal(AccessibilityActionOutcome.Unknown, Run("press", Failing(new ElementNotAvailableException())));
        Assert.Equal(AccessibilityActionOutcome.Refused, Run("press", Failing(new InvalidOperationException())));
        var stale = Assert.Throws<AccessibilityActionException>(
            () => Run("press", new FakeElement { OnRead = () => throw new ElementNotAvailableException() }));
        Assert.Equal("stale-node", stale.Code);
        var late = new FakeElement { CanInvoke = true };
        Assert.Equal(AccessibilityActionOutcome.Unknown,
            AccessibilityActionRunner.Run("press", null, late, () => false, () => true));
        Assert.Empty(late.Sent);
    }

    [Fact]
    public void SessionActsOnRetainedElementsAndEvictsOldSnapshots()
    {
        var button = new FakeElement { CanInvoke = true };
        var requests = new List<string> { $"{{\"id\":1,\"op\":\"pin\",\"pid\":{Environment.ProcessId}}}" };
        for (var i = 0; i < 5; i++)
            requests.Add("{\"id\":2,\"op\":\"snapshot\",\"maximumDepth\":4,\"maximumNodeCount\":10,\"timeoutMs\":1000}");
        var input = new QueueReader(requests);
        var output = new StringWriter();
        // Snapshot ids are only known from the replies, so queue the actions once those exist.
        input.WhenEmpty = () =>
        {
            var replies = output.ToString().Split('\n', StringSplitOptions.RemoveEmptyEntries);
            long SnapshotId(int line) => JsonDocument.Parse(replies[line]).RootElement.GetProperty("snapshotId").GetInt64();
            string Act(long snapshot, string key) =>
                $"{{\"id\":3,\"op\":\"act\",\"snapshotId\":{snapshot},\"nodeKey\":\"{key}\",\"action\":\"press\",\"value\":null,\"timeoutMs\":1000}}";
            return [Act(SnapshotId(5), "w0/save"), Act(SnapshotId(5), "w0/gone"), Act(SnapshotId(1), "w0/save")];
        };

        AccessibilitySessionProtocol.Run(new FakeReader(button), input, output);

        var acted = output.ToString().Split('\n', StringSplitOptions.RemoveEmptyEntries)[^3..]
            .Select(line => JsonDocument.Parse(line).RootElement).ToArray();
        Assert.Equal("complete", acted[0].GetProperty("outcome").GetProperty("submission").GetString());
        Assert.Equal("stale-node", acted[1].GetProperty("error").GetProperty("code").GetString());
        Assert.Equal("stale-ref", acted[2].GetProperty("error").GetProperty("code").GetString());
        Assert.Equal(["invoke"], button.Sent);
    }

    private static AccessibilityActionOutcome Run(string action, FakeElement element, string? value = null) =>
        AccessibilityActionRunner.Run(action, value, element, () => false, () => false);

    private sealed class QueueReader(IEnumerable<string> lines) : TextReader
    {
        private readonly Queue<string> queue = new(lines);
        public Func<string[]>? WhenEmpty { get; set; }

        public override string? ReadLine()
        {
            if (queue.Count == 0 && WhenEmpty is { } more)
            {
                WhenEmpty = null;
                foreach (var line in more()) queue.Enqueue(line);
            }
            return queue.Count > 0 ? queue.Dequeue() : null;
        }
    }

    [Fact]
    public void PressSelectsAControlThatCannotBeInvoked()
    {
        var radio = new FakeElement { IsSelected = false };
        Assert.Equal(new("complete", "observed"), Run("press", radio));
        Assert.Equal(["select"], radio.Sent);
        Assert.Equal(AccessibilityActionOutcome.AlreadyDone, Run("press", radio));
        Assert.Equal(["select"], radio.Sent);

        var both = new FakeElement { CanInvoke = true, IsSelected = false };
        Run("press", both);
        Assert.Equal(["invoke"], both.Sent);
    }

    private sealed class FakeReader(object live) : IAccessibilityTreeReader
    {
        public IReadOnlyList<AccessibilityWindowData> Read(AccessibilityTarget target, AccessibilityReadLimits limits) =>
        [
            new("1", "Fixture", new(0, 0, 10, 10), new("save", "Button", "button", "Save", null, true, false, true,
                false, false, false, new(0, 0, 10, 10), [], live)),
        ];
    }

    private sealed class FakeElement : IAccessibilityActionElement
    {
        private bool enabled = true;
        public List<string> Sent { get; } = [];
        public Action<FakeElement> OnSend { get; set; } = _ => { };
        public Action OnRead { get; set; } = () => { };
        public bool IsEnabled { get { OnRead(); return enabled; } set => enabled = value; }
        public bool CanInvoke { get; set; }
        public bool IgnoresExpansion { get; set; }
        public bool? IsSelected { get; set; }
        public bool CanScrollIntoView { get; set; }
        public bool CanFocus { get; set; }
        public bool HasFocus { get; set; }
        public string? ToggleState { get; set; }
        public ExpandCollapseState? Expansion { get; set; }
        public string? EditableText { get; set; }
        public AccessibilityRange? EditableRange { get; set; }
        public void Invoke() => Send("invoke");
        public void Toggle() => Send("toggle");
        public void Select() { Send("select"); IsSelected = true; }
        public void SetExpanded(bool expanded) { Send("expanded"); if (!IgnoresExpansion) Expansion = expanded ? ExpandCollapseState.Expanded : ExpandCollapseState.Collapsed; }
        public void SetText(string text) { Send("text"); EditableText = text; }
        public void SetRange(double value) { Send("range"); EditableRange = EditableRange!.Value with { Value = value }; }
        public void ScrollIntoView() => Send("scroll");
        public void Focus() { Send("focus"); HasFocus = true; }
        private void Send(string call) { Sent.Add(call); OnSend(this); }
    }
}
