//! Gives an X11 window its own off-screen pixels while it is captured.
//!
//! Without a compositor, X11 keeps no pixels for the part of a window that another window covers,
//! and `ximagesrc xid=` returns black or stale pixels there. The Composite extension's automatic
//! redirection makes the server store the whole window. It does not change focus, stacking or
//! geometry, and the server ends it when this connection closes, also if the helper is killed.
//!
//! The server asks the app to draw the parts that were covered. Until the app has done so the
//! stored pixels are only its background, so [`OffscreenWindow::redirect`] waits for the drawing.

use anyhow::{anyhow, bail, Context, Result};
use std::time::{Duration, Instant};
use x11rb::connection::Connection;
use x11rb::protocol::composite::{ConnectionExt as _, Redirect};
use x11rb::protocol::damage::{ConnectionExt as _, ReportLevel};
use x11rb::protocol::xproto::{ChangeWindowAttributesAux, ConnectionExt as _, EventMask, Window};
use x11rb::protocol::Event;
use x11rb::rust_connection::RustConnection;
use x11rb::wrapper::ConnectionExt as _;

/// How long an app may take to start drawing the parts of its window that were covered.
const REPAINT_TIMEOUT: Duration = Duration::from_secs(3);
/// The app has finished when it draws nothing for this long.
const QUIET: Duration = Duration::from_millis(100);
/// An app that never stops drawing, such as an animation, is captured after this time.
const MAX_SETTLE: Duration = Duration::from_secs(1);
const POLL: Duration = Duration::from_millis(5);

/// Keeps one window redirected for as long as it lives.
pub struct OffscreenWindow {
    _connection: RustConnection,
}

impl OffscreenWindow {
    /// Redirects [xid] and returns when its pixels are complete.
    pub fn redirect(display_name: Option<&str>, xid: u64) -> Result<Self> {
        let window = Window::try_from(xid).context("X11 window id does not fit in 32 bits")?;
        let display_name = display_name.map(str::trim).filter(|name| !name.is_empty());
        let (connection, _) = x11rb::connect(display_name)
            .context("could not connect to the X server to capture a window off-screen")?;
        connection
            .composite_query_version(0, 4)?
            .reply()
            .context("window capture needs the X server's Composite extension")?;
        connection
            .damage_query_version(1, 1)?
            .reply()
            .context("window capture needs the X server's Damage extension")?;

        // The server reports a visibility change on redirection only if the window was covered.
        connection
            .change_window_attributes(
                window,
                &ChangeWindowAttributesAux::new().event_mask(EventMask::VISIBILITY_CHANGE),
            )?
            .check()
            .map_err(|error| anyhow!("X11 window {xid:#x} cannot be observed: {error}"))?;
        // The server draws the background itself, and reports the whole window as damaged when the
        // damage object is created. The grab keeps the app from drawing until those reports are
        // read, so that they are not mistaken for its drawing.
        connection.grab_server()?;
        let redirected = connection
            .composite_redirect_window(window, Redirect::AUTOMATIC)?
            .check();
        let damage = connection.generate_id()?;
        let watched = connection
            .damage_create(damage, window, ReportLevel::RAW_RECTANGLES)?
            .check();
        connection.sync()?;
        let mut covered = false;
        while let Some(event) = connection.poll_for_event()? {
            covered |= matches!(event, Event::VisibilityNotify(_));
        }
        connection.ungrab_server()?;
        connection.sync()?;
        redirected
            .map_err(|error| anyhow!("X11 window {xid:#x} cannot be redirected: {error}"))?;
        watched.map_err(|error| anyhow!("X11 window {xid:#x} cannot be watched: {error}"))?;

        if covered {
            wait_until_drawn(&connection)
                .with_context(|| format!("capturing covered X11 window {xid:#x}"))?;
        }
        connection.damage_destroy(damage)?;
        connection.sync()?;
        Ok(Self {
            _connection: connection,
        })
    }
}

fn wait_until_drawn(connection: &RustConnection) -> Result<()> {
    let started = Instant::now();
    let mut first = None;
    let mut last = started;
    loop {
        while let Some(event) = connection.poll_for_event()? {
            if matches!(event, Event::DamageNotify(_)) {
                last = Instant::now();
                first.get_or_insert(last);
            }
        }
        match first {
            Some(first) if last.elapsed() >= QUIET || first.elapsed() >= MAX_SETTLE => {
                return Ok(())
            }
            None if started.elapsed() >= REPAINT_TIMEOUT => bail!(
                "the app did not draw the covered part of its window within {REPAINT_TIMEOUT:?}, \
                 so there are no pixels to capture. Uncover the window and try again."
            ),
            _ => std::thread::sleep(POLL),
        }
    }
}
