import Darwin
import Foundation

/// Runs one app for `spectre launch --app` and owns its process group.
///
/// The protocol matches the Linux helper: one request line on stdin, then `{"ok":true,"pid":N}` and
/// finally `{"exited":CODE}`. The group is stopped when stdin closes, when a further line arrives,
/// or when the daemon exits. macOS has no parent-death signal, so an app does outlive a launcher
/// that is itself killed with SIGKILL.
public enum AppLauncherCommand {
    struct Request: Decodable {
        let command: [String]
        let directory: String?
        let environment: [String: String]?
        let stdout: String
        let stderr: String
        let daemonPid: Int32
    }

    struct LaunchError: Error { let message: String }

    private static let grace: TimeInterval = 2

    public static func run() -> Int32 {
        // The daemon may be gone when the last reply is written; cleanup must still finish.
        signal(SIGPIPE, SIG_IGN)
        let queue = kqueue()
        do {
            let request = try JSONDecoder().decode(Request.self, from: readLine())
            // Watch the daemon before the app exists, so its death cannot be missed.
            try watch(queue, UInt(request.daemonPid), EVFILT_PROC, UInt32(NOTE_EXIT), "the daemon")
            guard getppid() == request.daemonPid else {
                throw LaunchError(message: "the daemon exited before the app was started")
            }
            let pid = try spawn(request)
            reply(["ok": true, "pid": Int(pid)])
            let ended = waitForStopOrExit(queue, app: pid)
            let status = stopGroup(pid, grace: ended ? 0 : grace)
            let exited = status & 0x7f == 0
            reply(["exited": exited ? Int((status >> 8) & 0xff) : NSNull()])
        } catch let error as LaunchError {
            reply(["ok": false, "error": error.message])
        } catch {
            reply(["ok": false, "error": "invalid launch request: \(error)"])
        }
        return 0
    }

    /// Reads one byte at a time, so nothing after the request is buffered away from kqueue.
    private static func readLine() -> Data {
        var line = Data()
        var byte: UInt8 = 0
        while true {
            let count = read(STDIN_FILENO, &byte, 1)
            if count < 0 && errno == EINTR { continue }
            if count != 1 || byte == 0x0A { return line }
            line.append(byte)
        }
    }

    private static func reply(_ object: [String: Any]) {
        guard var data = try? JSONSerialization.data(withJSONObject: object) else { return }
        data.append(0x0A)
        _ = data.withUnsafeBytes { write(STDOUT_FILENO, $0.baseAddress, $0.count) }
    }

    private static func watch(_ queue: Int32, _ id: UInt, _ filter: Int32, _ flags: UInt32,
                              _ what: String) throws {
        var change = kevent(ident: id, filter: Int16(filter), flags: UInt16(EV_ADD), fflags: flags,
                            data: 0, udata: nil)
        guard kevent(queue, &change, 1, nil, 0, nil) == 0 else {
            throw LaunchError(message: "could not watch \(what): \(String(cString: strerror(errno)))")
        }
    }

    private static func spawn(_ request: Request) throws -> pid_t {
        guard let program = request.command.first else {
            throw LaunchError(message: "command must not be empty")
        }
        var actions: posix_spawn_file_actions_t?
        posix_spawn_file_actions_init(&actions)
        defer { posix_spawn_file_actions_destroy(&actions) }
        let create = O_WRONLY | O_CREAT | O_TRUNC
        posix_spawn_file_actions_addopen(&actions, STDIN_FILENO, "/dev/null", O_RDONLY, 0)
        posix_spawn_file_actions_addopen(&actions, STDOUT_FILENO, request.stdout, create, 0o600)
        posix_spawn_file_actions_addopen(&actions, STDERR_FILENO, request.stderr, create, 0o600)
        if let directory = request.directory {
            posix_spawn_file_actions_addchdir_np(&actions, directory)
        }
        var attributes: posix_spawnattr_t?
        posix_spawnattr_init(&attributes)
        defer { posix_spawnattr_destroy(&attributes) }
        // A new group led by the app. The default SIGPIPE action is restored for it, and no other
        // descriptor of this launcher, such as the daemon's pipes, is passed on.
        posix_spawnattr_setpgroup(&attributes, 0)
        var defaults = sigset_t()
        sigemptyset(&defaults)
        sigaddset(&defaults, SIGPIPE)
        posix_spawnattr_setsigdefault(&attributes, &defaults)
        posix_spawnattr_setflags(&attributes, Int16(
            POSIX_SPAWN_SETPGROUP | POSIX_SPAWN_SETSIGDEF | POSIX_SPAWN_CLOEXEC_DEFAULT))
        let environment = ProcessInfo.processInfo.environment
            .merging(request.environment ?? [:]) { _, new in new }
        var arguments = request.command.map { strdup($0) } + [nil]
        var variables = environment.map { strdup("\($0.key)=\($0.value)") } + [nil]
        defer { (arguments + variables).forEach { free($0) } }
        var pid: pid_t = 0
        let error = posix_spawnp(&pid, program, &actions, &attributes, &arguments, &variables)
        guard error == 0 else {
            throw LaunchError(message: "could not start \(program): \(String(cString: strerror(error)))")
        }
        return pid
    }

    /// Returns true when the app itself ended, false when it has to be stopped.
    private static func waitForStopOrExit(_ queue: Int32, app: pid_t) -> Bool {
        do {
            try watch(queue, UInt(STDIN_FILENO), EVFILT_READ, 0, "stdin")
            try watch(queue, UInt(app), EVFILT_PROC, UInt32(NOTE_EXIT), "the app")
        } catch {
            // An app that has already exited cannot be watched; otherwise stop it to be safe.
            return !isRunning(app)
        }
        var event = kevent()
        while true {
            let count = kevent(queue, nil, 0, &event, 1, nil)
            if count < 0 && errno == EINTR { continue }
            return count == 1 && event.filter == Int16(EVFILT_PROC) && event.ident == UInt(app)
        }
    }

    /// The app is reaped last: until then its pid, and so the group id, cannot be reused.
    private static func stopGroup(_ group: pid_t, grace: TimeInterval) -> Int32 {
        if grace > 0 {
            killpg(group, SIGTERM)
            let deadline = Date().addingTimeInterval(grace)
            while Date() < deadline, groupIsRunning(group) { usleep(20_000) }
        }
        killpg(group, SIGKILL)
        var status: Int32 = 0
        while waitpid(group, &status, 0) < 0 && errno == EINTR {}
        return status
    }

    private static func groupIsRunning(_ group: pid_t) -> Bool {
        var pids = [pid_t](repeating: 0, count: 4096)
        let bytes = Int32(pids.count * MemoryLayout<pid_t>.size)
        let count = proc_listpgrppids(group, &pids, bytes)
        return count > 0 && pids.prefix(Int(count)).contains(where: isRunning)
    }

    private static func isRunning(_ pid: pid_t) -> Bool {
        var info = proc_bsdinfo()
        let size = Int32(MemoryLayout<proc_bsdinfo>.size)
        return pid > 0 && proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &info, size) == size
            && info.pbi_status != UInt32(SZOMB)
    }
}
