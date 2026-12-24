//! One-shot screenshot orchestration for Linux capture sources.

use crate::gst::{build_pipewire_png_argv, build_x11_png_argv, X11CaptureTarget};
use crate::portal::{self, DEFAULT_RESPONSE_TIMEOUT};
use crate::protocol::{CaptureBackend, CaptureTarget, Event, ScreenshotCommand, SourceType};
use crate::x11_offscreen::OffscreenWindow;
use crate::x11_window::X11WindowSelector;
use anyhow::{Context, Result};
use nix::fcntl::{fcntl, FcntlArg, FdFlag};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::io::RawFd;
use std::path::PathBuf;
use std::process::{Command, ExitStatus, Stdio};
use std::sync::mpsc;
use std::time::Duration;

const SCREENSHOT_TIMEOUT: Duration = Duration::from_secs(30);

pub fn run(command: ScreenshotCommand, events: mpsc::Sender<Event>) -> Result<()> {
    let output = PathBuf::from(&command.output);
    match command.backend {
        CaptureBackend::X11 => {
            crate::x11_window::reject_xwayland_display(command.display_name.as_deref())?;
            // Held until the pipeline has finished, so the window keeps its own pixels.
            let (argv, _offscreen) = build_x11_screenshot_argv(&command, &output)?;
            run_gst_oneshot(&argv)
                .with_context(|| format!("running screenshot pipeline: {argv:?}"))?;
        }
        CaptureBackend::WaylandPortal => {
            run_wayland_screenshot(&command, &output)?;
        }
    };
    let output_size_bytes = std::fs::metadata(&command.output)
        .with_context(|| format!("{:?} screenshot output was not written", command.backend))?
        .len();
    let _ = events.send(Event::ScreenshotSaved {
        output_size_bytes,
        capture_region: None,
    });
    Ok(())
}

fn build_x11_screenshot_argv(
    command: &ScreenshotCommand,
    output: &PathBuf,
) -> Result<(Vec<String>, Option<OffscreenWindow>)> {
    let mut offscreen = None;
    let capture_cursor = matches!(
        command.cursor_mode,
        Some(crate::protocol::CursorMode::Embedded)
    );
    if command.target == CaptureTarget::Region {
        crate::x11_window::validate_region_in_root(command.display_name.as_deref(), command.region)
            .context("validating X11 screenshot region before starting ximagesrc")?;
    }
    let target = match command.target {
        CaptureTarget::Region => X11CaptureTarget::Region {
            display_name: command.display_name.clone(),
            region: command.region,
        },
        CaptureTarget::Window => {
            let display_name = command.display_name.as_deref();
            let resolved = match crate::x11_window::x11_window_selector(command)? {
                X11WindowSelector::Title(title) => {
                    crate::x11_window::find_window_by_title(display_name, &title, command.window_owner_pid)
                        .with_context(|| format!("resolving X11 window title {title:?}"))?
                }
                X11WindowSelector::Frame { frame, owner_pid } => {
                    crate::x11_window::find_window_by_frame(display_name, frame, owner_pid)
                        .context("resolving untitled X11 window by frame")?
                }
                X11WindowSelector::Xid(xid) => {
                    crate::x11_window::resolve_xid_window(display_name, xid)
                        .with_context(|| format!("resolving X11 window_xid {xid:#x}"))?
                }
            };
            eprintln!(
                "[helper] resolved X11 screenshot window xid=0x{:x} size={}x{}",
                resolved.xid, resolved.width, resolved.height
            );
            offscreen = Some(OffscreenWindow::redirect(display_name, resolved.xid)?);
            X11CaptureTarget::Window {
                display_name: command.display_name.clone(),
                xid: resolved.xid,
            }
        }
    };
    Ok((build_x11_png_argv(target, capture_cursor, output)?, offscreen))
}

fn run_wayland_screenshot(command: &ScreenshotCommand, output: &PathBuf) -> Result<()> {
    crate::protocol::require_portal_region(
        command.target,
        &command.source_types,
        command.window_frame.is_some()
            || command.window_title.is_some()
            || command.window_xid.is_some()
            || command.window_owner_pid.is_some(),
    )?;
    let source_types = if command.source_types.is_empty() {
        vec![SourceType::Monitor]
    } else {
        command.source_types.clone()
    };
    let session = portal::open_screen_cast_session(
        &source_types,
        command
            .cursor_mode
            .unwrap_or(crate::protocol::CursorMode::Hidden),
        DEFAULT_RESPONSE_TIMEOUT,
    )
    .context("portal screenshot handshake")?;
    capture_from_stream(&session.stream, session.pipewire_fd, command, output)?;
    drop(session);
    Ok(())
}

pub(crate) fn capture_from_stream(
    stream: &portal::StreamMetadata,
    pipewire_fd: i32,
    command: &ScreenshotCommand,
    output: &PathBuf,
) -> Result<crate::protocol::Region> {
    clear_cloexec(pipewire_fd).context("allowing PipeWire FD inheritance")?;
    let stream_relative_region = crate::stream_region::map_awt_region_to_stream(
        command.region,
        stream.position,
        stream.size,
        command
            .screen_size
            .and_then(crate::stream_region::screen_size_to_region),
    )
    .context("mapping AWT screenshot region onto portal stream")?;
    let argv = build_pipewire_png_argv(
        stream.node_id,
        pipewire_fd,
        stream_relative_region,
        stream.size,
        output,
    )?;
    run_gst_oneshot(&argv)
        .with_context(|| format!("running Wayland screenshot pipeline: {argv:?}"))?;
    Ok(stream_relative_region)
}

fn clear_cloexec(fd: RawFd) -> Result<()> {
    let mut flags =
        FdFlag::from_bits_truncate(fcntl(fd, FcntlArg::F_GETFD).context("fcntl(F_GETFD)")?);
    flags.remove(FdFlag::FD_CLOEXEC);
    fcntl(fd, FcntlArg::F_SETFD(flags)).context("fcntl(F_SETFD, !CLOEXEC)")?;
    Ok(())
}

pub(crate) fn run_gst_oneshot(argv: &[String]) -> Result<()> {
    let gst_stdout_target: OwnedFd = unsafe {
        let raw = nix::unistd::dup(std::io::stderr().as_raw_fd())
            .context("dup(stderr) so gst-launch stdout can redirect to helper stderr")?;
        OwnedFd::from_raw_fd(raw)
    };
    let mut child = Command::new(&argv[0])
        .args(&argv[1..])
        .stdin(Stdio::null())
        .stdout(Stdio::from(gst_stdout_target))
        .stderr(Stdio::inherit())
        .spawn()
        .with_context(|| format!("spawning gst-launch from argv: {argv:?}"))?;
    let exit = child
        .wait_timeout_like(SCREENSHOT_TIMEOUT)
        .context("waiting for screenshot gst-launch to exit")?;
    let Some(exit) = exit else {
        let _ = child.kill();
        let _ = child.wait();
        anyhow::bail!(
            "gst-launch did not exit within {:?} while capturing screenshot",
            SCREENSHOT_TIMEOUT
        );
    };
    if !exit.success() {
        anyhow::bail!("gst-launch screenshot pipeline exited with status {exit:?}");
    }
    Ok(())
}

trait ChildWaitTimeout {
    fn wait_timeout_like(&mut self, timeout: Duration) -> Result<Option<ExitStatus>>;
}

impl ChildWaitTimeout for std::process::Child {
    fn wait_timeout_like(&mut self, timeout: Duration) -> Result<Option<ExitStatus>> {
        let start = std::time::Instant::now();
        loop {
            if let Some(exit) = self.try_wait()? {
                return Ok(Some(exit));
            }
            if start.elapsed() > timeout {
                return Ok(None);
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}
