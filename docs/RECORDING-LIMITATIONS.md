# Recording limitations

## Two recording modes

The `recording` module supports region and window capture. Their limits depend on
the pixel source:

- **Region capture** records a fixed desktop `Rectangle`. It includes every visible pixel
  inside that rectangle, regardless of which window owns it. macOS uses ScreenCaptureKit;
  Windows uses Windows Graphics Capture; Linux Xorg/Xvfb uses GStreamer `ximagesrc`;
  Wayland uses a compositor PipeWire stream. Use a region when no suitable top-level
  OS window is available, such as a `ComposePanel` in an IntelliJ tool window.
- **Window-targeted capture** records a selected OS window. ScreenCaptureKit and Windows
  Graphics Capture read its window surface, even when another window covers it.
  They follow window movement. On GNOME Wayland, Spectre records a Mutter window stream,
  which also reads the window surface and follows it; the crop inside that stream is fixed at
  `start()`, so keep the window's size unchanged. Linux Xorg/Xvfb reads visible
  framebuffer pixels, so the window must remain visible and unobscured.

Backend → mode mapping:

| Backend                       | Mode                                                |
| ----------------------------- | --------------------------------------------------- |
| `FfmpegRecorder`              | Deprecated legacy explicit region capture (`avfoundation`/`gdigrab`/`x11grab`).|
| `FfmpegRegionScreenshotter`   | Deprecated legacy explicit Linux X11 still-image region fallback (`x11grab`).  |
| `LinuxX11Recorder`            | Linux Xorg/Xvfb region and named-window capture via GStreamer `ximagesrc`. |
| `LinuxNativeScreenshotter`    | Linux Xorg/Xvfb screenshots via `ximagesrc`. Linux Wayland region screenshots via the portal monitor stream; window screenshots via GNOME Mutter window streams. |
| `WaylandPortalRecorder`       | Region capture, sourced from the Wayland portal (`SourceType.MONITOR`). |
| `WaylandPortalWindowRecorder` | Refuses window capture because the portal cannot verify the selected window’s identity. |
| `ScreenCaptureKitRecorder`    | Region and window-targeted capture (macOS).         |
| `ScreenCaptureKitScreenshotter` | Window-targeted still screenshots (macOS).         |
| `WindowsGraphicsCaptureRecorder` | Window-targeted and region capture (Windows Graphics Capture). |
| `FfmpegWindowRecorder`        | Deprecated legacy window-targeted (Windows, `gdigrab title=`). |
| `WindowsWindowScreenshotter`  | Window-targeted still screenshots (Windows Graphics Capture helper). |
| `AutoRecorder`                | Routes to the right one based on `TitledWindow?`.   |
| `AutoScreenshotter`           | Routes still screenshots by platform and window.    |

Window recording needs a titled window. A window with no title, such as a Swing `JWindow` popup,
has no `TitledWindow` adapter, so record its owner window or a screen region. Still screenshots
are different: they find an untitled window by its position and size (except on Linux Wayland).
See [Still window screenshots](guide/recording.md#still-window-screenshots).

The following sections explain each platform's limits. See
[Window-targeted capture](#window-targeted-capture) for movement and occlusion behaviour.

## Exact geometry and rounding tolerance

Region and window-crop requests fail when any edge lies outside their capture source. Spectre
does not silently clip a request, move it to the monitor with the largest overlap, stretch a
partial image, or substitute a full-screen capture. Native helpers tolerate at most one pixel at
an edge for coordinate rounding, and report both the requested and source rectangles otherwise.

- X11 validates regions against the root window before starting `ximagesrc`.
- Wayland maps from the selected AWT display into the granted stream, including its position and
  scale; a region on another monitor fails even when the monitors have the same aspect ratio.
- Windows rejects cross-monitor regions and window crops outside their WGC capture item.
- macOS rejects a window-relative crop outside the selected ScreenCaptureKit window.
- Node still capture requires the entire node region to be inside its captured window.

The one-pixel allowance is only a HiDPI edge-rounding tolerance. It is removed from the returned
crop; larger overflow is always an error.


## Wayland restore_token (agent non-interactive runs)

CI and hermetic tests can redirect token storage with:

- `SPECTRE_WAYLAND_RESTORE_TOKEN_DIR` — directory for per-source token files (mode `0700`).
  Monitor+input grants are `wayland-rd-restore-token-rd-monitor-{cursor}`. Window-only
  ScreenCast grants remain `wayland-screencast-restore-token-{key}` (e.g. `…-window-embedded`).
- `SPECTRE_WAYLAND_RESTORE_TOKEN_PATH` — **base path** for separate token files. Spectre
  writes `{basename}-{key}` next to that path (mode `0600`), so keys stay separate. A path
  whose name is already that token's full file name (for example
  `wayland-rd-restore-token-rd-monitor-embedded`) is used as is for that token only. Empty
  values of either variable count as unset. Prefer `DIR` when only the directory needs
  relocation.
- `SPECTRE_WAYLAND_SESSION_DIR` — directory for the long-lived helper lock and unix socket
  (`wayland-session.lock` / `wayland-session.sock`). Defaults to `$XDG_RUNTIME_DIR/spectre`.
  When `XDG_RUNTIME_DIR` is not set, as in Bazel test sandboxes, Spectre uses `/run/user/<uid>`
  if that directory exists and the current user owns it. Spectre passes that directory to the
  helper as `XDG_RUNTIME_DIR`. When `DBUS_SESSION_BUS_ADDRESS` is not set and `<dir>/bus`
  exists, the helper also gets `DBUS_SESSION_BUS_ADDRESS=unix:path=<dir>/bus`.
- `SPECTRE_WAYLAND_DESKTOP_DIR` — override for the installed
  `dev.sebastiano.spectre.desktop` (defaults to `$XDG_DATA_HOME/applications`).

Headless runners without a seated GNOME session do not expose
`org.freedesktop.portal.RemoteDesktop` or `ScreenCast`.
Unit tests check token persistence, reuse, and removal without a live portal.
First consent still needs a real compositor seat and a person to accept the dialog.

## Linux Wayland: consent and helper lifetime

On Linux Wayland, a person must accept the portal consent dialog before Spectre can use
monitor capture or remote input. `spectre permissions request` (or
`WaylandPortalAccess.request()`) opens it and leaves the session helper running;
`spectre permissions check --json` reports `granted`, `sessionActive`, and `tokenStored`
without opening a dialog. Calls reuse the live helper without another picker. Reuse after that
helper stops depends on whether the portal returned a stored restore token. What can require a
new approval:

- The user revokes the grant, or deletes the token file.
- The monitor changes identity. The token names the monitor by vendor, product, and serial,
  and Mutter gives every new virtual monitor a new serial.
- Spectre was used while the approved monitor was not connected. GNOME then removes the screen from
  the stored grant, also after the monitor is connected again.
- The grant covers one monitor. A region on another monitor cannot be captured with it.
- The portal returns no restore token, or rejects a previously stored token when a new helper
  starts. Restore support is compositor- and portal-version-dependent.

On GNOME, window stills, `waitForVisualIdle()` samples, and window recording use Mutter's
`org.gnome.Mutter.ScreenCast` window streams through the session helper. Starting the helper
requires the RemoteDesktop grant, but binding a window needs no separate window-picker grant.
The `spectre-window-identity@sebastiano.dev` GNOME Shell extension authorizes only the
requester's own PID and exact Xwayland XID, then returns a short-lived, one-use token. The
UID/PID-authenticated session connection redeems that token for Mutter's internal window ID and
passes the ID as the actual `uint64` argument to `RecordWindow`; keyboard focus is neither read
nor changed. An absent or invalid token, an absent or ambiguous identity, a missing extension,
or a desktop other than GNOME produces a capture error. Spectre never substitutes a monitor crop.
GNOME shows its screen-sharing indicator in the top bar while window streams run. Each bound
stream lives until its window closes or the session helper's client disconnects.

Settings:

- `SPECTRE_WAYLAND_CONSENT_PROMPT=never` (or `-Dspectre.wayland.consentPrompt=never`) forbids
  any implicit dialog: without a stored grant, capture and input fail at once with the
  `spectre permissions request` fix. The JUnit integration sets it unless the build sets
  either value. `allow` restores the old behaviour.
- `SPECTRE_WAYLAND_CONSENT_TIMEOUT_SECS` sets how long the session helper waits for each
  dialog step (default 60). `spectre permissions request --timeout` sets it for the request.

`spectre-wayland-helper --session` installs `dev.sebastiano.spectre.desktop`. When the
portal exposes `org.freedesktop.host.portal.Registry`, the helper registers that application
before `SelectDevices` and `SelectSources`; older backends that do not expose the interface
continue without registration. It opens **one** RemoteDesktop session for keyboard, pointer,
and monitor access with `persist_mode=2`. When the portal returns a `restore_token`, Spectre
stores it under
`$XDG_STATE_HOME/spectre/` with file mode `0600` and directory mode `0700`.
Use `SPECTRE_WAYLAND_RESTORE_TOKEN_PATH` or `SPECTRE_WAYLAND_RESTORE_TOKEN_DIR` to change the
location. Spectre does not store these tokens under `~/.java/robot/`.

On Wayland, in-process `RobotDriver()`, attach, CLI, and MCP use that helper for input
and monitor capture. The helper holds one session for the user seat.
Parallel JVMs connect to its socket, sharing one Robot portal session.

- **First run without `spectre permissions request`:** If no token exists or the
  compositor rejects it, and implicit dialogs are allowed, the portal shows a
  Share + Remember / Allow remote interaction dialog. A person must accept it.
  If nobody answers within 60 seconds, or the user cancels it, the helper exits with status
  77. The JVM then fails later captures at once with the same error, instead of opening a
  new dialog for each one. A capture that gives up on its own budget first (for example a
  5-second visual-idle sample) leaves the helper and its dialog up; the next capture waits
  on the same helper instead of starting another. A session socket that another process
  brings up in the meantime is still used.
  Release smoke requests the grant during `portal-token-warmup` through the same
  `WaylandPortalAccess.request` and sets `SPECTRE_WAYLAND_RESTORE_TOKEN_DIR` and
  `SPECTRE_WAYLAND_HELPER`. It runs tests with heavy Robot use under `xvfb-run`, even on a
  seated Wayland display.
- **Cursor**: the held RemoteDesktop session is opened with the cursor embedded in the
  stream. A monitor recording that requests `RecordingOptions.captureCursor = false` fails
  instead of silently returning frames with a cursor. Window streams bind the requested cursor
  mode independently.
- **Keys**: helper keyboard mapping covers US letters, digits, modifiers, arrows, Enter,
  Tab, Escape, Delete, Space, and common punctuation. Other AWT `VK_*` codes fail closed.
- **Recovery**: if `$XDG_RUNTIME_DIR/spectre/wayland-session.sock` is stale after a helper
  crash, Spectre unlinks it and starts a new helper. Manual socket deletion is also possible.
- **Coordinates**: pointer motion is translated by the granted stream origin. Fractional
  HiDPI and a monitor other than the restored one can still miss; pick the same screen at
  first consent.
- **Later CLI and agent sessions:** While the helper is live, clients reuse its active
  RemoteDesktop session without another dialog. After a helper restart, dialog-free restoration
  is available only when `tokenStored` is true and the portal accepts the token. Portal tokens
  are single-use; each successful restored `Start` writes the replacement returned by the
  portal. A cancelled dialog, or a successful grant with no returned token, stores no token.
- **Invalidation**: if SelectDevices/SelectSources/Start rejects the token, Spectre clears
  the file, retries interactively once, and fails closed if that retry fails.

X11, macOS, and Windows keep their input and capture paths.
`RobotDriver(robot)` still wraps the supplied `java.awt.Robot`.

## Platform

- **macOS** — ScreenCaptureKit region and window capture through the
  `spectre-recording-macos` helper. Requires the Screen Recording permission. `AutoRecorder`
  no longer falls back to `FfmpegRecorder`/`avfoundation` when that helper artefact is absent
  or when callers set SCK-incompatible options such as a custom `RecordingOptions.codec`.
  `RecordingOptions.screenIndex` is the SCK display index: primary display first, then by
  display frame `minX` and `minY`. The explicit `FfmpegRecorder` remains available only as a
  deprecated legacy backend.
- **Windows** — `spectre-recording-windows` supplies a shared .NET helper for window,
  region, and fullscreen recordings and still window screenshots. It uses Windows
  Graphics Capture and supports x64 and arm64. It does not require ffmpeg. Install
  .NET 8 Desktop Runtime and Windows App Runtime 1.8 for this framework-dependent
  helper. `AutoRecorder.startRegion(...)` fails if the artefact is absent. It also
  fails when `RecordingOptions.codec` or `screenIndex` requests an unsupported
  Windows region option. The deprecated `FfmpegRecorder` remains available for
  explicit legacy use. A Windows build that cannot disable cursor capture fails a no-cursor
  request instead of silently leaving the cursor enabled. The helper also fails if its first
  frame does not arrive within 10 seconds. Windows Graphics Capture delivers a frame only when the captured
  content changes. The helper writes a constant-rate video: it repeats the latest frame
  in each `1 / frameRate` slot until a new frame arrives. So the video lasts as long as
  the recording, including idle time.
- **Linux Xorg/Xvfb sessions** — The helper reads `DISPLAY` and captures through
  GStreamer `ximagesrc`. `LinuxX11Recorder` records fixed regions or a named X11
  window. `LinuxNativeScreenshotter` writes one-frame PNGs through the helper.
  Named-window capture resolves the XID from an exact `WM_NAME` or `_NET_WM_NAME`,
  including characters such as `·`. It then runs `ximagesrc xid=`. An unmatched
  mapped window title makes `start(...)` fail; GStreamer's `xname=` path could
  otherwise record the desktop. Routine validation covers one Ubuntu 22.04 Xorg
  machine and CI under `xvfb-run` without a GPU. Other Xorg window managers and
  distributions have best-effort support, as the README states. Install
  `spectre-recording-linux` and GStreamer for `AutoRecorder` and
  `AutoScreenshotter`. The helper accepts `RecordingOptions.codec = "libx264"` or
  `"x264enc"`. Other codec strings fail at `start(...)` with a targeted error.
  The explicit ffmpeg classes remain deprecated compatibility options.

  **Xvfb validation covers Linux X11 capture only.** CI and release smoke under
  `xvfb-run` use the `ximagesrc` helper path. Validate portal consent, PipeWire capture,
  token reuse, and compositor behaviour on a real Wayland desktop.

  Session detection (#397, #575, #607) keeps an X11 `DISPLAY`, such as Xvfb, in X11 mode.
  Residual `wayland-*` sockets under `XDG_RUNTIME_DIR` never override it.
  An `Xwayland` process serving `DISPLAY` always means Wayland, even when no Wayland
  variable is set. This is the usual case for SSH into a GNOME Wayland seat with
  `DISPLAY=:0`: SSH sets `XDG_SESSION_TYPE=tty` and no `WAYLAND_DISPLAY`.
  When `DISPLAY` is set, inherited `WAYLAND_DISPLAY` or `XDG_SESSION_TYPE=wayland`
  count only with evidence.
  An Xvfb, Xvnc, Xtigervnc, Xephyr, or Xorg process serving `DISPLAY` means X11,
  and so does `xdpyinfo` output without the `XWAYLAND` extension. Otherwise the
  session is Wayland only if the `WAYLAND_DISPLAY` socket exists: `wayland-0` by
  default, resolved under `XDG_RUNTIME_DIR` unless the value is an absolute path.
  With no `DISPLAY`, a residual compositor socket indicates Wayland,
  including SSH sessions into a Wayland host.
  If none of these probes proves a type, Spectre fails and names
  `SPECTRE_CAPTURE_BACKEND=x11|wayland`; it never guesses. A proven Xwayland `DISPLAY` is refused
  by the X11 path even when `x11` was explicitly requested, because successful black capture is
  not a valid result.

  Native Wayland sessions with XWayland are different: Mutter does not expose the composited
  desktop through the XWayland root framebuffer, so root-region `ximagesrc` capture can be black
  except for the cursor. `AutoRecorder` detects Wayland before this backend and routes region
  capture through the portal; do not force the X11 backend in that environment
  (`SPECTRE_CAPTURE_BACKEND=x11` is an escape hatch for nested Xvfb only).
- **Linux Wayland sessions** use `xdg-desktop-portal` ScreenCast and `gst-launch-1.0`.
  The Rust `spectre-wayland-helper` in `spectre-recording-linux` passes the PipeWire
  file descriptor to the encoder. Its source is in `recording/native/linux/`.
  `WaylandPortalRecorder` selects a monitor through `SourceType.MONITOR` and crops to
  the requested rectangle. `AutoRecorder` records a window through a GNOME Mutter window
  stream. The explicit `WaylandPortalWindowRecorder` fails before requesting a portal grant:
  the picker exposes no verifiable window identity.
  `LinuxNativeScreenshotter` uses the same helper for a one-frame PNG.
  The JVM exchanges newline-delimited JSON with the helper over standard streams.
  **Approve once with `spectre permissions request`.** Later calls reuse the portal grant
  through the running session or the stored `restore_token`.
  The helper exists because dbus-java could not decode the Unix file descriptor.
  Rust can pass it to `gst-launch-1.0`; JVM `ProcessBuilder` does not expose the
  required `fcntl(F_SETFD, ...)` control. macOS also uses a separate capture helper.

  Region stills taken by `LinuxNativeScreenshotter.captureRegion()` and the shared Wayland
  session use that session's compositor-provided `Embedded` cursor stream. Consequently, these
  ordinary APIs capture the cursor when the compositor supplies it; they do **not** promise a
  cursor-free image. Default held-session requests send `cursor_mode=Embedded`, matching the
  active session's cursor policy and remaining compatible with released 0.9.0 helpers. The new
  helper also accepts an omitted cursor mode as `Embedded`. Explicit `Hidden` and `Metadata`
  requests fail rather than silently returning pixels with different cursor semantics, because a
  cursor mode cannot be changed after the portal stream is opened. X11 still capture continues to
  request a hidden cursor explicitly.

  Region screenshots require the held helper to return its verified stream-relative crop; the PNG
  dimensions alone cannot prove that the requested pixels were not shifted or clipped. A new
  client therefore rejects a screenshot response from a running 0.9.0 helper instead of inferring
  a crop from the PNG. Upgrade every Spectre client and restart all applications using the held
  session, then run `spectre permissions request` before retrying. Spectre does not terminate the
  old helper while other clients may still hold its grant. Older portals may show a new Share
  picker because the replacement helper needs a new grant.

  **HiDPI / mixed AWT and portal coordinates.** On fractional-scale Wayland, AWT/XWayland
  often reports a larger virtual desktop than the ScreenCast stream. For example,
  AWT may report 2560×1440 while the portal supplies 1536×864. Region capture
  sends the AWT display bounds that contain the requested rectangle. When their
  aspect ratios match, Spectre converts the rectangle into stream pixels. The requested region
  must remain wholly inside that exact stream geometry; Spectre does not clamp overflow.

  Wayland region stills use the same portal grant as video, and window stills use Mutter
  window streams. In unattended SSH/headless runs without a grant, a capture fails with an
  error that names `spectre permissions request`. It never returns a silent blank PNG.

  Public native-desktop evidence covers both supported Ubuntu GNOME baselines:

  - **Ubuntu 22.04, GNOME Shell 42.9:** the public portal advertised RemoteDesktop v1 and
    ScreenCast v4, while the GNOME RemoteDesktop backend advertised v0. The packaged public
    `permissions request` and `permissions check --json` path reported `granted: true` and
    `sessionActive: true`, but `tokenStored: false`. Static and changing Mutter window captures
    decoded successfully, and the live helper reused consent without a second picker. After the
    helper was deliberately stopped, its old socket had no listener; the next permissions
    request displayed a second genuine picker, which was accepted to create a new helper, still
    without a token. See the [live-session and capture run](https://github.com/rock3r/spectre/actions/runs/45749559957/job/139673792065)
    and [helper-restart run](https://github.com/rock3r/spectre/actions/runs/45749559957/job/139673792412).
  - **Ubuntu 24.04, GNOME 46:** the packaged CLI reported `granted: true`,
    `sessionActive: true`, and `tokenStored: true`; a screenshot and recording reused the live
    helper without a second picker. That run did not restart the Noble helper, so it does not by
    itself prove post-restart restoration. See the [Noble packaged-CLI run](https://github.com/rock3r/spectre/actions/runs/45746386387/job/139663371101).

  Separate native Mutter streams also captured two application windows independently while
  focus remained elsewhere, including when both windows had the same title. This validates the
  local, owner-scoped Mutter identity path on these GNOME configurations; it does not establish
  equivalent behaviour for every Wayland compositor or for the explicit portal window path.
  The native `pipewiresrc` `keepalive-time` property, expressed in milliseconds, maintains
  cadence when a target's contents do not change.
  Routine validation does not cover KDE Plasma, sway, wlroots, other distributions,
  or other Ubuntu versions.
  Use `WaylandPortalRecorder` for region capture until a compositor-specific lookup exists.

  **The compositor controls source frame rate.** `videorate` targets
  `RecordingOptions.frameRate`, which defaults to 30.
  It repeats the last frame when the source is slower and drops extra frames when
  the source is faster. Physical GPU-backed desktops in validation sustained 30 fps.
  On Hyper-V or VirtualBox software GPUs, the source delivered about 5–25 fps.
  The MP4 can therefore report 30 fps while visibly repeating frames.
  Those repetitions reflect missing source frames.
  Lower `RecordingOptions.frameRate` to the VM's observed rate if stutter matters.
  A target of 15 fps often works for software-rendered VM GPUs.

## Region capture

- **Region capture records a fixed screen rectangle.** `Recorder.start(...)` sets the
  `Rectangle`; it does not follow window movement. The recording includes whatever
  appears there. For a top-level window, use `ScreenCaptureKitRecorder` or
  `WindowsGraphicsCaptureRecorder`. For an embedded surface with a suitable host window,
  use window capture with a crop.
- **Embedded `ComposePanel` surfaces:** If a top-level `Frame` or `JFrame` hosts the
  panel, call `AutoRecorder.startWindow(window, output, cropInWindow = surfaceBoundsInWindow,
  scaleX = …, scaleY = …)`. Spectre captures the host window and crops to the
  panel. macOS uses `sourceRect`; Windows crops before encoding. Other apps do
  not obscure the captured host window, and capture follows its movement.
  **The v1 crop stays fixed from start.** Moving or resizing the panel can
  misalign frames. Stop and restart to update the crop. Spectre prints a
  stderr warning when a crop is used. Linux X11/Wayland do not implement
  window+crop yet. Use explicit `startRegion(...)` when no suitable host window
  or supported crop backend exists. Region capture has these limits:
  - Anything that visually overlaps the panel appears in the recording, including other windows,
    the menu bar, OS notifications, and floating popups that escape the panel's bounds.
  - The captured region is the panel's screen-space bounds at start. If the host window moves or
    resizes while recording, the panel's pixels drift out of the captured rectangle. The recording
    then contains whatever is under the original rectangle (often empty desktop).
  - Off-screen panels record black frames.

### Window movement and popups under region capture

These movement and popup limits apply to region capture.

- **Window movement isn't followed.** Move the host window after `startRegion(...)` and the
  recording keeps capturing the original screen rectangle. Stop and restart to follow
  the new position.
- **Popups outside the region are clipped.** Compose Desktop's `OnWindow` layer
  uses a separate top-level OS window. The recording excludes its pixels outside
  the selected rectangle. `OnSameCanvas` and `OnComponent` popups remain inside
  panel or window bounds and appear while the panel does.

## Window-targeted capture

`ScreenCaptureKitRecorder` on macOS and `WindowsGraphicsCaptureRecorder` on Windows
capture a selected OS window. They follow these rules:

- **Window movement is followed automatically.** Drag the window across the screen
  while recording and the file keeps capturing its pixels. There is no need to stop and
  restart.
- **Occlusion doesn't matter.** Other windows passing in front of the target window
  do not appear in the recording. The capture reads the target's own backing store,
  not the composited screen.
- **Off-screen target keeps recording.** A window dragged off the visible desktop
  still has its pixels composed, so capture continues. (Compare the region path,
  which would record whatever's now under the original rectangle.)
- **`OnWindow` popups are not captured by the target's recorder**, because the popup
  is a separate OS window with its own title. The recorder targets the original window.
  `OnSameCanvas` and `OnComponent` popups are part of the target window's surface
  and are recorded normally.

`WaylandPortalRecorder` receives a PipeWire stream for a monitor selected by the user.
It crops that stream to the requested region. The source follows the monitor,
independent of any individual window. A window can move within the monitor and remain in the
stream. Moving it to another display removes it from the source.
Popups and movement follow the monitor-region limits described above.

## HiDPI/Retina

- The recorded resolution uses **screen pixels**. A 400×300dp
  region on a 2× display becomes an 800×600 pixel video.
- Still capture follows the same rule, so a `spectre capture` PNG and a recording of the same
  window come out at the same resolution. See
  [Atomic capture — Pixel scale](guide/capture.md#pixel-scale).
- `Rectangle` coordinates passed to `start(...)` are logical AWT screen units (points on macOS),
  while the encoded dimensions are backing pixels. Prefer
  `AutomatorNode.boundsOnScreen`; it already divides by the display scale and adds the Compose
  surface's screen origin. `boundsInWindow` is already in Compose / device pixels (density-scaled)
  and window-relative; manual conversion requires division by the display scale **and** addition
  of the surface/panel screen origin. Dividing alone lands near `(0, 0)` when the window is not at the
  screen origin. Do not multiply by density.

## Permissions and process lifecycle

- The JVM process needs **macOS Screen Recording permission** (`MacOsRecordingPermissions`
  documents the path). Without it, the SCK helper exits during startup and `Recorder.start`
  surfaces an error before returning a handle.
- The macOS console session must be **unlocked**. A locked screen can make Robot
  screenshots or ScreenCaptureKit recordings fail, or produce black/incorrect frames, even
  when Screen Recording TCC is granted. Unlock the display and retry before treating the
  failure as a missing permission.
- `start(...)` launches the encoder or helper before returning.
  Frames then begin reaching the output file. Missing binaries, unsupported codecs,
  permissions, or busy devices make `start(...)` throw.
- Call `RecordingHandle.stop(...)` to flush and finalise the file.
  A successful return guarantees that the output is a non-empty regular file. A helper-reported
  zero size, a missing/empty file, or a helper that had to be killed makes `stop()` throw.
  Exiting the JVM without stop can leave a partial file and an orphaned process.

## JUnit failure-video policy (#206)

`ComposeAutomatorExtension` / `ComposeAutomatorRule` can record video during a test and keep or
delete the file at the end (`FailureVideoPolicy`: `Off` | `OnFailureKeep` | `Always`). See
[JUnit integration — Failure video](guide/junit.md#failure-video).

Recording overhead:

- **Per-OS cost** — the same backends as `AutoRecorder` run while the recorder is active
  (ScreenCaptureKit helper on macOS, Windows Graphics Capture helper on Windows, GStreamer
  X11 / Wayland portal on Linux). CPU, encoder, and helper-process cost scale with test
  length and resolution; capability and permission limits on this page still apply.
- **Disk under `OnFailureKeep`** — a passing test also writes a video file. The wrapper deletes it after
  the recorder stops and finalises. Parallel suites and
  long-running tests can therefore spike disk use during the run even when nothing remains
  after a green suite.
- **Stop before delete** — Spectre always stops the recorder and finalises the file before
  applying keep/delete. A JVM exit without teardown can still leave a partial file and an
  orphaned helper (same as any other `RecordingHandle`; see process lifecycle above).
- **In-process JUnit only** — this policy does not cover agent/attach / CLI `spectre record`
  paths; those remain separate entry points.

## Other recording behaviour

- Cursor capture is configurable via `RecordingOptions.captureCursor` and works under the region
  path. The cursor pixels are baked into the frames; there is no overlay to toggle in
  post-processing.
- Audio capture is intentionally absent — Spectre currently records video only.

## Window-targeted recording

- Window-targeted capture via `ScreenCaptureKitRecorder` is the recommended path for
  top-level `ComposeWindow` surfaces on macOS. It removes the "anything overlapping the
  region appears in the video" class of problems and follows the window across the
  screen. Windows has the equivalent path via `WindowsGraphicsCaptureRecorder`.
- An embedded panel can use host-window capture with a fixed crop on macOS and
  Windows when its `Frame` or `JFrame` has a usable handle. On Linux, or without
  a suitable host window, use explicit region capture.

## Window identity and ambiguity

Native window capture is owner-scoped on every platform. A unique title may be used only together
with the owner process id. Shared or untitled local windows use their on-screen frame; if multiple
owned windows match the same selector, capture fails instead of choosing by Z-order or area.
Spectre never retitles the application under test. Raw Wayland portal window streams do not expose
enough identity to verify the user's selection, so that explicit path fails closed; local GNOME
windows use the verified Mutter window-stream path.
