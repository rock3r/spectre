import ApplicationServices
import CoreGraphics
import Foundation

/// Makes the helper's own permissions apply when another program starts it.
///
/// macOS checks Screen Recording and Accessibility against the *responsible* process. For a child
/// process that is the program that started it (a terminal, an IDE, sshd), so a grant to Spectre
/// Capture Helper is ignored. An app started through LaunchServices is responsible for itself.
///
/// When the starting program has no permission, three processes take part:
/// - the relay: the process Spectre started. It copies stdio, forwards SIGTERM and returns the exit code.
/// - the host: the same app, started with `open`. It only runs and watches the worker.
/// - the worker: a child of the host, so the helper app is responsible for it. It does the work.
public enum HelperRelay {
    static let hostFlag = "--spectre-relay-host"
    static let workerVariable = "SPECTRE_HELPER_RELAYED"
    private static let forwardedVariables = ["SPECTRE_RECORDING_RESULT"]
    private static let startTimeoutMs: Int32 = 10_000
    private static let failureExit: Int32 = 5
    /// The worker was asked to quit and wants to go on in a new process.
    static let restartExit: Int32 = 75
    private static let lastAttempt = 2

    /// System Settings offers to quit and reopen an app that gets Screen Recording. It reopens the app
    /// without its arguments, so the host starts the worker again instead. Once is enough, and it
    /// keeps a logout from being answered with new workers.
    static func canRestart(_ environment: [String: String]) -> Bool {
        guard let attempt = environment[workerVariable].flatMap({ Int($0) }) else { return false }
        return attempt < lastAttempt
    }

    /// Returns only when this process should do the work itself.
    public static func runIfNeeded(_ argv: [String]) {
        if argv.count > 4, argv[1] == hostFlag {
            runHost(statusPath: argv[2], relayPid: pid_t(argv[3]) ?? 0, directory: argv[4],
                    arguments: Array(argv.dropFirst(5)))
        }
        let bundle = Bundle.main
        guard needsRelay(
            arguments: Array(argv.dropFirst()),
            isApp: bundle.bundleURL.pathExtension == "app" && bundle.bundleIdentifier != nil,
            isWorker: ProcessInfo.processInfo.environment[workerVariable] != nil,
            screenRecording: { CGPreflightScreenCaptureAccess() },
            accessibility: { AccessibilityTrust.isAllowedForAllApps() })
        else { return }
        runRelay(app: bundle.bundleURL, arguments: Array(argv.dropFirst()))
    }

    static func needsRelay(arguments: [String], isApp: Bool, isWorker: Bool,
                           screenRecording: () -> Bool, accessibility: () -> Bool) -> Bool {
        guard isApp, !isWorker else { return false }
        // It must stay a child of the daemon, and it needs no permission itself.
        if arguments == ["app-launcher"] { return false }
        if arguments == ["accessibility-snapshot"] || arguments == ["accessibility-session"] {
            return !accessibility()
        }
        // These ask for the helper's own permission, so the starting program's grant does not count.
        if arguments.contains("--guide-permissions") { return true }
        if let index = arguments.firstIndex(of: "--mode"), index + 1 < arguments.count,
           ["guide-permissions", "request"].contains(arguments[index + 1]) { return true }
        return !screenRecording()
    }

    // MARK: Relay

    private static func runRelay(app: URL, arguments: [String]) -> Never {
        signal(SIGPIPE, SIG_IGN)
        // Block SIGTERM until the host is known, so that a stop during startup is not lost.
        signal(SIGTERM, SIG_IGN)
        let terminate = DispatchSource.makeSignalSource(signal: SIGTERM, queue: .global())
        let hostPid = HostPid()
        terminate.setEventHandler { hostPid.terminate() }
        terminate.resume()

        var template = Array((NSTemporaryDirectory() + "spectre-relay.XXXXXX").utf8CString)
        guard let made = mkdtemp(&template) else { fail("could not create a private folder") }
        let directory = String(cString: made)
        let paths = ["in", "out", "err", "status"].map { directory + "/" + $0 }
        func cleanUp() { paths.forEach { unlink($0) }; rmdir(directory) }
        // Both ends stay open here until the host has opened its own, so that nobody blocks.
        var pipes: [Int32] = []
        for path in paths {
            guard mkfifo(path, 0o600) == 0 else { cleanUp(); fail("could not create a pipe") }
            let descriptor = Darwin.open(path, O_RDWR | O_CLOEXEC)
            guard descriptor >= 0 else { cleanUp(); fail("could not open a pipe") }
            pipes.append(descriptor)
        }
        let readers = paths.dropFirst().map { Darwin.open($0, O_RDONLY | O_NONBLOCK | O_CLOEXEC) }
        let input = Darwin.open(paths[0], O_WRONLY | O_CLOEXEC)
        guard input >= 0, readers.allSatisfy({ $0 >= 0 }) else { cleanUp(); fail("could not open a pipe") }
        readers.forEach { _ = fcntl($0, F_SETFL, 0) }

        let open = Process()
        open.executableURL = URL(fileURLWithPath: "/usr/bin/open")
        var options = ["-g", "-n", "--stdin", paths[0], "--stdout", paths[1], "--stderr", paths[2]]
        for name in forwardedVariables {
            if let value = ProcessInfo.processInfo.environment[name] { options += ["--env", "\(name)=\(value)"] }
        }
        open.arguments = options + [app.path, "--args", hostFlag, paths[3], "\(getpid())",
                                    FileManager.default.currentDirectoryPath] + arguments
        // stdout is the helper's protocol, so nothing else may write to it.
        open.standardOutput = FileHandle.standardError
        open.standardInput = FileHandle.nullDevice
        do { try open.run() } catch { cleanUp(); fail("could not run open: \(error)") }
        open.waitUntilExit()
        guard open.terminationStatus == 0 else { cleanUp(); fail("open failed (\(open.terminationStatus))") }

        var status = StatusReader(descriptor: readers[2])
        guard let first = status.next(timeoutMs: startTimeoutMs), let pid = pid_t(first) else {
            cleanUp(); fail("the helper app did not start")
        }
        hostPid.set(pid)
        cleanUp()
        pipes.forEach { close($0) }

        Thread.detachNewThread { copy(from: STDIN_FILENO, to: input); close(input) }
        let output = DispatchGroup()
        for (source, target) in [(readers[0], STDOUT_FILENO), (readers[1], STDERR_FILENO)] {
            output.enter()
            Thread.detachNewThread { copy(from: source, to: target); output.leave() }
        }
        let code = status.next(timeoutMs: -1).flatMap { Int32($0) }
        output.wait()
        guard let code else { fail("the helper app ended without a result") }
        exit(code)
    }

    private static func fail(_ message: String) -> Never {
        FileHandle.standardError.write(Data(
            "spectre-screencapture: could not start Spectre Capture Helper as its own app: \(message)\n".utf8))
        exit(failureExit)
    }

    private static func copy(from source: Int32, to target: Int32) {
        var buffer = [UInt8](repeating: 0, count: 65_536)
        while true {
            let count = read(source, &buffer, buffer.count)
            if count < 0, errno == EINTR { continue }
            guard count > 0 else { return }
            var offset = 0
            while offset < count {
                let written = buffer.withUnsafeBytes { write(target, $0.baseAddress! + offset, count - offset) }
                if written < 0, errno == EINTR { continue }
                guard written > 0 else { return }
                offset += written
            }
        }
    }

    // MARK: Host

    private static func runHost(statusPath: String, relayPid: pid_t, directory: String,
                                arguments: [String]) -> Never {
        signal(SIGPIPE, SIG_IGN)
        let status = Darwin.open(statusPath, O_WRONLY | O_CLOEXEC)
        guard status >= 0, relayPid > 0 else { exit(failureExit) }
        func report(_ line: String) { _ = line.withCString { write(status, $0, strlen($0)) } }

        let current = CurrentWorker()
        func start(attempt: Int) -> (Process, DispatchSemaphore) {
            let worker = Process()
            worker.executableURL = Bundle.main.executableURL
            worker.arguments = arguments
            worker.currentDirectoryURL = URL(fileURLWithPath: directory)
            worker.environment = ProcessInfo.processInfo.environment
                .merging([workerVariable: "\(attempt)"]) { $1 }
            let ended = DispatchSemaphore(value: 0)
            worker.terminationHandler = { _ in ended.signal() }
            do { try current.start(worker) } catch { exit(failureExit) }
            return (worker, ended)
        }

        signal(SIGTERM, SIG_IGN)
        var attempt = 1
        var (worker, ended) = start(attempt: attempt)
        let terminate = DispatchSource.makeSignalSource(signal: SIGTERM, queue: .global())
        terminate.setEventHandler { current.terminate() }
        terminate.resume()
        // A killed relay cannot forward anything. SIGTERM lets a recording finish its file first.
        let relayGone = {
            current.terminate()
            DispatchQueue.global().asyncAfter(deadline: .now() + 10) { current.kill() }
        }
        let relay = DispatchSource.makeProcessSource(identifier: relayPid, eventMask: .exit, queue: .global())
        relay.setEventHandler(handler: relayGone)
        relay.resume()
        if kill(relayPid, 0) != 0, errno == ESRCH { relayGone() }

        report("\(getpid())\n")
        ended.wait()
        while worker.terminationReason == .exit, worker.terminationStatus == restartExit,
              attempt < lastAttempt, !current.isStopping {
            attempt += 1
            (worker, ended) = start(attempt: attempt)
            ended.wait()
        }
        let code = worker.terminationReason == .uncaughtSignal
            ? 128 + worker.terminationStatus : worker.terminationStatus
        report("\(code)\n")
        withExtendedLifetime((terminate, relay)) { exit(0) }
    }
}

/// The worker that runs now. A stop also reaches a worker that starts later.
private final class CurrentWorker: @unchecked Sendable {
    private let lock = NSLock()
    private var worker: Process?
    private var stopping = false

    var isStopping: Bool {
        lock.lock(); defer { lock.unlock() }
        return stopping
    }

    func start(_ next: Process) throws {
        lock.lock(); defer { lock.unlock() }
        try next.run()
        worker = next
        if stopping { next.terminate() }
    }

    func terminate() {
        lock.lock(); defer { lock.unlock() }
        stopping = true
        worker?.terminate()
    }

    func kill() {
        lock.lock(); defer { lock.unlock() }
        if let worker, worker.isRunning { Darwin.kill(worker.processIdentifier, SIGKILL) }
    }
}

/// The host's pid once known. A stop that arrives earlier is delivered as soon as it is.
private final class HostPid: @unchecked Sendable {
    private let lock = NSLock()
    private var pid: pid_t?
    private var stopRequested = false

    func set(_ value: pid_t) {
        lock.lock(); defer { lock.unlock() }
        pid = value
        if stopRequested { kill(value, SIGTERM) }
    }

    func terminate() {
        lock.lock(); defer { lock.unlock() }
        stopRequested = true
        if let pid { kill(pid, SIGTERM) }
    }
}

private struct StatusReader {
    let descriptor: Int32
    private var pending: [UInt8] = []

    init(descriptor: Int32) { self.descriptor = descriptor }

    /// The next line, or nil on timeout or when the host is gone.
    mutating func next(timeoutMs: Int32) -> String? {
        while true {
            if let end = pending.firstIndex(of: 0x0A) {
                let line = String(decoding: pending[..<end], as: UTF8.self)
                pending.removeSubrange(...end)
                return line
            }
            var poller = pollfd(fd: descriptor, events: Int16(POLLIN), revents: 0)
            let ready = poll(&poller, 1, timeoutMs)
            if ready < 0, errno == EINTR { continue }
            guard ready > 0 else { return nil }
            var buffer = [UInt8](repeating: 0, count: 64)
            let count = read(descriptor, &buffer, buffer.count)
            if count < 0, errno == EINTR { continue }
            guard count > 0 else { return nil }
            pending += buffer[..<count]
        }
    }
}
