import Darwin
import XCTest

/// Runs the real launcher binary: it must stop everything it started, and nothing else.
final class AppLauncherTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("spectre-launcher-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: directory) }

    private var helper: String {
        Bundle(for: Self.self).bundleURL.deletingLastPathComponent()
            .appendingPathComponent("SpectreScreenCapture").path
    }

    private func request(_ command: [String], daemon: Int32 = getpid()) throws -> Data {
        try JSONSerialization.data(withJSONObject: [
            "command": command, "directory": directory.path,
            "environment": ["SPECTRE_PROBE": "set"], "daemonPid": Int(daemon),
            "stdout": directory.appendingPathComponent("out").path,
            "stderr": directory.appendingPathComponent("err").path,
        ] as [String: Any]) + Data("\n".utf8)
    }

    private func start(_ command: [String]) throws -> (Process, Pipe, Pipe) {
        let process = Process(), input = Pipe(), output = Pipe()
        process.executableURL = URL(fileURLWithPath: helper)
        process.arguments = ["app-launcher"]
        process.standardInput = input
        process.standardOutput = output
        try process.run()
        input.fileHandleForWriting.write(try request(command))
        return (process, input, output)
    }

    private func reply(_ output: Pipe) throws -> [String: Any] {
        var line = Data()
        while let byte = try output.fileHandleForReading.read(upToCount: 1), byte[0] != 0x0A {
            line.append(byte)
        }
        return try XCTUnwrap(JSONSerialization.jsonObject(with: line) as? [String: Any])
    }

    private func pid(in name: String) throws -> pid_t {
        let file = directory.appendingPathComponent(name)
        try waitUntil { (try? String(contentsOf: file, encoding: .utf8))?.hasSuffix("\n") == true }
        let text = try String(contentsOf: file, encoding: .utf8)
        return try XCTUnwrap(pid_t(text.trimmingCharacters(in: .whitespacesAndNewlines)))
    }

    private func alive(_ pid: pid_t) -> Bool { kill(pid, 0) == 0 }

    private func waitUntil(_ condition: () -> Bool) throws {
        let deadline = Date().addingTimeInterval(10)
        while !condition() {
            guard Date() < deadline else { throw TimedOut() }
            usleep(20_000)
        }
    }

    func testClosingStdinStopsTheAppAndItsChildrenOnly() throws {
        let bystander = Process()
        bystander.executableURL = URL(fileURLWithPath: "/bin/sleep")
        bystander.arguments = ["60"]
        try bystander.run()
        defer { bystander.terminate() }
        // Both ignore SIGTERM, so this also covers the forced stop.
        let script = "trap '' TERM; (trap '' TERM; sleep 60) & echo $! > child; echo $SPECTRE_PROBE; wait"
        let (launcher, input, output) = try start(["/bin/sh", "-c", script])
        let app = pid_t(try XCTUnwrap(try reply(output)["pid"] as? Int))
        let child = try pid(in: "child")
        XCTAssertTrue(alive(app) && alive(child))

        try input.fileHandleForWriting.close()

        try waitUntil { !alive(app) && !alive(child) }
        launcher.waitUntilExit()
        XCTAssertTrue(bystander.isRunning, "a process outside the group was stopped")
        XCTAssertEqual(
            try String(contentsOf: directory.appendingPathComponent("out"), encoding: .utf8), "set\n")
    }

    func testAnAppThatExitsReportsItsCodeAndLeavesNoChildren() throws {
        let (launcher, _, output) = try start(["/bin/sh", "-c", "sleep 60 & echo $! > child; exit 7"])
        XCTAssertEqual(try reply(output)["ok"] as? Bool, true)
        let child = try pid(in: "child")

        XCTAssertEqual(try reply(output)["exited"] as? Int, 7)
        try waitUntil { !alive(child) }
        launcher.waitUntilExit()
    }

    func testKillingTheDaemonStopsTheApp() throws {
        // The shell stands in for the daemon. This test keeps the launcher's stdin open, so only
        // the daemon watch, and not the end of stdin, can stop the app.
        let daemon = Process(), input = Pipe()
        daemon.executableURL = URL(fileURLWithPath: "/bin/sh")
        daemon.arguments = ["-c", "exec 3<&0; \"$0\" app-launcher <&3 & wait", helper]
        daemon.standardInput = input
        daemon.standardOutput = FileHandle.nullDevice
        try daemon.run()
        input.fileHandleForWriting.write(try request(
            ["/bin/sh", "-c", "echo $$ > app; sleep 60"], daemon: daemon.processIdentifier))
        let app = try pid(in: "app")
        XCTAssertTrue(alive(app))

        kill(daemon.processIdentifier, SIGKILL)

        try waitUntil { !alive(app) }
        daemon.waitUntilExit()
        try input.fileHandleForWriting.close()
    }

    func testACommandThatCannotStartIsReported() throws {
        let (launcher, _, output) = try start(["/nonexistent/spectre-app"])
        XCTAssertEqual(try reply(output)["ok"] as? Bool, false)
        launcher.waitUntilExit()
        XCTAssertEqual(launcher.terminationStatus, 0)
    }
}

private struct TimedOut: Error {}
