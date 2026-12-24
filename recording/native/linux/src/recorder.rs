//! End-to-end orchestration for the Wayland recording flow.
//!
//! Sequence:
//!  1. Open a portal screen-cast session ([`portal::open_screen_cast_session`]).
//!  2. Clear `O_CLOEXEC` on the PipeWire FD so it survives `execve(2)`.
//!  3. Build the `gst-launch-1.0` argv (region cropping, encoder choice, output path) and
//!     spawn it with the FD inherited.
//!  4. Spawn a stdin-watcher thread that converts the JVM's `Stop` command into a SIGTERM
//!     to gst-launch (the `-e` flag in the argv turns SIGTERM into End-Of-Stream — clean
//!     mux finalisation, valid mp4).
//!  5. Wait for gst-launch to exit (either via the SIGTERM-EOS path or because it crashed).
//!  6. Emit `Stopped` (with output file size) or `Error` (with cause), then return.

use crate::gst::{build_pipewire_argv, build_x11_recording_argv, X11CaptureTarget};
use crate::portal::{self, DEFAULT_RESPONSE_TIMEOUT};
use crate::protocol::{CaptureBackend, CaptureTarget, Event, StartCommand};
use anyhow::{anyhow, Context, Result};
use nix::fcntl::{fcntl, FcntlArg, FdFlag};
use nix::sys::signal::{kill, Signal};
use nix::unistd::Pid;
use std::io::BufRead;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

/// Hard upper bound on time we'll wait for gst-launch to drain its EOS and exit cleanly
/// after we send SIGTERM. mp4mux's faststart-rewrite pass can take a beat on long
/// recordings, but 30s is comfortably above any realistic capture finalisation time.
const SHUTDOWN_GRACE: Duration = Duration::from_secs(30);

pub(crate) fn finalized_size(path: &std::path::Path) -> Result<u64> {
    let metadata = std::fs::metadata(path)
        .with_context(|| format!("reading finalized recording at {}", path.display()))?;
    anyhow::ensure!(
        metadata.is_file() && metadata.len() > 0,
        "no non-empty recording at {}",
        path.display()
    );
    Ok(metadata.len())
}

pub fn run(start: StartCommand, events: mpsc::Sender<Event>) -> Result<()> {
    match start.backend {
        CaptureBackend::WaylandPortal => run_wayland(start, events),
        CaptureBackend::X11 => run_x11(start, events),
    }
}

fn run_wayland(start: StartCommand, events: mpsc::Sender<Event>) -> Result<()> {
    crate::protocol::require_portal_region(
        start.target,
        &start.source_types,
        start.window_frame.is_some()
            || start.window_title.is_some()
            || start.window_xid.is_some()
            || start.window_owner_pid.is_some(),
    )?;
    // 1. Portal handshake — first call within a session pops the user's "share your screen"
    // dialog. Subsequent calls reuse the grant (persistent restore_token (#188)).
    let session = portal::open_screen_cast_session(
        &start.source_types,
        start.cursor_mode,
        DEFAULT_RESPONSE_TIMEOUT,
    )
    .context("portal handshake")?;

    // 2. Clear O_CLOEXEC on the PipeWire FD. Default-CLOEXEC FDs (the kernel sets it on
    // SCM_RIGHTS-delivered FDs for safety) wouldn't survive ProcessBuilder's exec call,
    // and gst-launch would silently fall back to fd=-1 / default user socket (the failure
    // mode we observed during the JNR-POSIX bake-off, #80 comments).
    let mut flags = FdFlag::from_bits_truncate(
        fcntl(session.pipewire_fd, FcntlArg::F_GETFD).context("fcntl(F_GETFD) on PipeWire FD")?,
    );
    flags.remove(FdFlag::FD_CLOEXEC);
    fcntl(session.pipewire_fd, FcntlArg::F_SETFD(flags))
        .context("fcntl(F_SETFD, !CLOEXEC) on PipeWire FD")?;

    // 3. Translate the AWT-screen region into stream-relative coordinates.
    let stream_relative_region = crate::stream_region::map_awt_region_to_stream(
        start.region,
        session.stream.position,
        session.stream.size,
        start
            .screen_size
            .and_then(crate::stream_region::screen_size_to_region),
    )
    .context("mapping AWT region onto portal stream")?;

    let argv = build_pipewire_argv(
        session.stream.node_id,
        session.pipewire_fd,
        stream_relative_region,
        session.stream.size,
        start.frame_rate,
        matches!(start.cursor_mode, crate::protocol::CursorMode::Embedded),
        &PathBuf::from(&start.output),
        &start.codec,
    )
    .context("building gst-launch argv")?;

    eprintln!(
        "[helper] portal handshake OK: node={} fd={} stream={:?} position={:?} \
         source_type={:?} region-relative={:?}",
        session.stream.node_id,
        session.pipewire_fd,
        session.stream.size,
        session.stream.position,
        session.stream.source_type,
        (
            stream_relative_region.x,
            stream_relative_region.y,
            stream_relative_region.width,
            stream_relative_region.height,
        )
    );
    eprintln!("[helper] spawning: {argv:?}");

    // 4. Spawn gst-launch.
    //
    // FD inheritance is the whole point of running gst-launch as a child of this helper:
    // we already cleared CLOEXEC on the PipeWire FD above, and Command inherits parent FDs
    // by default, so `pipewiresrc fd=N` in the argv finds the granted node.
    //
    // stdio routing is more subtle than "just inherit". gst-launch writes its progress
    // narrative to stdout — `Setting pipeline to PAUSED ...`, `Setting pipeline to PLAYING
    // ...`, `Got EOS from element ...`, etc. If we let that flow on the inherited stdout
    // it lands on _our_ stdout pipe, which is the newline-delimited JSON channel to the
    // JVM. The JVM's deserializer chokes on the first non-`{` line and bails the whole
    // recording — observed empirically against gst-launch 1.20 on Ubuntu 22.04 mutter.
    //
    // Fix: redirect the child's stdout to a duplicate of _our_ stderr fd, so gst's progress
    // output flows to helper stderr instead. Gradle's smoke runner surfaces helper stderr
    // verbatim, so we keep the diagnostic output visible without polluting the protocol
    // channel. Child stderr stays as plain `inherit()` — gst's actual error messages also
    // come through the same way.
    let gst_stdout_target: OwnedFd = unsafe {
        // dup() returns a brand-new fd referring to the same open file description as our
        // stderr. Passing it via `Stdio::from(OwnedFd)` lets std's spawn machinery dup2()
        // it onto fd 1 in the child and then close the original — exactly what we want.
        let raw = nix::unistd::dup(std::io::stderr().as_raw_fd())
            .context("dup(stderr) so gst-launch stdout can redirect to helper stderr")?;
        OwnedFd::from_raw_fd(raw)
    };
    let mut encoder = Command::new(&argv[0]);
    encoder
        .args(&argv[1..])
        .stdin(Stdio::null())
        .stdout(Stdio::from(gst_stdout_target))
        .stderr(Stdio::inherit());
    guard_encoder_with_parent_lifetime(&mut encoder);
    let mut child = encoder
        .spawn()
        .with_context(|| format!("spawning gst-launch from argv: {argv:?}"))?;
    let gst_pid = child.id();
    let started_at = Instant::now();

    // Emit the `started` event so the JVM's start() can return its RecordingHandle.
    let _ = events.send(Event::Started {
        node_id: session.stream.node_id,
        stream_size: [session.stream.size.0, session.stream.size.1],
        stream_position: [session.stream.position.0, session.stream.position.1],
        gst_pid,
    });

    // 5. Stop watcher: spawn a thread that reads the next JSON line from stdin and, on
    // `Command::Stop`, sends SIGINT to gst-launch. Any other command (or EOF before Stop)
    // is treated as an abort signal — same SIGINT, same finalisation path. The thread also
    // records the timestamp when it sent the signal, which step 6's wait loop uses to
    // bound the post-shutdown grace period (and ONLY the post-shutdown grace — see below).
    //
    // Why SIGINT and not SIGTERM: gst-launch's `-e` flag only catches SIGINT (the Ctrl-C
    // path) and routes it through the EOS-finalisation handler. SIGTERM is force-quit and
    // bypasses `-e` entirely — empirically observed on gst-launch 1.20 (Ubuntu 22.04):
    // SIGTERM exits the process with `unix_wait_status(15)` and leaves the mp4 file at
    // 0 bytes because mp4mux never gets to write the moov atom (which `faststart=true`
    // buffers in memory and emits only on EOS). SIGINT is the documented graceful-stop
    // path for `-e`; gst-launch handles it, sends EOS into the pipeline, mp4mux drains
    // and finalises, and we get a valid file.
    let sigint_sent_at: Arc<Mutex<Option<Instant>>> = Arc::new(Mutex::new(None));
    let sigint_sent_at_for_thread = Arc::clone(&sigint_sent_at);
    let _stop_thread = thread::Builder::new()
        .name("stop-watcher".into())
        .spawn(move || {
            let stdin = std::io::stdin();
            let mut line = String::new();
            // Block on stdin. When the JVM writes `{"command":"stop"}\n`, we trigger SIGINT.
            // EOF on stdin is also treated as Stop — the JVM hung up, finalise what we have.
            let _ = stdin.lock().read_line(&mut line);
            let _ = kill(Pid::from_raw(gst_pid as i32), Signal::SIGINT);
            *sigint_sent_at_for_thread.lock().unwrap() = Some(Instant::now());
        })
        .context("spawning stop-watcher thread")?;

    // 6. Wait for gst-launch.
    //
    // The recording itself can run for arbitrarily long — there is no upper bound on how
    // long the JVM keeps the RecordingHandle alive before calling stop(). So the wait loop
    // sleeps unconditionally until either gst-launch exits on its own (crash, plugin
    // error, PipeWire daemon bounce) OR the stop-watcher sends SIGINT.
    //
    // ONLY after SIGINT has been sent does the SHUTDOWN_GRACE deadline start counting.
    // gst-launch's EOS drain + mp4mux finalisation should take well under a second on
    // realistic recordings; SHUTDOWN_GRACE is the budget for the worst case. If gst is
    // stuck past the grace period, escalate to SIGKILL — the file is already lost in
    // that case (no clean EOS), so saving the helper from hanging takes priority.
    //
    // Bug #82 history: the previous version computed `escalate_at` at spawn time, so any
    // recording lasting longer than SHUTDOWN_GRACE got force-killed mid-stream. Bugbot
    // caught it on the first pass.
    //
    // Note: we deliberately don't `join()` the stop-watcher thread on the way out. If
    // gst-launch exits on its own (e.g. crash) before any Stop arrives, the thread is
    // still blocked on `read_line` and `join()` would deadlock the helper. Detaching the
    // thread is fine: it's reading our own stdin, so when the helper process exits the
    // descriptor is closed and the thread either reads EOF and exits, or gets killed by
    // process teardown. Either way the thread doesn't outlive the helper.
    let exit = loop {
        match child.try_wait().context("polling gst-launch exit")? {
            Some(status) => {
                break status;
            }
            None => {
                let sigint_at = *sigint_sent_at.lock().unwrap();
                if let Some(sent_at) = sigint_at {
                    if sent_at.elapsed() > SHUTDOWN_GRACE {
                        let _ = child.kill();
                        let _ = child.wait();
                        return Err(anyhow!(
                            "gst-launch did not exit within {:?} of SIGINT — output at {} is in \
                             an undefined state.",
                            SHUTDOWN_GRACE,
                            start.output,
                        ));
                    }
                }
                thread::sleep(Duration::from_millis(50));
            }
        }
    };
    let elapsed = started_at.elapsed();

    // 7. Surface the outcome. The expected happy-path is exit code 0: gst-launch caught our
    // SIGINT (because `-e` is set), sent EOS into the pipeline, drained, finalised the mp4,
    // exited cleanly. Any other code means something went wrong (encoder error, plugin
    // missing, PipeWire daemon bounce, the user pulled the rug). We do NOT special-case
    // signal-killed status: with `-e` + SIGINT the EOS path always exits cleanly, and a
    // signal-kill exit (where `ExitStatus::code()` returns `None`, NOT `Some(128+signum)`
    // — that's a Bash convention, not a Rust one) means the EOS-finalisation didn't happen
    // and the mp4 is broken.
    let success = exit.success();
    if !success {
        let _ = events.send(Event::Error {
            kind: "EncoderCrashed".into(),
            message: format!(
                "gst-launch exited with status {exit:?} after {elapsed:?}. Common causes: \
                 PipeWire daemon disconnect, encoder error (out of memory, codec missing), \
                 disk full, output path on a read-only filesystem. Check the gst-launch log \
                 for details."
            ),
        });
        return Ok(()); // Don't double-report — the Error event is the canonical signal.
    }

    let output_size_bytes = finalized_size(start.output.as_ref())?;
    let _ = events.send(Event::Stopped { output_size_bytes });

    // session is dropped here — drops the D-Bus connection, releases the portal grant.
    drop(session);
    Ok(())
}

/// Make the encoder a kernel-owned child of the helper for its entire lifetime.
///
/// `PR_SET_PDEATHSIG` alone has a small race: the helper can die after `fork()` but before the
/// child calls `prctl()`. Comparing the post-`prctl` parent with the parent captured before spawn
/// closes that window; the child exits before `exec()` if ownership was already lost.
fn guard_encoder_with_parent_lifetime(command: &mut Command) {
    let expected_parent = std::process::id() as nix::libc::pid_t;
    unsafe {
        command.pre_exec(move || {
            if nix::libc::prctl(nix::libc::PR_SET_PDEATHSIG, nix::libc::SIGKILL) == -1 {
                return Err(std::io::Error::last_os_error());
            }
            if nix::libc::getppid() != expected_parent {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    "recording helper exited while spawning encoder",
                ));
            }
            Ok(())
        });
    }
}

fn run_x11(start: StartCommand, events: mpsc::Sender<Event>) -> Result<()> {
    if start.target == CaptureTarget::Region {
        crate::x11_window::validate_region_in_root(start.display_name.as_deref(), start.region)
            .context("validating X11 region before starting ximagesrc")?;
    }
    crate::x11_window::reject_xwayland_display(start.display_name.as_deref())?;
    // Held until the encoder has exited, so the window keeps its own pixels.
    let mut _offscreen = None;
    let (target, stream_size, stream_position) = match start.target {
        CaptureTarget::Region => (
            X11CaptureTarget::Region {
                display_name: start.display_name.clone(),
                region: start.region,
            },
            [
                start.region.width.max(0) as u32,
                start.region.height.max(0) as u32,
            ],
            [start.region.x, start.region.y],
        ),
        CaptureTarget::Window => {
            let resolved = match (
                start.window_title.clone(),
                start.window_frame,
                start.window_xid,
            ) {
                (Some(title), None, None) => crate::x11_window::find_window_by_title(
                    start.display_name.as_deref(),
                    &title,
                    start.window_owner_pid,
                )
                .with_context(|| format!("resolving X11 window title {title:?}"))?,
                (None, Some(frame), None) => crate::x11_window::find_window_by_frame(
                    start.display_name.as_deref(),
                    frame,
                    start.window_owner_pid,
                )
                .context("resolving X11 recording window by frame")?,
                (None, None, Some(xid)) => {
                    crate::x11_window::resolve_xid_window(start.display_name.as_deref(), xid)
                        .with_context(|| format!("resolving X11 window_xid {xid:#x}"))?
                }
                _ => anyhow::bail!(
                    "X11 window recording requires exactly one of window_title, window_frame or window_xid"
                ),
            };
            eprintln!(
                "[helper] resolved X11 window xid=0x{:x} size={}x{}",
                resolved.xid, resolved.width, resolved.height
            );
            _offscreen = Some(crate::x11_offscreen::OffscreenWindow::redirect(
                start.display_name.as_deref(),
                resolved.xid,
            )?);
            (
                X11CaptureTarget::Window {
                    display_name: start.display_name.clone(),
                    xid: resolved.xid,
                },
                [resolved.width, resolved.height],
                [0, 0],
            )
        }
    };
    let argv = build_x11_recording_argv(
        target,
        start.frame_rate,
        matches!(start.cursor_mode, crate::protocol::CursorMode::Embedded),
        &PathBuf::from(&start.output),
        &start.codec,
    )
    .context("building X11 gst-launch argv")?;
    eprintln!(
        "[helper] X11 capture argv ready: target={:?} region=({}, {}, {}, {})",
        start.target, start.region.x, start.region.y, start.region.width, start.region.height
    );
    eprintln!("[helper] spawning: {argv:?}");
    run_gst_lifecycle(
        argv,
        start.output,
        events,
        Event::Started {
            node_id: 0,
            stream_size,
            stream_position,
            gst_pid: 0,
        },
    )
}

fn run_gst_lifecycle(
    argv: Vec<String>,
    output: String,
    events: mpsc::Sender<Event>,
    started_template: Event,
) -> Result<()> {
    let gst_stdout_target: OwnedFd = unsafe {
        let raw = nix::unistd::dup(std::io::stderr().as_raw_fd())
            .context("dup(stderr) so gst-launch stdout can redirect to helper stderr")?;
        OwnedFd::from_raw_fd(raw)
    };
    let mut encoder = Command::new(&argv[0]);
    encoder
        .args(&argv[1..])
        .stdin(Stdio::null())
        .stdout(Stdio::from(gst_stdout_target))
        .stderr(Stdio::inherit());
    guard_encoder_with_parent_lifetime(&mut encoder);
    let mut child = encoder
        .spawn()
        .with_context(|| format!("spawning gst-launch from argv: {argv:?}"))?;
    let gst_pid = child.id();
    let started_at = Instant::now();

    let _ = match started_template {
        Event::Started {
            node_id,
            stream_size,
            stream_position,
            ..
        } => events.send(Event::Started {
            node_id,
            stream_size,
            stream_position,
            gst_pid,
        }),
        _ => unreachable!("started_template must be Event::Started"),
    };

    let sigint_sent_at: Arc<Mutex<Option<Instant>>> = Arc::new(Mutex::new(None));
    let sigint_sent_at_for_thread = Arc::clone(&sigint_sent_at);
    let _stop_thread = thread::Builder::new()
        .name("stop-watcher".into())
        .spawn(move || {
            let stdin = std::io::stdin();
            let mut line = String::new();
            let _ = stdin.lock().read_line(&mut line);
            let _ = kill(Pid::from_raw(gst_pid as i32), Signal::SIGINT);
            *sigint_sent_at_for_thread.lock().unwrap() = Some(Instant::now());
        })
        .context("spawning stop-watcher thread")?;

    let exit = loop {
        match child.try_wait().context("polling gst-launch exit")? {
            Some(status) => break status,
            None => {
                let sigint_at = *sigint_sent_at.lock().unwrap();
                if let Some(sent_at) = sigint_at {
                    if sent_at.elapsed() > SHUTDOWN_GRACE {
                        let _ = child.kill();
                        let _ = child.wait();
                        return Err(anyhow!(
                            "gst-launch did not exit within {:?} of SIGINT — output at {} is in \
                             an undefined state.",
                            SHUTDOWN_GRACE,
                            output,
                        ));
                    }
                }
                thread::sleep(Duration::from_millis(50));
            }
        }
    };
    let elapsed = started_at.elapsed();
    if !exit.success() {
        let _ = events.send(Event::Error {
            kind: "EncoderCrashed".into(),
            message: format!(
                "gst-launch exited with status {exit:?} after {elapsed:?}. Common causes: \
                 PipeWire/X11 source disconnect, encoder error (out of memory, codec missing), \
                 disk full, output path on a read-only filesystem. Check the gst-launch log \
                 for details."
            ),
        });
        return Ok(());
    }

    let output_size_bytes = finalized_size(output.as_ref())?;
    let _ = events.send(Event::Stopped { output_size_bytes });
    Ok(())
}

#[cfg(test)]
mod lifecycle_tests {
    use super::guard_encoder_with_parent_lifetime;
    use std::os::fd::FromRawFd;
    use std::os::unix::process::ExitStatusExt;
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    #[test]
    fn killing_helper_kills_and_reaps_real_encoder_child() {
        unsafe {
            assert_eq!(nix::libc::prctl(nix::libc::PR_SET_CHILD_SUBREAPER, 1), 0);
        }
        let mut pid_pipe = [0; 2];
        assert_eq!(unsafe { nix::libc::pipe(pid_pipe.as_mut_ptr()) }, 0);

        let helper_pid = unsafe { nix::libc::fork() };
        assert!(helper_pid >= 0, "forking real helper fixture failed");
        if helper_pid == 0 {
            unsafe { nix::libc::close(pid_pipe[0]) };
            let mut encoder = Command::new("sleep");
            encoder
                .arg("300")
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            guard_encoder_with_parent_lifetime(&mut encoder);
            let child = encoder.spawn().expect("spawning encoder stand-in");
            let bytes = child.id().to_ne_bytes();
            assert_eq!(
                unsafe { nix::libc::write(pid_pipe[1], bytes.as_ptr().cast(), bytes.len(),) },
                bytes.len() as isize
            );
            // Both processes now exist. The fixture deliberately never emits Started: this is
            // the interrupted-start window exercised by the JVM cancellation path.
            loop {
                unsafe { nix::libc::pause() };
            }
        }

        unsafe { nix::libc::close(pid_pipe[1]) };
        let mut reader = unsafe { std::fs::File::from_raw_fd(pid_pipe[0]) };
        let mut bytes = [0; std::mem::size_of::<u32>()];
        std::io::Read::read_exact(&mut reader, &mut bytes).expect("reading encoder PID");
        let encoder_pid = u32::from_ne_bytes(bytes) as nix::libc::pid_t;
        assert_eq!(
            unsafe { nix::libc::kill(helper_pid, nix::libc::SIGKILL) },
            0
        );

        let mut helper_status = 0;
        assert_eq!(
            unsafe { nix::libc::waitpid(helper_pid, &mut helper_status, 0) },
            helper_pid
        );
        assert!(std::process::ExitStatus::from_raw(helper_status).signal() == Some(9));

        let deadline = Instant::now() + Duration::from_secs(2);
        loop {
            let mut encoder_status = 0;
            let reaped =
                unsafe { nix::libc::waitpid(encoder_pid, &mut encoder_status, nix::libc::WNOHANG) };
            if reaped == encoder_pid {
                assert_eq!(
                    std::process::ExitStatus::from_raw(encoder_status).signal(),
                    Some(9)
                );
                break;
            }
            assert_eq!(
                reaped, 0,
                "encoder stand-in disappeared without being reaped"
            );
            assert!(
                Instant::now() < deadline,
                "encoder stand-in survived helper SIGKILL"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}
