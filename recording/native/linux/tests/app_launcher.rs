//! Runs the real launcher binary: it must stop everything it started, and nothing else.

use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::time::{Duration, Instant};

const HELPER: &str = env!("CARGO_BIN_EXE_spectre-wayland-helper");

struct Launcher {
    process: Child,
    stdin: Option<ChildStdin>,
    stdout: BufReader<ChildStdout>,
    directory: PathBuf,
}

impl Launcher {
    fn start(name: &str, script: &str) -> (Self, serde_json::Value) {
        let directory =
            std::env::temp_dir().join(format!("spectre-launcher-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&directory).unwrap();
        let mut process = Command::new(HELPER)
            .arg("app-launcher")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let stdin = process.stdin.take();
        let stdout = BufReader::new(process.stdout.take().unwrap());
        let mut launcher = Self { process, stdin, stdout, directory };
        let request = launcher.request(script, std::process::id());
        launcher.send(&request);
        let reply = launcher.read();
        (launcher, reply)
    }

    fn request(&self, script: &str, daemon_pid: u32) -> String {
        serde_json::json!({
            "command": ["/bin/sh", "-c", script],
            "directory": self.directory,
            "environment": {"SPECTRE_PROBE": "set"},
            "stdout": self.directory.join("out"),
            "stderr": self.directory.join("err"),
            "daemonPid": daemon_pid,
        })
        .to_string()
    }

    fn send(&mut self, line: &str) {
        writeln!(self.stdin.as_mut().unwrap(), "{line}").unwrap();
    }

    fn read(&mut self) -> serde_json::Value {
        let mut line = String::new();
        self.stdout.read_line(&mut line).unwrap();
        serde_json::from_str(&line).unwrap()
    }

    fn pid_in(&self, file: &str) -> u32 {
        let path = self.directory.join(file);
        wait_until(|| std::fs::read_to_string(&path).is_ok_and(|text| text.ends_with('\n')));
        std::fs::read_to_string(path).unwrap().trim().parse().unwrap()
    }
}

impl Drop for Launcher {
    fn drop(&mut self) {
        drop(self.stdin.take());
        let _ = self.process.wait();
        let _ = std::fs::remove_dir_all(&self.directory);
    }
}

fn alive(pid: u32) -> bool {
    std::fs::read_to_string(Path::new("/proc").join(pid.to_string()).join("stat"))
        .is_ok_and(|stat| !stat.contains(") Z "))
}

fn wait_until(condition: impl Fn() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while !condition() {
        assert!(Instant::now() < deadline, "timed out");
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[test]
fn closing_stdin_stops_the_app_and_its_children_only() {
    let mut bystander = Command::new("sleep").arg("60").spawn().unwrap();
    // Both ignore SIGTERM, so this also covers the forced stop.
    let (mut launcher, reply) = Launcher::start(
        "stop",
        "trap '' TERM; (trap '' TERM; sleep 60) & echo $! > child; echo $SPECTRE_PROBE; wait",
    );
    assert_eq!(reply["ok"], true, "{reply}");
    let app = reply["pid"].as_u64().unwrap() as u32;
    let child = launcher.pid_in("child");
    assert!(alive(app) && alive(child));
    assert_eq!(std::fs::read_to_string(launcher.directory.join("out")).unwrap(), "set\n");

    drop(launcher.stdin.take());

    wait_until(|| !alive(app) && !alive(child));
    assert!(alive(bystander.id()), "a process outside the group was stopped");
    bystander.kill().unwrap();
    bystander.wait().unwrap();
}

#[test]
fn an_app_that_exits_reports_its_code_and_leaves_no_children() {
    let (mut launcher, reply) = Launcher::start("exit", "sleep 60 & echo $! > child; exit 7");
    assert_eq!(reply["ok"], true, "{reply}");
    let child = launcher.pid_in("child");

    assert_eq!(launcher.read()["exited"], 7);
    wait_until(|| !alive(child));
}

#[test]
fn killing_the_daemon_stops_the_app() {
    let directory = std::env::temp_dir().join(format!("spectre-launcher-daemon-{}", std::process::id()));
    std::fs::create_dir_all(&directory).unwrap();
    // The shell stands in for the daemon. A copy of the launcher's stdin stays open in this test,
    // so only the daemon watch, and not the end of stdin, can stop the app.
    let (reader, mut writer) = std::os::unix::net::UnixStream::pair().unwrap();
    let mut daemon = Command::new("/bin/sh")
        // A background command's stdin is /dev/null, so pass the pipe through another descriptor.
        .args(["-c", "exec 3<&0; \"$0\" app-launcher <&3 & wait", HELPER])
        .current_dir(&directory)
        .stdin(std::os::fd::OwnedFd::from(reader))
        .stdout(Stdio::null())
        .spawn()
        .unwrap();
    let app_file = directory.join("app");
    let request = serde_json::json!({
        "command": ["/bin/sh", "-c", "echo $$ > app; sleep 60"],
        "directory": directory, "stdout": "/dev/null", "stderr": "/dev/null",
        "daemonPid": daemon.id(),
    });
    writeln!(writer, "{request}").unwrap();
    wait_until(|| std::fs::read_to_string(&app_file).is_ok_and(|text| text.ends_with('\n')));
    let app: u32 = std::fs::read_to_string(&app_file).unwrap().trim().parse().unwrap();
    assert!(alive(app));

    daemon.kill().unwrap();
    daemon.wait().unwrap();

    wait_until(|| !alive(app));
    drop(writer);
    std::fs::remove_dir_all(&directory).unwrap();
}

#[test]
fn a_command_that_cannot_start_is_reported() {
    let (mut launcher, _) = Launcher::start("missing", "exit 0");
    let mut request: serde_json::Value =
        serde_json::from_str(&launcher.request("", std::process::id())).unwrap();
    request["command"] = serde_json::json!(["/nonexistent/spectre-app"]);
    drop(launcher.stdin.take());
    launcher.process.wait().unwrap();
    let mut process = Command::new(HELPER)
        .arg("app-launcher")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    writeln!(process.stdin.as_mut().unwrap(), "{request}").unwrap();
    let mut line = String::new();
    BufReader::new(process.stdout.take().unwrap()).read_line(&mut line).unwrap();
    let reply: serde_json::Value = serde_json::from_str(&line).unwrap();
    assert_eq!(reply["ok"], false);
    assert!(process.wait().unwrap().success());
}
