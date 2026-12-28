//! `xdg-desktop-portal` ScreenCast client.
//!
//! Drives the four-call portal flow synchronously:
//!  1. `CreateSession` → wait for `Response` signal → extract session_handle
//!  2. `SelectSources` → wait for Response → confirm response_code 0
//!  3. `Start` → wait for Response → extract streams (node_id, position, size)
//!  4. `OpenPipeWireRemote` → returns the PipeWire FD directly (no Request/Response pattern)
//!
//! The first three calls follow the portal's documented async pattern: each method returns a
//! Request object path immediately, and the actual result lands later as a `Response` signal
//! on that path. We pre-compute the Request path from the calling connection's unique name
//! and a per-call `handle_token` (so we can subscribe to the signal _before_ making the call,
//! avoiding the race where the portal could deliver the Response between the method return
//! and our handler registration). `OpenPipeWireRemote` is special: it's a "private fd" call
//! that doesn't go through the Request mechanism — the response carries the FD inline.
//!
//! Why dbus-rs (sync) and not zbus (async): zbus's recent versions pull transitive deps
//! that bumped to edition2024 (Rust 1.85+), but our toolchain floor is 1.75 (Ubuntu 22.04
//! jammy-backports). dbus-rs has been stable since 2018 with a tiny, predictable dep tree.
//! See the Cargo.toml comment for the longer story.

use crate::protocol::{CursorMode, SourceType};
use anyhow::{anyhow, bail, Context, Result};
use dbus::arg::{OwnedFd, PropMap, RefArg, Variant};
use dbus::blocking::Connection;
use dbus::Path as DBusPath;
use std::collections::HashMap;
use std::fs;
use std::io::Write;
use std::os::fd::IntoRawFd;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// The compositor's portal service: bus name + entry object path. Constant across distros
/// (`xdg-desktop-portal-gnome`, `xdg-desktop-portal-kde`, `xdg-desktop-portal-wlr` all
/// register under the same well-known names per the freedesktop spec).
pub const PORTAL_BUS: &str = "org.freedesktop.portal.Desktop";
pub const PORTAL_PATH: &str = "/org/freedesktop/portal/desktop";
const PORTAL_REQUEST_PATH_BASE: &str = "/org/freedesktop/portal/desktop/request";
const REQUEST_RESPONSE_INTERFACE: &str = "org.freedesktop.portal.Request";
pub const SCREEN_CAST_INTERFACE: &str = "org.freedesktop.portal.ScreenCast";
pub const REMOTE_DESKTOP_INTERFACE: &str = "org.freedesktop.portal.RemoteDesktop";
pub const HOST_REGISTRY_INTERFACE: &str = "org.freedesktop.host.portal.Registry";

/// Default per-call timeout for both the synchronous D-Bus method and the asynchronous
/// `Response` signal. 60s covers the worst case where the user is reading a permission dialog
/// before clicking Share. Configurable via [`open_screen_cast_session`].
pub const DEFAULT_RESPONSE_TIMEOUT: Duration = Duration::from_secs(60);

/// Seconds each portal step of the long-lived session waits for a person to answer the dialog.
/// `spectre permissions request` raises it so an attended operator has time to find the dialog.
/// Unset, empty, unparsable, zero, or out-of-range values keep [`DEFAULT_RESPONSE_TIMEOUT`].
pub const CONSENT_TIMEOUT_ENV: &str = "SPECTRE_WAYLAND_CONSENT_TIMEOUT_SECS";

/// `never` (also `no`, `off`, `false`, `0`) forbids opening a Share dialog: without a stored
/// restore token, or when the compositor rejects it, the helper fails with [`ConsentNotGranted`]
/// instead of prompting. The JUnit integration sets it so test runs never prompt implicitly.
pub const CONSENT_PROMPT_ENV: &str = "SPECTRE_WAYLAND_CONSENT_PROMPT";

const MAX_CONSENT_TIMEOUT_SECS: u64 = 3600;

/// The per-step portal timeout for `value`, the raw [`CONSENT_TIMEOUT_ENV`] value.
pub fn consent_timeout_from(value: Option<&str>) -> Duration {
    value
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .filter(|secs| (1..=MAX_CONSENT_TIMEOUT_SECS).contains(secs))
        .map(Duration::from_secs)
        .unwrap_or(DEFAULT_RESPONSE_TIMEOUT)
}

/// False when `value`, the raw [`CONSENT_PROMPT_ENV`] value, forbids opening a Share dialog.
pub fn consent_prompt_allowed_from(value: Option<&str>) -> bool {
    !matches!(
        value.map(|raw| raw.trim().to_ascii_lowercase()).as_deref(),
        Some("never" | "no" | "off" | "false" | "0")
    )
}

/// [`consent_timeout_from`] for this process's environment.
pub fn consent_timeout() -> Duration {
    consent_timeout_from(std::env::var(CONSENT_TIMEOUT_ENV).ok().as_deref())
}

/// [`consent_prompt_allowed_from`] for this process's environment.
pub fn consent_prompt_allowed() -> bool {
    consent_prompt_allowed_from(std::env::var(CONSENT_PROMPT_ENV).ok().as_deref())
}

/// The error for a portal request Spectre may not open because [`CONSENT_PROMPT_ENV`] forbids a
/// dialog. `what` names the grant, `why` says why a dialog would be needed.
pub fn prompt_forbidden_error(what: &str, why: &str) -> anyhow::Error {
    anyhow::Error::new(ConsentNotGranted(format!(
        "{what}: {why}, and {CONSENT_PROMPT_ENV}=never forbids opening the Share dialog. \
         Run `spectre permissions request` once while someone is at the seat."
    )))
}

/// Install the `.desktop` and `Registry.Register` this connection before any portal method.
pub fn register_host_app(conn: &Connection, timeout: Duration) -> Result<()> {
    crate::identity::install_desktop_file()
        .context("installing Spectre .desktop for portal app_id")?;
    let proxy = conn.with_proxy(PORTAL_BUS, PORTAL_PATH, timeout);
    let options: PropMap = HashMap::new();
    match proxy.method_call::<(), _, _, _>(
        HOST_REGISTRY_INTERFACE,
        "Register",
        (crate::identity::SPECTRE_APP_ID.to_string(), options),
    ) {
        Ok(()) => Ok(()),
        Err(e) => {
            if is_optional_host_registry_error(&e) {
                eprintln!(
                    "spectre-wayland-helper: org.freedesktop.host.portal.Registry.Register is \
                     unavailable ({e:#}). Continuing without a host app_id — restore tokens \
                     may not stick across processes on this portal version."
                );
                Ok(())
            } else {
                Err(anyhow::Error::from(e).context("Registry.Register"))
            }
        }
    }
}

fn is_optional_host_registry_error(error: &dbus::Error) -> bool {
    matches!(
        error.name(),
        Some(
            "org.freedesktop.DBus.Error.UnknownInterface"
                | "org.freedesktop.DBus.Error.UnknownMethod"
        )
    )
}

/// One stream returned by `Start.Response.streams[]`. Spectre uses the first (and on
/// `monitor` source type, only) stream.
#[derive(Debug, Clone)]
pub struct StreamMetadata {
    pub node_id: u32,
    pub position: (i32, i32),
    pub size: (u32, u32),
    pub source_type: Option<u32>,
}

pub const SOURCE_TYPE_WINDOW: u32 = 2;

/// Active screen-cast session. Owns the D-Bus connection (closing it tears the session down)
/// and the PipeWire FD (a Unix FD authorising a client to read the granted node).
pub struct ScreenCastSession {
    pub session_handle: String,
    pub stream: StreamMetadata,
    /// The PipeWire FD as a raw int. Marked CLOEXEC by the kernel; the caller must clear
    /// the flag with `fcntl(F_SETFD, ...)` before passing it to a subprocess via inheritance.
    pub pipewire_fd: i32,
    /// D-Bus connection that owns the portal session. Held alive by this struct so the
    /// compositor doesn't drop the screen-cast on us mid-recording. Dropping the struct
    /// closes the connection (RAII) which releases the session.
    _connection: Connection,
}

/// Run the full portal handshake and return an active [`ScreenCastSession`]. Blocks until
/// either the four-call flow completes (returning `Ok`) or any step fails / times out.
///
/// First human-consented call with `persist_mode=persistent` stores a `restore_token` under
/// the Spectre state dir (#188). Later sessions reuse that token so agent CLI runs skip the
/// compositor picker. If the compositor rejects a stale token we clear storage and retry once
/// interactively with a clear, relay-able message.
pub fn open_screen_cast_session(
    source_types: &[SourceType],
    cursor_mode: CursorMode,
    timeout: Duration,
) -> Result<ScreenCastSession> {
    let token_key = restore_token_key(source_types, cursor_mode);
    let stored = load_restore_token(&token_key).ok().flatten();
    let allow_prompt = consent_prompt_allowed();
    if stored.is_none() && !allow_prompt {
        return Err(prompt_forbidden_error(
            "ScreenCast",
            &format!("no stored restore_token for '{token_key}'"),
        ));
    }
    match open_screen_cast_session_inner(
        source_types,
        cursor_mode,
        timeout,
        stored.as_deref(),
        &token_key,
    ) {
        Ok(session) => Ok(session),
        Err(first) if stored.is_some() && is_restore_token_rejection(&first) => {
            // Only clear when SelectSources/Start likely rejected the token — not on D-Bus
            // or CreateSession failures that leave a still-valid grant (#188 review).
            let _ = clear_restore_token(&token_key);
            if !allow_prompt {
                return Err(prompt_forbidden_error(
                    "ScreenCast",
                    &format!("the stored restore_token was rejected ({first:#})"),
                ));
            }
            eprintln!(
                "spectre-wayland-helper: stored ScreenCast restore_token was rejected \
                 ({first:#}). Cleared token and retrying interactively — a human must \
                 accept the portal dialog once. Subsequent agent runs will reuse the new \
                 token without a prompt (GNOME/mutter validated; other compositors \
                 best-effort)."
            );
            open_screen_cast_session_inner(source_types, cursor_mode, timeout, None, &token_key)
                .with_context(|| {
                    format!(
                        "interactive ScreenCast retry after invalid restore_token also failed \
                         (original: {first:#})"
                    )
                })
        }
        Err(e) => Err(e),
    }
}

/// True when `err` means the stored restore token is of no more use, so it must be cleared.
pub fn is_restore_token_rejection(err: &anyhow::Error) -> bool {
    if err.chain().any(|cause| cause.is::<RestoredGrantWithoutScreen>()) {
        return true;
    }
    let msg = format!("{err:#}");
    // Only explicit SelectSources/Start rejections when a token was supplied — not timeouts
    // or CreateSession / OpenPipeWireRemote failures (those leave a still-valid grant).
    (msg.contains("SelectSources rejected")
        || msg.contains("SelectDevices rejected")
        || msg.contains("Start rejected"))
        && (msg.contains("restore_token")
            || msg.contains("stored restore_token")
            || msg.contains("no longer valid")
            || msg.contains("response code"))
}

fn restore_token_key(source_types: &[SourceType], cursor_mode: CursorMode) -> String {
    let mask = source_types_to_bitmask(source_types);
    let source = if mask & SOURCE_TYPE_WINDOW != 0 {
        "window"
    } else {
        "monitor"
    };
    let cursor = match cursor_mode {
        CursorMode::Hidden => "hidden",
        CursorMode::Embedded => "embedded",
        CursorMode::Metadata => "metadata",
    };
    format!("{source}-{cursor}")
}

fn open_screen_cast_session_inner(
    source_types: &[SourceType],
    cursor_mode: CursorMode,
    timeout: Duration,
    restore_token: Option<&str>,
    token_key: &str, // source+cursor key for persist path
) -> Result<ScreenCastSession> {
    let conn = Connection::new_session().context("opening session bus")?;
    register_host_app(&conn, timeout)?;
    let sender = sender_token(&conn).context("computing sender token")?;
    let counter = AtomicUsize::new(0);
    let next_token = |kind: &str| {
        format!(
            "spectre_{}_{}",
            kind,
            counter.fetch_add(1, Ordering::SeqCst)
        )
    };

    // 1. CreateSession
    let create_token = next_token("create");
    let create_options = make_options([
        ("handle_token", variant(create_token.clone())),
        ("session_handle_token", variant(next_token("session"))),
    ]);
    let create_response = call_with_response(
        &conn,
        &sender,
        &create_token,
        SCREEN_CAST_INTERFACE,
        "CreateSession",
        (create_options,),
        timeout,
    )?;
    if create_response.response_code != 0 {
        bail!(
            "CreateSession rejected (response code {}). Common causes: PipeWire daemon not \
             reachable, xdg-desktop-portal-gnome service crashed, user disabled screen-cast \
             permission globally.",
            create_response.response_code
        );
    }
    let session_handle = create_response
        .results
        .get("session_handle")
        .and_then(|v| v.0.as_str())
        .map(str::to_string)
        .ok_or_else(|| {
            anyhow!(
                "CreateSession Response code 0 but did not include session_handle: {:?}",
                create_response.results
            )
        })?;
    let session_path = DBusPath::from(session_handle.clone());

    // 2. SelectSources — persist_mode=persistent (#188) for cross-session restore_token.
    let select_token = next_token("select");
    let mut select_options = make_options([
        ("handle_token", variant(select_token.clone())),
        ("types", variant(source_types_to_bitmask(source_types))),
        ("multiple", variant(false)),
        ("cursor_mode", variant(cursor_mode_flag(cursor_mode))),
        ("persist_mode", variant(PERSIST_MODE_PERSISTENT)),
    ]);
    if let Some(token) = restore_token {
        select_options.insert("restore_token".to_string(), variant(token.to_string()));
    }
    let select_response = call_with_response(
        &conn,
        &sender,
        &select_token,
        SCREEN_CAST_INTERFACE,
        "SelectSources",
        (session_path.clone(), select_options),
        timeout,
    )?;
    if select_response.response_code != 0 {
        bail!(
            "SelectSources rejected (response code {}). Sources requested: {:?}; the portal \
             might lack support for those{}.",
            select_response.response_code,
            source_types,
            if restore_token.is_some() {
                " (or the stored restore_token was refused)"
            } else {
                ""
            }
        );
    }

    // 3. Start
    let start_token = next_token("start");
    let start_options = make_options([("handle_token", variant(start_token.clone()))]);
    let start_response = call_with_response(
        &conn,
        &sender,
        &start_token,
        SCREEN_CAST_INTERFACE,
        "Start",
        (session_path.clone(), "".to_string(), start_options),
        timeout,
    )?;
    if start_response.response_code != 0 {
        bail!(
            "Start rejected (response code {}). User likely cancelled the screen-cast \
             permission dialog{}.",
            start_response.response_code,
            if restore_token.is_some() {
                ", or the stored restore_token is no longer valid"
            } else {
                ""
            }
        );
    }
    let restored = restore_token.is_some();
    let stream = first_granted_stream(&start_response.results, restored).with_context(|| {
        format!(
            "parsing Start Response streams field. Raw results: {:?}",
            start_response.results
        )
    })?;

    if stream.source_type == Some(SOURCE_TYPE_WINDOW) {
        bail!("Portal returned a window stream for a desktop region; refusing capture");
    }
    if let Some(token) = extract_restore_token(&start_response.results) {
        if let Err(e) = save_restore_token(token_key, &token) {
            eprintln!(
                "spectre-wayland-helper: failed to persist ScreenCast restore_token: {e:#} \
                 (next session will prompt again)"
            );
        }
    }

    // 4. OpenPipeWireRemote — synchronous, no Request/Response pattern. Returns the FD inline.
    let open_options: PropMap = HashMap::new();
    let proxy = conn.with_proxy(PORTAL_BUS, PORTAL_PATH, timeout);
    let (fd,): (OwnedFd,) = proxy
        .method_call(
            SCREEN_CAST_INTERFACE,
            "OpenPipeWireRemote",
            (session_path.clone(), open_options),
        )
        .context("OpenPipeWireRemote method call")?;
    let raw_fd = fd.into_raw_fd();

    Ok(ScreenCastSession {
        session_handle,
        stream,
        pipewire_fd: raw_fd,
        _connection: conn,
    })
}

/// `persist_mode` value: keep the grant until the user revokes it (cross-session restore).
const PERSIST_MODE_PERSISTENT: u32 = 2;

pub fn extract_restore_token(results: &PropMap) -> Option<String> {
    results
        .get("restore_token")
        .and_then(|v| v.0.as_str())
        .map(str::to_string)
}

/// Directory for the persisted ScreenCast restore token (mode 0700).
pub fn restore_token_state_dir() -> PathBuf {
    if let Some(override_path) = non_empty_env("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR") {
        return PathBuf::from(override_path);
    }
    if let Ok(state_home) = std::env::var("XDG_STATE_HOME") {
        if !state_home.is_empty() {
            return PathBuf::from(state_home).join("spectre");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        if !home.is_empty() {
            return PathBuf::from(home)
                .join(".local")
                .join("state")
                .join("spectre");
        }
    }
    // Fail closed: never store a bearer restore_token under a shared /tmp path.
    PathBuf::from("/var/empty/spectre-no-home")
}

fn restore_token_file(token_key: &str) -> PathBuf {
    restore_token_file_named("wayland-screencast-restore-token", token_key)
}

/// An env var's value, or `None` when it is unset or empty. A shell `VAR=` must not
/// count as an override: an empty path would resolve against the working directory.
fn non_empty_env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|value| !value.is_empty())
}

pub fn restore_token_file_named(prefix: &str, token_key: &str) -> PathBuf {
    if let Some(override_path) = non_empty_env("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH") {
        // Always a file base path (not a directory). Append -{token_key} so keys stay separate.
        // Use SPECTRE_WAYLAND_RESTORE_TOKEN_DIR for directory-only overrides.
        let base = PathBuf::from(override_path);
        let parent = base.parent().unwrap_or_else(|| Path::new("."));
        let name = base.file_name().and_then(|s| s.to_str()).unwrap_or(prefix);
        // An operator who pasted the full token file path must not get `…-{key}-{key}`. Match
        // the whole `{prefix}-{key}` name: a bare key suffix would let the ScreenCast key
        // `monitor-embedded` reuse the RemoteDesktop `…-rd-monitor-embedded` file.
        if name == format!("{prefix}-{token_key}") {
            return base;
        }
        return parent.join(format!("{name}-{token_key}"));
    }
    restore_token_state_dir().join(format!("{prefix}-{token_key}"))
}

pub fn load_restore_token(token_key: &str) -> Result<Option<String>> {
    load_restore_token_named("wayland-screencast-restore-token", token_key)
}

pub fn load_restore_token_named(prefix: &str, token_key: &str) -> Result<Option<String>> {
    let path = restore_token_file_named(prefix, token_key);
    if !path.is_file() {
        return Ok(None);
    }
    let raw = fs::read_to_string(&path)
        .with_context(|| format!("reading restore_token from {}", path.display()))?;
    let token = raw.trim().to_string();
    if token.is_empty() {
        Ok(None)
    } else {
        Ok(Some(token))
    }
}

pub fn save_restore_token(token_key: &str, token: &str) -> Result<()> {
    save_restore_token_named("wayland-screencast-restore-token", token_key, token)
}

pub fn save_restore_token_named(prefix: &str, token_key: &str, token: &str) -> Result<()> {
    let path = restore_token_file_named(prefix, token_key);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .with_context(|| format!("creating restore_token dir {}", parent.display()))?;
        // Only chmod Spectre-owned state dirs, never an operator PATH override's parent
        // (e.g. /tmp or a shared secrets mount).
        if non_empty_env("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH").is_none() {
            let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
        }
    }
    write_private_file(&path, token.as_bytes())
        .with_context(|| format!("writing restore_token to {}", path.display()))?;
    Ok(())
}

pub fn clear_restore_token(token_key: &str) -> Result<()> {
    clear_restore_token_named("wayland-screencast-restore-token", token_key)
}

pub fn clear_restore_token_named(prefix: &str, token_key: &str) -> Result<()> {
    let path = restore_token_file_named(prefix, token_key);
    if path.is_file() {
        fs::remove_file(&path)
            .with_context(|| format!("removing restore_token at {}", path.display()))?;
    }
    Ok(())
}

fn write_private_file(path: &Path, bytes: &[u8]) -> Result<()> {
    let parent = path.parent().unwrap_or_else(|| Path::new("."));
    let tmp = parent.join(format!(
        ".{}.tmp.{}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("token"),
        std::process::id()
    ));
    {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(&tmp)?;
        file.write_all(bytes)?;
        file.sync_all()?;
    }
    let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    fs::rename(&tmp, path).with_context(|| {
        format!(
            "atomically renaming {} -> {}",
            tmp.display(),
            path.display()
        )
    })?;
    Ok(())
}

/// Portal `Response` code for a request the user cancelled, for example by closing the Share
/// dialog.
pub const RESPONSE_CODE_CANCELLED: u32 = 1;

/// A portal request was not granted by a person: nobody answered its dialog before the timeout,
/// or the user cancelled it. The `--session` helper maps this to a distinct exit status so the
/// JVM can stop opening a new dialog for every capture (#634). Displays as the wrapped message.
#[derive(Debug)]
pub struct ConsentNotGranted(pub String);

impl std::fmt::Display for ConsentNotGranted {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for ConsentNotGranted {}

/// True when [`ConsentNotGranted`] is anywhere in the error chain, including under added context.
pub fn is_consent_not_granted(err: &anyhow::Error) -> bool {
    err.downcast_ref::<ConsentNotGranted>().is_some()
        || err.chain().any(|cause| cause.is::<ConsentNotGranted>())
}

/// The portal restored a grant from a stored token, but the grant has no screen (#803).
///
/// GNOME does this when the approved monitor is not connected. It also saves the restored grant
/// without its screen, so the token stays useless after the monitor is connected again.
#[derive(Debug)]
pub struct RestoredGrantWithoutScreen;

impl std::fmt::Display for RestoredGrantWithoutScreen {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(
            "the saved approval no longer includes a screen: its monitor is not connected, or was \
             not connected when the approval was last used",
        )
    }
}

impl std::error::Error for RestoredGrantWithoutScreen {}

/// The error for a request whose `Response` signal did not arrive within `timeout`.
pub fn response_timeout_error(timeout: Duration, request_path: &str) -> anyhow::Error {
    anyhow::Error::new(ConsentNotGranted(format!(
        "Timed out after {timeout:?} waiting for Response signal on {request_path}. \
         Common causes: user dismissed the dialog without responding; portal service \
         crashed; D-Bus message bus stalled."
    )))
}

/// One Response payload, captured by [`call_with_response`] from the matching `Request.Response`
/// signal.
pub struct ResponsePayload {
    pub response_code: u32,
    pub results: PropMap,
}

/// Make a portal method call that follows the Request/Response pattern: subscribe to the
/// `Response` signal on the predicted Request object path, then make the call, then drain
/// signals on the connection until the Response arrives or [`timeout`] elapses.
pub fn call_with_response<A: dbus::arg::AppendAll>(
    conn: &Connection,
    sender: &str,
    handle_token: &str,
    interface: &str,
    method: &str,
    args: A,
    timeout: Duration,
) -> Result<ResponsePayload> {
    let request_path = format!("{PORTAL_REQUEST_PATH_BASE}/{sender}/{handle_token}");

    // Subscribe BEFORE calling — the portal can deliver the Response before our method
    // call returns the request path, and we'd miss the signal otherwise.
    let captured: Arc<Mutex<Option<ResponsePayload>>> = Arc::new(Mutex::new(None));
    let captured_clone = Arc::clone(&captured);
    let mut match_rule =
        dbus::message::MatchRule::new_signal(REQUEST_RESPONSE_INTERFACE, "Response");
    match_rule.path = Some(request_path.clone().into());
    let token = conn
        .add_match(match_rule, move |(): (), _conn, msg| {
            // Response signal carries (u response, a{sv} results).
            let mut iter = msg.iter_init();
            let code: u32 = match iter.read() {
                Ok(c) => c,
                Err(e) => {
                    eprintln!("[portal] Response signal: failed to read response code: {e}");
                    return true; // keep handler registered
                }
            };
            let results: PropMap = match iter.read() {
                Ok(r) => r,
                Err(e) => {
                    eprintln!("[portal] Response signal: failed to read results dict: {e}");
                    return true;
                }
            };
            *captured_clone.lock().unwrap() = Some(ResponsePayload {
                response_code: code,
                results,
            });
            true
        })
        .context("registering Response signal handler")?;

    // Make the call. Return value is the Request path the portal would dispatch the
    // Response on; we sanity-check it matches what we predicted.
    let proxy = conn.with_proxy(PORTAL_BUS, PORTAL_PATH, timeout);
    let (returned_path,): (DBusPath,) = proxy
        .method_call(interface, method, args)
        .with_context(|| format!("{interface}.{method} method call"))?;
    if returned_path.as_ref() != request_path {
        let _ = conn.remove_match(token);
        bail!(
            "Portal returned a Request path ({}) that doesn't match the path computed from \
             sender={} / handle_token={} ({}). The handle_token contract is broken.",
            returned_path,
            sender,
            handle_token,
            request_path,
        );
    }

    // Drain the connection until the Response arrives or we time out.
    let deadline = std::time::Instant::now() + timeout;
    let result = loop {
        if let Some(payload) = captured.lock().unwrap().take() {
            break Ok(payload);
        }
        let remaining = deadline.saturating_duration_since(std::time::Instant::now());
        if remaining.is_zero() {
            break Err(response_timeout_error(timeout, &request_path));
        }
        // process() drains pending messages, dispatches signals, returns when the bus is
        // quiet. We give it a slice of the remaining budget so the loop check happens
        // periodically — doesn't perfectly match the deadline but bounds the wait at
        // 250ms granularity.
        let slice = remaining.min(Duration::from_millis(250));
        if let Err(e) = conn.process(slice) {
            let _ = conn.remove_match(token);
            return Err(anyhow::Error::from(e).context("D-Bus message processing"));
        }
    };

    let _ = conn.remove_match(token);
    result
}

/// Compute the sender token used in the Request object path. dbus-rs exposes the
/// connection's unique bus name in `:X.Y` form; the portal computes the path from that name
/// with `:` and `.` replaced by `_`.
pub fn sender_token(conn: &Connection) -> Result<String> {
    let unique = conn.unique_name();
    let s: &str = unique.as_ref();
    if s.is_empty() {
        return Err(anyhow!("session bus did not assign us a unique name"));
    }
    Ok(s.trim_start_matches(':').replace('.', "_"))
}

/// Build a `PropMap` (a{sv}) from a fixed list of (key, variant) pairs. Saves repeating the
/// `Variant(Box::new(...))` boilerplate at every call site.
pub fn make_options<const N: usize>(entries: [(&str, Variant<Box<dyn RefArg>>); N]) -> PropMap {
    entries
        .into_iter()
        .map(|(k, v)| (k.to_string(), v))
        .collect()
}

/// Box a value into a [`Variant`] for use in [`make_options`]. dbus-rs's `Variant<Box<dyn
/// RefArg>>` is the standard a{sv} value-side wrapper; this function gets the boxing right
/// in one place.
pub fn variant<T: RefArg + 'static>(value: T) -> Variant<Box<dyn RefArg>> {
    Variant(Box::new(value))
}

fn source_types_to_bitmask(types: &[SourceType]) -> u32 {
    types
        .iter()
        .map(|t| match t {
            SourceType::Monitor => 1,
            SourceType::Window => 2,
            SourceType::Virtual => 4,
        })
        .fold(0u32, |acc, b| acc | b)
}

fn cursor_mode_flag(mode: CursorMode) -> u32 {
    match mode {
        CursorMode::Hidden => 1,
        CursorMode::Embedded => 2,
        CursorMode::Metadata => 4,
    }
}

/// [`parse_first_stream`], but a grant that was `restored` from a stored token and has no stream is
/// reported as [`RestoredGrantWithoutScreen`].
pub fn first_granted_stream(results: &PropMap, restored: bool) -> Result<StreamMetadata> {
    let has_stream = results.get("streams").is_some_and(|streams| {
        // Not iterable means malformed, which parse_first_stream reports.
        streams.0.as_iter().map_or(true, |mut entries| entries.next().is_some())
    });
    if restored && !has_stream {
        return Err(anyhow::Error::new(RestoredGrantWithoutScreen));
    }
    parse_first_stream(results)
}

/// Pull the first stream out of the `Start.Response.streams` payload.
///
/// The portal returns this field with signature `a(ua{sv})` — an array of `(node_id,
/// properties)` structs. The `node_id` is the PipeWire node id (NOT the same as the inner
/// dict's `id` string, which is the persistent restore key). The properties dict has:
///
/// - `position` (variant, signature `(ii)`) — top-left of the captured region in compositor
///   coordinates.
/// - `size` (variant, signature `(ii)`) — pixel dimensions of the captured region.
/// - `source_type` (variant `u`) — bitmask: 1=monitor, 2=window, 4=virtual.
/// - `id` (variant `s`) — restore-id (the restore_token-paired identifier), NOT the node id.
///
/// dbus-rs exposes the whole tree as untyped `&dyn RefArg`. The non-obvious traversal rule:
/// **variants need an extra unwrap.** `Variant::as_iter()` yields exactly ONE inner item; you
/// have to call `as_iter()` again on that item to walk into a struct/array. Values inside an
/// `a{sv}` are all variants, so anything past a dict value needs this extra step.
///
/// `position` is required for `source_type = Monitor` — the AWT-region → stream-relative
/// translation in [`crate::recorder::run`] subtracts it from the JVM-supplied rectangle, and
/// defaulting to `(0,0)` when the granted monitor is at e.g. `(1920, 0)` produces silently
/// wrong coordinates and a recording of the wrong area on multi-monitor setups. For
/// `source_type = Window` (#85) the portal genuinely omits `position` because the stream IS
/// the window's surface — there is nothing to translate against. Mutter on Ubuntu 24.04 /
/// GNOME 46 and Ubuntu 26.04 / GNOME 50 was observed returning `{size, id, source_type}`
/// with no `position` key for window streams. The parser therefore defaults `position` to
/// `(0, 0)` only when `source_type = Window`; monitor streams still bail loudly on missing
/// position. `size` is required regardless of source type because the encoder's argv
/// builder ([`crate::gst::build_pipewire_argv`]) needs it for bounds-checking and pipeline
/// construction; defaulting it would surface as a confusing
/// `"stream_size must have positive dimensions"` instead of a clear "portal misbehaved" error.
pub fn parse_first_stream(results: &PropMap) -> Result<StreamMetadata> {
    let streams_variant = results
        .get("streams")
        .context("Start Response missing 'streams' key")?;
    let mut outer = streams_variant
        .0
        .as_iter()
        .context("'streams' value is not iterable (expected a(ua{sv}))")?;
    let first = outer
        .next()
        .context("'streams' array is empty — portal returned 0 streams")?;
    let mut struct_fields = first
        .as_iter()
        .context("first stream entry not iterable (expected (ua{sv}) struct)")?;
    let node_id_arg = struct_fields
        .next()
        .context("first stream struct has no fields (expected u32 node_id then a{sv})")?;
    let node_id = node_id_arg.as_u64().with_context(|| {
        format!(
            "stream node_id field is not a u32 — got signature '{}', value {:?}",
            node_id_arg.signature(),
            node_id_arg
        )
    })? as u32;

    // Properties dict. `size` is required regardless of source type. `position` is required
    // for monitor source streams (used in AWT-region → stream-relative coordinate translation
    // on multi-monitor setups) but is intentionally omitted by Mutter for **window** source
    // streams — the granted stream is already scoped to the picked window's surface, so
    // there's no compositor-coordinate origin to report. We track `source_type` as we walk
    // so we can default `position` to `(0, 0)` only on window streams.
    let props_arg = struct_fields
        .next()
        .context("stream struct missing properties dict (expected (ua{sv}), got just u)")?;
    let mut props_iter = props_arg
        .as_iter()
        .context("stream properties value not iterable (expected a{sv})")?;
    let mut position: Option<(i32, i32)> = None;
    let mut size: Option<(u32, u32)> = None;
    let mut source_type: Option<u32> = None;
    while let (Some(k), Some(v)) = (props_iter.next(), props_iter.next()) {
        let Some(key) = k.as_str() else { continue };
        match key {
            "position" => {
                let pair = parse_int_pair(v).with_context(|| {
                    format!(
                        "stream property 'position' had unexpected shape (signature '{}'): {:?}",
                        v.signature(),
                        v
                    )
                })?;
                position = Some((pair.0 as i32, pair.1 as i32));
            }
            "size" => {
                let pair = parse_int_pair(v).with_context(|| {
                    format!(
                        "stream property 'size' had unexpected shape (signature '{}'): {:?}",
                        v.signature(),
                        v
                    )
                })?;
                // Size is signed in the wire format (`(ii)`) but the portal spec guarantees
                // non-negative values. Reject negatives explicitly rather than silently
                // clamping — a negative size would be a portal-spec violation worth seeing.
                if pair.0 < 0 || pair.1 < 0 {
                    bail!(
                        "stream 'size' contained negative dimension(s): ({}, {}). Portal spec \
                         requires non-negative.",
                        pair.0,
                        pair.1,
                    );
                }
                size = Some((pair.0 as u32, pair.1 as u32));
            }
            "source_type" => {
                // Both `(ua{sv})` and direct `u` shapes have been observed across portal
                // versions; the inner value is a u32 bitmask (1=monitor, 2=window, 4=virtual).
                if let Some(mut variant_iter) = v.as_iter() {
                    if let Some(inner) = variant_iter.next() {
                        if let Some(n) = inner.as_u64() {
                            source_type = Some(n as u32);
                        }
                    }
                }
                if source_type.is_none() {
                    if let Some(n) = v.as_u64() {
                        source_type = Some(n as u32);
                    }
                }
            }
            _ => {}
        }
    }

    // Window source-type streams (bit 2) genuinely omit `position` — the portal lets the
    // compositor leave it out because the stream is already scoped to the window surface
    // and there's no monitor-relative origin to report. Mutter on Ubuntu 24.04 / GNOME 46
    // and Ubuntu 26.04 / GNOME 50 was empirically observed returning `{size, id, source_type}`
    // with no `position` for window streams (#85). Monitor streams still bail loudly on
    // missing position so the multi-monitor coordinate translation in [`crate::recorder::run`]
    // stays correct.
    let position = match position {
        Some(p) => p,
        None if matches!(source_type, Some(SOURCE_TYPE_WINDOW)) => (0, 0),
        None => {
            return Err(anyhow!(
                "stream properties dict did not include 'position' — required for AWT-region → \
                 stream-relative coordinate translation on monitor streams (source_type={:?}).",
                source_type
            ));
        }
    };
    let size = size.ok_or_else(|| {
        anyhow!(
            "stream properties dict did not include 'size' — required for the encoder's \
             videocrop pass and bounds-checking."
        )
    })?;
    if size.0 == 0 || size.1 == 0 {
        bail!(
            "stream 'size' was ({}, {}); the encoder's videocrop pass requires positive \
             dimensions and will reject zero. The compositor returned an empty stream.",
            size.0,
            size.1,
        );
    }

    Ok(StreamMetadata {
        node_id,
        position,
        size,
        source_type,
    })
}

/// Read a `(ii)` pair from a variant-wrapped value. Handles the two-level unwrap required
/// for values inside `a{sv}`: first `as_iter()` peels the variant (yielding one inner item),
/// then a second `as_iter()` walks the struct fields.
///
/// Falls back to a one-level walk for the (theoretical) case where the value isn't variant-
/// wrapped. Returns `None` only if neither shape produces two integers.
fn parse_int_pair(arg: &dyn RefArg) -> Option<(i64, i64)> {
    // Two-level unwrap: variant → inner struct → fields.
    if let Some(mut variant_iter) = arg.as_iter() {
        if let Some(inner) = variant_iter.next() {
            if let Some(mut field_iter) = inner.as_iter() {
                if let (Some(a), Some(b)) = (field_iter.next(), field_iter.next()) {
                    if let (Some(av), Some(bv)) = (a.as_i64(), b.as_i64()) {
                        return Some((av, bv));
                    }
                }
            }
            // Inner already looks like an int — maybe arg wasn't variant-wrapped after all
            // and `variant_iter` is actually iterating fields directly.
            if let Some(av) = inner.as_i64() {
                if let Some(b) = variant_iter.next() {
                    if let Some(bv) = b.as_i64() {
                        return Some((av, bv));
                    }
                }
            }
        }
    }
    None
}

#[cfg(test)]
mod restore_token_tests {
    use super::*;
    use std::sync::Mutex;

    // Serialise env mutations across tests.
    static ENV_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn save_load_clear_round_trip() {
        let _guard = ENV_LOCK.lock().unwrap();
        let dir = std::env::temp_dir().join(format!("spectre-restore-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", &dir);
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");

        assert!(load_restore_token("monitor-embedded").unwrap().is_none());
        save_restore_token("monitor-embedded", "token-abc").unwrap();
        assert_eq!(
            load_restore_token("monitor-embedded").unwrap().as_deref(),
            Some("token-abc")
        );
        let meta = fs::metadata(restore_token_file("monitor-embedded")).unwrap();
        assert_eq!(meta.permissions().mode() & 0o777, 0o600);
        // Window key is independent of monitor.
        assert!(load_restore_token("window-hidden").unwrap().is_none());
        clear_restore_token("monitor-embedded").unwrap();
        assert!(load_restore_token("monitor-embedded").unwrap().is_none());

        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn path_override_env() {
        let _guard = ENV_LOCK.lock().unwrap();
        let file = std::env::temp_dir().join(format!("spectre-token-file-{}", std::process::id()));
        let _ = fs::remove_file(&file);
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH", &file);
        save_restore_token("monitor-embedded", "xyz").unwrap();
        assert_eq!(
            load_restore_token("monitor-embedded").unwrap().as_deref(),
            Some("xyz")
        );
        clear_restore_token("monitor-embedded").unwrap();
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");
    }

    #[test]
    fn empty_path_override_is_treated_as_unset() {
        let _guard = ENV_LOCK.lock().unwrap();
        let dir = std::env::temp_dir().join(format!("spectre-empty-path-{}", std::process::id()));
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", &dir);
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH", "");
        assert_eq!(
            restore_token_file_named("wayland-rd-restore-token", "rd-monitor-embedded"),
            dir.join("wayland-rd-restore-token-rd-monitor-embedded")
        );
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR");
    }

    #[test]
    fn empty_dir_override_is_treated_as_unset() {
        let _guard = ENV_LOCK.lock().unwrap();
        let previous_state = std::env::var_os("XDG_STATE_HOME");
        let state = std::env::temp_dir().join(format!("spectre-empty-dir-{}", std::process::id()));
        std::env::set_var("XDG_STATE_HOME", &state);
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", "");
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");
        assert_eq!(restore_token_state_dir(), state.join("spectre"));
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR");
        match previous_state {
            Some(value) => std::env::set_var("XDG_STATE_HOME", value),
            None => std::env::remove_var("XDG_STATE_HOME"),
        }
    }

    #[test]
    fn full_file_path_override_does_not_double_the_token_key() {
        let _guard = ENV_LOCK.lock().unwrap();
        let dir = std::env::temp_dir().join(format!("spectre-full-path-{}", std::process::id()));
        let full = dir.join("wayland-rd-restore-token-rd-monitor-embedded");
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH", &full);
        assert_eq!(
            restore_token_file_named("wayland-rd-restore-token", "rd-monitor-embedded"),
            full
        );
        // The ScreenCast key `monitor-embedded` is a suffix of the RemoteDesktop file name, but
        // it must not share that file: the screenshot path could clear the RemoteDesktop grant.
        let screencast =
            restore_token_file_named("wayland-screencast-restore-token", "monitor-embedded");
        assert_ne!(screencast, full);
        assert_eq!(
            screencast,
            dir.join("wayland-rd-restore-token-rd-monitor-embedded-monitor-embedded")
        );
        // A plain base path still gets the key appended, so keys stay separate.
        let base = dir.join("tokens");
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH", &base);
        assert_eq!(
            restore_token_file_named("wayland-rd-restore-token", "rd-monitor-embedded"),
            dir.join("tokens-rd-monitor-embedded")
        );
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");
    }

    #[test]
    fn restore_token_key_is_stable_per_source_and_cursor() {
        let monitor_embedded = restore_token_key(&[SourceType::Monitor], CursorMode::Embedded);
        let monitor_hidden = restore_token_key(&[SourceType::Monitor], CursorMode::Hidden);
        let window_embedded = restore_token_key(&[SourceType::Window], CursorMode::Embedded);
        assert_eq!(monitor_embedded, "monitor-embedded");
        assert_eq!(monitor_hidden, "monitor-hidden");
        assert_eq!(window_embedded, "window-embedded");
        assert_ne!(monitor_embedded, monitor_hidden);
        assert_ne!(monitor_embedded, window_embedded);
    }

    #[test]
    fn is_restore_token_rejection_only_matches_select_or_start_token_failures() {
        assert!(is_restore_token_rejection(&anyhow::anyhow!(
            "SelectSources rejected (response code 2): stored restore_token"
        )));
        assert!(is_restore_token_rejection(&anyhow::anyhow!(
            "Start rejected: restore_token no longer valid"
        )));
        // Timeouts and CreateSession failures must NOT clear a still-valid grant.
        assert!(!is_restore_token_rejection(&anyhow::anyhow!(
            "Timed out after 60s waiting for Response signal"
        )));
        assert!(!is_restore_token_rejection(&anyhow::anyhow!(
            "CreateSession rejected (response code 2)"
        )));
        assert!(!is_restore_token_rejection(&anyhow::anyhow!(
            "OpenPipeWireRemote failed"
        )));
        assert!(is_restore_token_rejection(&anyhow::anyhow!(
            "SelectDevices rejected (response code 2): stored restore_token"
        )));
    }

    #[test]
    fn a_restored_grant_without_a_screen_is_an_unusable_token() {
        let empty: Vec<(u32, PropMap)> = Vec::new();
        for results in [PropMap::new(), make_options([("streams", variant(empty))])] {
            let err = first_granted_stream(&results, true).unwrap_err();
            assert!(is_restore_token_rejection(&err), "{err:#}");
            assert!(format!("{err:#}").contains("not connected"), "{err:#}");
        }
    }

    #[test]
    fn a_new_grant_without_a_screen_is_not_a_token_problem() {
        let err = first_granted_stream(&PropMap::new(), false).unwrap_err();
        assert!(!is_restore_token_rejection(&err), "{err:#}");
    }

    #[test]
    fn a_restored_grant_with_a_malformed_screen_keeps_its_token() {
        let results = make_options([("streams", variant(7u32))]);
        let err = first_granted_stream(&results, true).unwrap_err();
        assert!(!is_restore_token_rejection(&err), "{err:#}");
    }

    #[test]
    fn save_restore_token_is_atomic_and_does_not_leave_partial_files() {
        let _guard = ENV_LOCK.lock().unwrap();
        let dir =
            std::env::temp_dir().join(format!("spectre-restore-atomic-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        std::env::set_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", &dir);
        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_PATH");

        save_restore_token("monitor-embedded", "first").unwrap();
        save_restore_token("monitor-embedded", "second-overwrite").unwrap();
        assert_eq!(
            load_restore_token("monitor-embedded").unwrap().as_deref(),
            Some("second-overwrite")
        );
        // write_private_file temps are named ".{name}.tmp.{pid}" (extension is the pid, not "tmp").
        let leftovers: Vec<_> = fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .filter(|e| {
                e.file_name()
                    .to_str()
                    .is_some_and(|name| name.starts_with('.') && name.contains(".tmp."))
            })
            .collect();
        assert!(leftovers.is_empty(), "tmp leftovers: {leftovers:?}");

        save_restore_token_named(
            "wayland-rd-restore-token",
            "rd-monitor-embedded",
            "rd-token",
        )
        .unwrap();
        assert_eq!(
            load_restore_token_named("wayland-rd-restore-token", "rd-monitor-embedded")
                .unwrap()
                .as_deref(),
            Some("rd-token")
        );
        let rd_name = restore_token_file_named("wayland-rd-restore-token", "rd-monitor-embedded");
        assert!(rd_name
            .file_name()
            .unwrap()
            .to_str()
            .unwrap()
            .starts_with("wayland-rd-restore-token-"));
        assert!(!rd_name.to_string_lossy().contains(".java/robot"));

        std::env::remove_var("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR");
        let _ = fs::remove_dir_all(&dir);
    }
}

#[cfg(test)]
mod consent_tests {
    use super::*;

    #[test]
    fn a_response_timeout_is_a_consent_failure() {
        let err = response_timeout_error(Duration::from_secs(60), "/request/path");
        assert!(is_consent_not_granted(&err));
        assert!(format!("{err:#}").contains("Timed out after 60s waiting for Response signal"));
    }

    #[test]
    fn a_consent_failure_is_found_under_added_context() {
        let err = response_timeout_error(Duration::from_secs(1), "/request/path")
            .context("interactive RemoteDesktop retry after invalid restore_token also failed");
        assert!(is_consent_not_granted(&err));
    }

    #[test]
    fn other_errors_are_not_consent_failures() {
        assert!(!is_consent_not_granted(&anyhow!("opening session bus")));
    }

    #[test]
    fn consent_timeout_defaults_to_sixty_seconds() {
        assert_eq!(consent_timeout_from(None), DEFAULT_RESPONSE_TIMEOUT);
        assert_eq!(consent_timeout_from(Some("")), DEFAULT_RESPONSE_TIMEOUT);
        assert_eq!(consent_timeout_from(Some("soon")), DEFAULT_RESPONSE_TIMEOUT);
        assert_eq!(consent_timeout_from(Some("0")), DEFAULT_RESPONSE_TIMEOUT);
        assert_eq!(
            consent_timeout_from(Some("86400")),
            DEFAULT_RESPONSE_TIMEOUT
        );
    }

    #[test]
    fn consent_timeout_accepts_an_attended_wait() {
        assert_eq!(consent_timeout_from(Some("300")), Duration::from_secs(300));
        assert_eq!(
            consent_timeout_from(Some(" 600 ")),
            Duration::from_secs(600)
        );
    }

    #[test]
    fn only_explicit_never_values_forbid_the_dialog() {
        assert!(consent_prompt_allowed_from(None));
        assert!(consent_prompt_allowed_from(Some("")));
        assert!(consent_prompt_allowed_from(Some("allow")));
        for value in ["never", "NEVER", " no ", "off", "false", "0"] {
            assert!(!consent_prompt_allowed_from(Some(value)), "{value}");
        }
    }

    #[test]
    fn a_forbidden_prompt_is_a_consent_failure_that_names_the_fix() {
        let err = prompt_forbidden_error("RemoteDesktop", "no stored restore_token");
        assert!(is_consent_not_granted(&err));
        let message = format!("{err:#}");
        assert!(message.contains("spectre permissions request"), "{message}");
        assert!(message.contains(CONSENT_PROMPT_ENV), "{message}");
    }
}

#[cfg(test)]
mod host_registry_error_tests {
    use super::*;
    #[test]
    fn only_missing_dbus_api_errors_make_host_registration_optional() {
        for name in [
            "org.freedesktop.DBus.Error.UnknownInterface",
            "org.freedesktop.DBus.Error.UnknownMethod",
        ] {
            assert!(is_optional_host_registry_error(&dbus::Error::new_custom(
                name,
                "permission denied"
            )));
        }
        for name in [
            "org.freedesktop.DBus.Error.AccessDenied",
            "org.freedesktop.portal.Error.NotAllowed",
        ] {
            assert!(!is_optional_host_registry_error(&dbus::Error::new_custom(
                name,
                "unknown method"
            )));
        }
    }
}
