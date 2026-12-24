using System.Globalization;
using System.Runtime.InteropServices;
using System.Windows.Automation;

/// <summary>The result of one <c>act</c> request, in the helper protocol's wording.</summary>
internal readonly record struct AccessibilityActionOutcome(string Submission, string Effect)
{
    public static readonly AccessibilityActionOutcome Refused = new("none", "not-checked");
    public static readonly AccessibilityActionOutcome Unknown = new("unknown", "not-checked");
    public static readonly AccessibilityActionOutcome AlreadyDone = new("none", "observed");
}

internal sealed class AccessibilityActionException(string code, string message) : Exception(message)
{
    public string Code { get; } = code;
}

internal readonly record struct AccessibilityRange(double Value, double Minimum, double Maximum, double Step);

/// <summary>What an action needs from an element. A null state means the control does not support it.</summary>
internal interface IAccessibilityActionElement
{
    bool IsEnabled { get; }
    bool CanInvoke { get; }
    bool CanScrollIntoView { get; }
    bool CanFocus { get; }
    bool HasFocus { get; }
    string? ToggleState { get; }
    /// <summary>Partially expanded is neither expanded nor collapsed.</summary>
    ExpandCollapseState? Expansion { get; }
    bool? IsSelected { get; }
    string? EditableText { get; }
    AccessibilityRange? EditableRange { get; }
    void Invoke();
    void Toggle();
    void Select();
    void SetExpanded(bool expanded);
    void SetText(string text);
    void SetRange(double value);
    void ScrollIntoView();
    void Focus();
}

internal static class AccessibilityActionRunner
{
    /// <param name="settle">Waits briefly for the app to apply a change; false when time is up.</param>
    /// <param name="expired">True once the request's deadline has passed.</param>
    public static AccessibilityActionOutcome Run(string action, string? value, IAccessibilityActionElement element,
        Func<bool> settle, Func<bool> expired)
    {
        var sent = false;
        // Set before the call: once it is made, a lost reply cannot prove that nothing happened.
        bool Send(Action call)
        {
            if (expired()) return false;
            sent = true;
            call();
            return true;
        }

        AccessibilityActionOutcome Submit(Action call, Func<bool?>? reached = null)
        {
            if (!Send(call)) return AccessibilityActionOutcome.Unknown;
            return new("complete", reached is null ? "not-checked" : Effect(reached, settle));
        }

        try
        {
            return Dispatch(action, value, element, Submit);
        }
        catch (ElementNotAvailableException) when (!sent)
        {
            throw new AccessibilityActionException("stale-node", "the retained element no longer exists");
        }
        // UI Automation reports a disabled element or a missing pattern this way.
        catch (InvalidOperationException) { return AccessibilityActionOutcome.Refused; }
        catch (Exception e) when (e is TimeoutException || (sent && (e is ElementNotAvailableException or COMException)))
        {
            return AccessibilityActionOutcome.Unknown;
        }
        catch (COMException e)
        {
            throw new AccessibilityActionException("unknown", $"UI Automation failed: {e.Message}");
        }
    }

    private static AccessibilityActionOutcome Dispatch(string action, string? value, IAccessibilityActionElement element,
        Func<Action, Func<bool?>?, AccessibilityActionOutcome> submit)
    {
        if (!element.IsEnabled) return AccessibilityActionOutcome.Refused;
        switch (action)
        {
            case "press":
                if (element.CanInvoke) return submit(element.Invoke, null);
                // Radio buttons, tabs and list items are usually selected instead of invoked.
                return element.IsSelected switch
                {
                    null => AccessibilityActionOutcome.Refused,
                    true => AccessibilityActionOutcome.AlreadyDone,
                    false => submit(element.Select, () => element.IsSelected),
                };
            case "scroll-into-view":
                return element.CanScrollIntoView ? submit(element.ScrollIntoView, null) : AccessibilityActionOutcome.Refused;
            case "focus":
                return element.CanFocus ? submit(element.Focus, () => element.HasFocus) : AccessibilityActionOutcome.Refused;
            case "toggle":
                if (element.ToggleState is not { } before) return AccessibilityActionOutcome.Refused;
                return submit(element.Toggle, () => element.ToggleState is { } after ? after != before : null);
            case "expand" or "collapse":
                var wanted = action == "expand" ? ExpandCollapseState.Expanded : ExpandCollapseState.Collapsed;
                if (element.Expansion is not { } current) return AccessibilityActionOutcome.Refused;
                if (current == wanted) return AccessibilityActionOutcome.AlreadyDone;
                return submit(() => element.SetExpanded(action == "expand"),
                    () => element.Expansion is { } now ? now == wanted : null);
            case "increment" or "decrement":
                return Step(element, action == "increment", submit);
            case "set-value":
                return SetValue(value, element, submit);
            // The managed UI Automation API has no call that opens a context menu.
            case "show-menu":
                return AccessibilityActionOutcome.Refused;
            default:
                throw new AccessibilityActionException("invalid-request", $"unknown action '{action}'");
        }
    }

    private static AccessibilityActionOutcome Step(IAccessibilityActionElement element, bool increment,
        Func<Action, Func<bool?>?, AccessibilityActionOutcome> submit)
    {
        if (element.EditableRange is not { } range) return AccessibilityActionOutcome.Refused;
        var step = double.IsFinite(range.Step) && range.Step > 0 ? range.Step : 1;
        var next = increment ? Math.Min(range.Value + step, range.Maximum) : Math.Max(range.Value - step, range.Minimum);
        if (increment ? next <= range.Value : next >= range.Value) return AccessibilityActionOutcome.Refused;
        return submit(() => element.SetRange(next), () => element.EditableRange is { } after
            ? increment ? after.Value > range.Value : after.Value < range.Value
            : null);
    }

    private static AccessibilityActionOutcome SetValue(string? value, IAccessibilityActionElement element,
        Func<Action, Func<bool?>?, AccessibilityActionOutcome> submit)
    {
        if (value is null) throw new AccessibilityActionException("invalid-request", "set-value requires a value");
        if (element.EditableRange is { } range)
        {
            if (!double.TryParse(value, NumberStyles.Float, CultureInfo.InvariantCulture, out var wanted) ||
                !(wanted >= range.Minimum && wanted <= range.Maximum))
                throw new AccessibilityActionException("invalid-request",
                    FormattableString.Invariant($"set-value needs a number from {range.Minimum} to {range.Maximum}"));
            return submit(() => element.SetRange(wanted), () => element.EditableRange is { } after
                ? Math.Abs(after.Value - wanted) <= 1e-6 * Math.Max(1, Math.Abs(wanted))
                : null);
        }
        if (element.EditableText is null) return AccessibilityActionOutcome.Refused;
        return submit(() => element.SetText(value), () => element.EditableText is { } after ? after == value : null);
    }

    /// <summary>The action was accepted, so a failed read here only leaves its effect unchecked.</summary>
    private static string Effect(Func<bool?> reached, Func<bool> settle)
    {
        try
        {
            while (true)
            {
                if (reached() is not { } done) return "not-checked";
                if (done) return "observed";
                if (!settle()) return "not-observed";
            }
        }
        catch (Exception e) when (e is ElementNotAvailableException or InvalidOperationException or TimeoutException or COMException)
        {
            return "not-checked";
        }
    }
}

/// <summary>A live UI Automation element. Reads use <c>Current</c>, never the snapshot's cache.</summary>
internal sealed class UiaActionElement(AutomationElement element) : IAccessibilityActionElement
{
    public bool IsEnabled => element.Current.IsEnabled;
    public bool CanInvoke => Pattern<InvokePattern>(InvokePattern.Pattern) is not null;
    public bool CanScrollIntoView => Pattern<ScrollItemPattern>(ScrollItemPattern.Pattern) is not null;
    public bool CanFocus => element.Current.IsKeyboardFocusable;
    public bool HasFocus => element.Current.HasKeyboardFocus;
    public string? ToggleState => Pattern<TogglePattern>(TogglePattern.Pattern)?.Current.ToggleState.ToString();

    public ExpandCollapseState? Expansion =>
        Pattern<ExpandCollapsePattern>(ExpandCollapsePattern.Pattern)?.Current.ExpandCollapseState is { } state &&
        state != ExpandCollapseState.LeafNode ? state : null;

    public bool? IsSelected =>
        Pattern<SelectionItemPattern>(SelectionItemPattern.Pattern)?.Current.IsSelected;

    public string? EditableText =>
        Pattern<ValuePattern>(ValuePattern.Pattern) is { Current: { IsReadOnly: false } current } ? current.Value ?? "" : null;

    public AccessibilityRange? EditableRange =>
        Pattern<RangeValuePattern>(RangeValuePattern.Pattern) is { Current: { IsReadOnly: false } current }
            ? new(current.Value, current.Minimum, current.Maximum, current.SmallChange)
            : null;

    public void Invoke() => Required<InvokePattern>(InvokePattern.Pattern).Invoke();
    public void Toggle() => Required<TogglePattern>(TogglePattern.Pattern).Toggle();
    public void Select() => Required<SelectionItemPattern>(SelectionItemPattern.Pattern).Select();
    public void SetText(string text) => Required<ValuePattern>(ValuePattern.Pattern).SetValue(text);
    public void SetRange(double value) => Required<RangeValuePattern>(RangeValuePattern.Pattern).SetValue(value);
    public void ScrollIntoView() => Required<ScrollItemPattern>(ScrollItemPattern.Pattern).ScrollIntoView();
    public void Focus() => element.SetFocus();

    public void SetExpanded(bool expanded)
    {
        var pattern = Required<ExpandCollapsePattern>(ExpandCollapsePattern.Pattern);
        if (expanded) pattern.Expand(); else pattern.Collapse();
    }

    private T? Pattern<T>(AutomationPattern pattern) where T : BasePattern =>
        element.TryGetCurrentPattern(pattern, out var found) ? (T)found : null;

    private T Required<T>(AutomationPattern pattern) where T : BasePattern =>
        Pattern<T>(pattern) ?? throw new InvalidOperationException("the control no longer offers this pattern");
}

/// <summary>Live elements of the most recent snapshots, by snapshot id and node key.</summary>
internal sealed class AccessibilityElementRetention
{
    internal const int Limit = 4;
    private readonly List<(long Id, IReadOnlyDictionary<string, object> Elements)> snapshots = [];

    public void Store(long id, IReadOnlyDictionary<string, object> elements)
    {
        snapshots.Add((id, elements));
        if (snapshots.Count > Limit) snapshots.RemoveRange(0, snapshots.Count - Limit);
    }

    public void Clear() => snapshots.Clear();

    public object Find(long snapshotId, string nodeKey)
    {
        foreach (var (id, elements) in snapshots)
        {
            if (id != snapshotId) continue;
            return elements.TryGetValue(nodeKey, out var element)
                ? element
                : throw new AccessibilityActionException("stale-node", $"the snapshot has no node {nodeKey}");
        }
        throw new AccessibilityActionException("stale-ref",
            "the snapshot was evicted, detached or replaced by a helper restart");
    }
}

internal static class ForegroundWindow
{
    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint processId);

    public static bool BelongsTo(int processId)
    {
        var window = GetForegroundWindow();
        if (window == IntPtr.Zero) return false;
        GetWindowThreadProcessId(window, out var owner);
        return owner == (uint)processId;
    }
}
