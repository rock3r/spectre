using System.Diagnostics;
using System.Text.Json;
using Xunit;

public sealed class AccessibilitySessionTests
{
    [Fact]
    public void PinCurrentProcessThenServeSnapshot()
    {
        var reader = new SessionFakeReader([Window(Node("root"))]);
        var input = new StringReader(
            $"{{\"id\":1,\"op\":\"pin\",\"pid\":{Environment.ProcessId}}}\n" +
            "{\"id\":2,\"op\":\"snapshot\",\"maximumDepth\":4,\"maximumNodeCount\":10,\"timeoutMs\":1000}\n");
        var output = new StringWriter();

        var exit = AccessibilitySessionProtocol.Run(reader, input, output);

        Assert.Equal(0, exit);
        var lines = output.ToString().Split('\n', StringSplitOptions.RemoveEmptyEntries);
        Assert.Equal(2, lines.Length);
        using var pin = JsonDocument.Parse(lines[0]);
        Assert.True(pin.RootElement.GetProperty("ok").GetBoolean());
        Assert.Equal(Environment.ProcessId, pin.RootElement.GetProperty("pin").GetProperty("pid").GetInt32());
        Assert.False(string.IsNullOrEmpty(pin.RootElement.GetProperty("pin").GetProperty("startIdentity").GetString()));
        using var snapshot = JsonDocument.Parse(lines[1]);
        Assert.True(snapshot.RootElement.GetProperty("ok").GetBoolean());
        Assert.Equal("w0", snapshot.RootElement.GetProperty("snapshot").GetProperty("windows").EnumerateArray().First().GetProperty("key").GetString());
    }

    [Fact]
    public void SnapshotWithoutPinFailsClosed()
    {
        var reader = new SessionFakeReader([Window(Node("root"))]);
        var input = new StringReader(
            "{\"id\":2,\"op\":\"snapshot\",\"maximumDepth\":4,\"maximumNodeCount\":10,\"timeoutMs\":1000}\n");
        var output = new StringWriter();

        AccessibilitySessionProtocol.Run(reader, input, output);

        using var json = JsonDocument.Parse(output.ToString());
        Assert.False(json.RootElement.GetProperty("ok").GetBoolean());
        Assert.Equal("target-exited", json.RootElement.GetProperty("error").GetProperty("code").GetString());
        Assert.Equal(2, json.RootElement.GetProperty("id").GetInt64());
    }

    [Fact]
    public void PinUnknownProcessReturnsTargetNotFound()
    {
        var reader = new SessionFakeReader([Window(Node("root"))]);
        var input = new StringReader(
            "{\"id\":7,\"op\":\"pin\",\"pid\":2147483646}\n");
        var output = new StringWriter();

        AccessibilitySessionProtocol.Run(reader, input, output);

        using var json = JsonDocument.Parse(output.ToString());
        Assert.False(json.RootElement.GetProperty("ok").GetBoolean());
        Assert.Equal("target-not-found", json.RootElement.GetProperty("error").GetProperty("code").GetString());
    }

    [Fact]
    public void WindowsWithoutPinFailsClosed()
    {
        var reader = new SessionFakeReader([Window(Node("root"))]);
        var input = new StringReader("{\"id\":3,\"op\":\"windows\"}\n");
        var output = new StringWriter();

        AccessibilitySessionProtocol.Run(reader, input, output);

        using var json = JsonDocument.Parse(output.ToString());
        Assert.False(json.RootElement.GetProperty("ok").GetBoolean());
        Assert.Equal("target-exited", json.RootElement.GetProperty("error").GetProperty("code").GetString());
    }

    private static AccessibilityElementData Node(string id, params AccessibilityElementData[] children) =>
        new(id, "Button", "button", id, null, true, false, true, false, false, false,
            new AccessibilityRectangle(0, 0, 10, 10), children);

    private static AccessibilityWindowData Window(AccessibilityElementData root) =>
        new("1", "Fixture", new AccessibilityRectangle(0, 0, 10, 10), root);

    private sealed class SessionFakeReader(IReadOnlyList<AccessibilityWindowData> windows) : IAccessibilityTreeReader
    {
        public IReadOnlyList<AccessibilityWindowData> Read(AccessibilityTarget target, AccessibilityReadLimits limits) => windows;
    }
}
