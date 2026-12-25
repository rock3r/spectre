# App sessions

An app session drives an app from outside, with no JVM and no code in the app. Use it for Rust,
C++, Swift and other apps that Spectre cannot attach to. It works on the app's windows and on the
accessibility tree that the operating system gives to a screen reader.

For a Compose or Swing app on a JVM, [attach](agent.md) instead. An attached session has the
Compose semantics, waits and real input, which an app session does not have.

## Example

```shell
# Start an app that Spectre stops again on detach …
SESSION=$(spectre launch --app --json -- ./my-app | jq -r .sessionId)
# … or open an app that already runs. Detaching leaves it running.
spectre ps --apps
SESSION=$(spectre open --pid 12345 --json | jq -r .sessionId)

spectre windows "$SESSION"
spectre a11y tree --session "$SESSION"

REF=$(spectre find "$SESSION" --role checkbox --name "Receive updates" --json | jq -r '.nodes[0].ref')
spectre act "$SESSION" "$REF" toggle

spectre screenshot "$SESSION" --window 0 --output ./window.png
spectre record start "$SESSION" --window 0 --output ./window.mp4
spectre record stop "$SESSION"

spectre detach "$SESSION"
```

`open --window` limits the session to one window. It takes an index, `title:<exact title>` or
`id:<native id>` from `windows`. If a title matches more than one window, the command fails and lists them.

A session numbers windows in the order it first saw them, so an index stays with its window when another
one comes to the front. When a window closes, the ones after it move up, so run `windows` again. While
macOS captures a window, `windows` also lists a small system window titled `Window` for it.

The MCP server has the same operations: `open`, `windows`, `accessibility_tree` with `session_id`,
`find`, `act`, `screenshot`, `record_start`, `record_stop` and `detach`. `launch --app` and
`ps --apps` are CLI commands only.

## Find a node and act on it

`find` takes `--id`, `--role`, `--name`, `--state` and `--window`, and returns every match. `--id` is
the platform id, which can occur more than once. Each node in the result, and in `a11y tree --session`,
has two handles:

- `key` shows where the node is in this one snapshot.
- `ref` names the live element. `act` needs a `ref`; it does not take a key.

A `ref` works until its session is detached, its helper restarts, or four newer snapshots were taken in
the session. After that `act` fails with `stale-ref`. If the element itself is gone, it fails with
`stale-node`. In both cases, run `find` again.

An app can give a new element the identity of an old one, for example when a list row is replaced.
Spectre cannot see that from outside, so run `find` again after the UI has changed.

## Actions

| Action | Effect that Spectre checks |
| --- | --- |
| `press` | Not checked. On Windows, selecting a radio button or tab is checked. |
| `toggle` | The state changed. |
| `focus` | The element has accessibility focus. |
| `set-value <value>` | The value equals the argument. |
| `increment`, `decrement` | The value moved in that direction. |
| `expand`, `collapse` | The element is open or closed as requested. |
| `scroll-into-view`, `show-menu` | Not checked. |

These are accessibility actions, not mouse or key input. They run the app's own handler for the action.
Each result has three parts:

- **`submission`**: `complete` means that the app accepted the action. `none` means that nothing was
  sent, because the element is disabled or does not offer the action. `unknown` means that the app did
  not answer in time, so the action may still happen.
- **`effect`**: `observed`, `not-observed` or `not-checked`.
- **`sideEffects`**: for example `activation`, when the action brought the app to the front.

`act` exits with 0 when `submission` is `none`, so check the field. Spectre never repeats an action.

## What works on each system

| | macOS | Windows | Linux X11 | Linux Wayland (GNOME) |
| --- | --- | --- | --- | --- |
| Windows of the app | Yes | Yes | Yes | Only windows on the accessibility bus |
| Tree and `find` | Yes | Yes | Yes | Yes, with bounds relative to the window |
| `act` | Yes | Yes, except `show-menu` | Yes | Yes |
| Still and recording of a window | Yes | Yes | Yes | No |

The [capability matrix](capability-matrix.md#app-sessions) lists what CI checks. The app decides which
actions an element offers. Apps that use AccessKit do not offer `expand`, `collapse`,
`scroll-into-view` or `set-value` on a text field on Linux.

A still shows only the chosen window, also when another window covers it. It never falls back to a
crop of the desktop. On Windows and macOS it includes the window's border. On Linux X11 it shows the
content area.

These operations are refused with `unsupported-for-session` or `unsupported-for-binding`:

- **`click`, `type`, `press-key` and other real input.** Spectre cannot prove that another app would
  receive it.
- **`capture`.** No system lets Spectre prove that the pixels and the tree belong to the same window.
  Use `screenshot` and `a11y tree` separately.
- **`tree`, a test tag and the `wait-*` commands.** They need an attached session.

## Permissions

| System | Needed |
| --- | --- |
| macOS | Accessibility for the tree and actions, and Screen Recording for stills and recordings. Both are for **Spectre Capture Helper**. On macOS 27.3 and later, choose **Override System Protections** for it, so that it can control any app. `spectre permissions request` guides you through both; `spectre permissions check` reports Screen Recording only. |
| Windows | None. An app that runs as administrator cannot be read from a normal session. |
| Linux | Accessibility must be on in the desktop session. |

On macOS, some apps build their tree only when something reads it, and drop it again after a pause.
Spectre waits up to 1.5 s, within `--timeout-ms`, for such a tree to stop changing. If it is still changing,
`a11y tree` and `find` print `notice: The accessibility tree may be incomplete`. Read it again.

On Linux, `a11y tree --allow-accessibility-enable` can switch accessibility on for one read. That is not
enough for `act`: apps that use AccessKit drop their elements when it is switched off again, and `act`
fails with `stale-node`. Switch it on for the whole desktop session instead.
