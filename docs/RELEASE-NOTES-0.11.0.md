# Spectre 0.11.0

Spectre 0.11.0 can drive any desktop app, not only Compose and Swing apps on a JVM. It works on the
app's windows and on the accessibility tree that the operating system gives to a screen reader. The app
needs no Spectre code and no changes.

## App sessions

An app session starts an app, or opens one that already runs. You can then find elements, act on them,
and take stills and recordings of a window:

```shell
SESSION=$(spectre launch --app --json -- ./my-app | jq -r .sessionId)

REF=$(spectre find "$SESSION" --role checkbox --name "Receive updates" --json | jq -r '.nodes[0].ref')
spectre act "$SESSION" "$REF" toggle
spectre screenshot "$SESSION" --window 0 --output ./window.png

spectre detach "$SESSION"   # also stops an app that Spectre started
```

- `spectre ps --apps` lists every process with visible windows, and `spectre open --pid <pid>` opens one
  of them. Detaching then leaves the app running.
- `act` runs the app's own accessibility actions, such as `press`, `toggle`, `set-value` and `expand`. It is
  not mouse or key input. The result says whether the app accepted the action and whether Spectre saw the
  effect. Spectre never repeats an action.
- Stills and recordings show only the chosen window, also when another window covers it.
- The MCP server has the same operations, except `launch --app` and `ps --apps`.

App sessions work on macOS, Windows and Linux X11. On Linux Wayland they were tested by hand on GNOME
only: the tree and actions work, but stills and recordings do not. Windows refuses `show-menu`.

An app session refuses `click`, `type`, `press-key`, `capture`, test tags and the `wait-*` commands,
because Spectre cannot prove from outside that they reach the right app or window. For a Compose or Swing
app, `spectre attach` still gives you those. See the [app sessions guide](guide/app-sessions.md).

## macOS permissions

- **A permission given to Spectre Capture Helper now counts.** macOS checks the program that started a
  process, such as a terminal or an IDE. Before, the helper's own permission had no effect there. If that
  program already has the permission, nothing changes.
- **`spectre permissions request` shows numbered steps** beside System Settings: first Screen Recording, then
  Accessibility, which only app sessions need. On macOS 27.3 and later, the second one is **Override System
  Protections**.
- **Commands that read the accessibility tree** report `permission-missing` when macOS allows other apps but
  not the one you asked for.

See [troubleshooting](guide/troubleshooting.md) if Spectre Capture Helper is not in the list.

## Other fixes

- **Linux X11:** a window still or recording no longer shows the windows that cover it, or black in their
  place. This also applies to JUnit evidence and attached sessions.
- **Windows:** a recording is kept when its window closes just after you stop the recording.
- **Windows:** the experimental input coordination no longer fails with `Network is down` when it is used for
  the first time.
- **Windows:** output that a script or another program reads is now always UTF-8. Before, window titles and
  other text outside the system's code page were damaged, also in `--json` output.
- **macOS:** a still taken just after a window opened no longer keeps the size that the window had during its
  opening animation.
- **macOS:** a still or recording no longer fails when another window with the same title has just closed.
- **macOS:** `spectre a11y tree` no longer returns a nearly empty first tree for apps that build it only when
  something reads it. If the tree is still changing after 1.5 s, Spectre prints a notice.

## Upgrading

- **Restart the daemon.** A daemon that still runs from 0.10.0 does not know the new commands. Run
  `spectre daemon kill`. This ends all its sessions.
- **Linux X11 window capture** now needs the X server's Composite and Damage extensions, and the window must
  not be minimized. If no compositor runs and a covered app does not draw its window again, the capture fails.
- **Library API:** nothing was removed. `spectre-recording` can now capture a window by its native id. The new
  types in `dev.sebastiano.spectre.core.app` support the CLI; there is no library API for app sessions yet.
