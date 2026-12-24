//! Runs one app for `spectre launch --app` and owns its process group.
//!
//! The first stdin line is a [`LaunchRequest`]. Replies are JSON lines: `{"ok":true,"pid":N}` once
//! the app runs, then `{"exited":CODE}` when it ends. The app's group is stopped when stdin closes,
//! when a further line arrives, or when the daemon dies. Nothing outside that group is signalled.

use nix::libc;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

const GRACE: Duration = Duration::from_secs(2);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LaunchRequest {
    command: Vec<String>,
    directory: Option<PathBuf>,
    #[serde(default)]
    environment: HashMap<String, String>,
    stdout: PathBuf,
    stderr: PathBuf,
    daemon_pid: i32,
}

pub fn serve() -> anyhow::Result<()> {
    let line = read_line(&mut io::stdin().lock())?;
    let launched = serde_json::from_str(&line)
        .map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))
        .and_then(|request: LaunchRequest| launch(&request));
    let (mut child, daemon, exited) = match launched {
        Ok(launched) => launched,
        Err(error) => {
            reply(&json!({"ok": false, "error": error.to_string()}));
            return Ok(());
        }
    };
    reply(&json!({"ok": true, "pid": child.id()}));
    let app_ended = wait_for_stop_or_exit(&daemon, &exited);
    // The app may exit and leave children in its group, so the group is stopped either way.
    let status = stop_group(&mut child, if app_ended { Duration::ZERO } else { GRACE })?;
    reply(&json!({"exited": status.code()}));
    Ok(())
}

/// Reads one byte at a time, so nothing after the request is buffered away from `poll`.
fn read_line(input: &mut impl Read) -> io::Result<String> {
    let mut line = Vec::new();
    let mut byte = [0u8; 1];
    while input.read(&mut byte)? == 1 && byte[0] != b'\n' {
        line.push(byte[0]);
    }
    String::from_utf8(line).map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))
}

/// The daemon may already be gone, so a failed write must not skip the cleanup.
fn reply(value: &serde_json::Value) {
    let mut stdout = io::stdout().lock();
    let _ = writeln!(stdout, "{value}").and_then(|()| stdout.flush());
}

fn launch(request: &LaunchRequest) -> io::Result<(Child, OwnedFd, OwnedFd)> {
    let (program, arguments) = request
        .command
        .split_first()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "command must not be empty"))?;
    // Watch the daemon before the app exists. PR_SET_PDEATHSIG would fire when the daemon *thread*
    // that started this launcher ends, so the daemon process is watched instead.
    let daemon = pidfd(request.daemon_pid)?;
    if unsafe { libc::getppid() } != request.daemon_pid {
        return Err(io::Error::other("the daemon exited before the app was started"));
    }
    let mut command = Command::new(program);
    command
        .args(arguments)
        .envs(&request.environment)
        .stdin(Stdio::null())
        .stdout(File::create(&request.stdout)?)
        .stderr(File::create(&request.stderr)?)
        .process_group(0);
    if let Some(directory) = &request.directory {
        command.current_dir(directory);
    }
    let launcher = std::process::id() as libc::pid_t;
    unsafe {
        // This launcher starts the app from its main thread, which lives as long as it does.
        command.pre_exec(move || {
            if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) == -1 {
                return Err(io::Error::last_os_error());
            }
            if libc::getppid() != launcher {
                return Err(io::Error::from_raw_os_error(libc::ESRCH));
            }
            Ok(())
        });
    }
    let mut child = command.spawn()?;
    match pidfd(child.id() as i32) {
        Ok(exited) => Ok((child, daemon, exited)),
        Err(error) => {
            let _ = stop_group(&mut child, Duration::ZERO);
            Err(error)
        }
    }
}

fn pidfd(pid: i32) -> io::Result<OwnedFd> {
    let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { OwnedFd::from_raw_fd(fd as i32) })
}

/// Returns true when the app itself ended, false when it has to be stopped.
fn wait_for_stop_or_exit(daemon: &OwnedFd, exited: &OwnedFd) -> bool {
    let watch = |fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
    let mut fds = [
        watch(exited.as_raw_fd()),
        watch(libc::STDIN_FILENO),
        watch(daemon.as_raw_fd()),
    ];
    loop {
        let ready = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, -1) };
        if ready > 0 {
            return fds[0].revents != 0;
        }
        if ready < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted {
            return false;
        }
    }
}

/// Stops the app's group. The child is reaped last: until then its pid, and so the group id,
/// cannot be reused by an unrelated process.
fn stop_group(child: &mut Child, grace: Duration) -> io::Result<std::process::ExitStatus> {
    let group = child.id() as libc::pid_t;
    if !grace.is_zero() {
        unsafe { libc::killpg(group, libc::SIGTERM) };
        let deadline = Instant::now() + grace;
        while Instant::now() < deadline && !group_ended(group) {
            std::thread::sleep(Duration::from_millis(20));
        }
    }
    unsafe { libc::killpg(group, libc::SIGKILL) };
    child.wait()
}

/// True once every member has exited. The unreaped leader still counts for `killpg`, so read /proc.
fn group_ended(group: libc::pid_t) -> bool {
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return false;
    };
    !entries.flatten().any(|entry| {
        std::fs::read_to_string(entry.path().join("stat"))
            .ok()
            .and_then(|stat| live_group(&stat))
            == Some(group)
    })
}

/// The process group in a `/proc/<pid>/stat` line, or None for a process that has exited.
fn live_group(stat: &str) -> Option<libc::pid_t> {
    let mut fields = stat.get(stat.rfind(')')? + 1..)?.split_whitespace();
    let state = fields.next()?;
    let group = fields.nth(1)?.parse().ok()?;
    (!matches!(state, "Z" | "X")).then_some(group)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stat_lines_name_the_group_of_live_processes_only() {
        assert_eq!(live_group("7 (a ) b) S 1 42 42 0"), Some(42));
        assert_eq!(live_group("7 (gone) Z 1 42 42 0"), None);
        assert_eq!(live_group("garbage"), None);
    }

    #[test]
    fn only_the_request_line_is_consumed() {
        let mut input = io::Cursor::new(b"{\"a\":1}\nstop\n".to_vec());
        assert_eq!(read_line(&mut input).unwrap(), "{\"a\":1}");
        assert_eq!(read_line(&mut input).unwrap(), "stop");
    }
}
