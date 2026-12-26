import CoreGraphics
import XCTest
@testable import SpectreScreenCaptureCore

final class WindowFrameSelectorTests: XCTestCase {
    func testArgumentsAcceptFrameSelectorWithNegativeOrigin() throws {
        let args = try Arguments.parse([
            "spectre-screencapture",
            "--mode",
            "screenshot",
            "--pid",
            "123",
            "--frame",
            "-1440,-20,300,200",
            "--output",
            "/tmp/spectre-frame.png",
        ])

        XCTAssertNil(args.titleContains)
        XCTAssertEqual(args.frame, WindowFrame(x: -1440, y: -20, width: 300, height: 200))
    }

    func testArgumentsRejectFrameTogetherWithTitleContains() {
        XCTAssertThrowsError(
            try Arguments.parse([
                "spectre-screencapture",
                "--pid",
                "123",
                "--title-contains",
                "Spectre/test",
                "--frame",
                "0,0,300,200",
                "--output",
                "/tmp/out.png",
            ])
        ) { error in
            XCTAssertEqual((error as? CLIError)?.code, 2)
            XCTAssertTrue((error as? CLIError)?.message.contains("mutually exclusive") == true)
        }
    }

    func testArgumentsRequireTitleOrFrameForWindowSource() {
        XCTAssertThrowsError(
            try Arguments.parse([
                "spectre-screencapture",
                "--pid",
                "123",
                "--output",
                "/tmp/out.png",
            ])
        ) { error in
            XCTAssertEqual((error as? CLIError)?.code, 2)
        }
    }

    func testArgumentsRejectEmptyFrame() {
        XCTAssertThrowsError(
            try Arguments.parse([
                "spectre-screencapture",
                "--pid",
                "123",
                "--frame",
                "0,0,0,200",
                "--output",
                "/tmp/out.png",
            ])
        ) { error in
            XCTAssertEqual((error as? CLIError)?.code, 2)
        }
    }

    func testArgumentsRejectFrameOnRegionSource() {
        XCTAssertThrowsError(
            try Arguments.parse([
                "spectre-screencapture",
                "--source",
                "region",
                "--region",
                "0,0,100,100",
                "--frame",
                "0,0,50,50",
                "--output",
                "/tmp/out.mp4",
            ])
        )
    }

    func testFrameSelectorPicksTheOnlyWindowWithThatFrame() throws {
        let candidates = [
            WindowCandidate(
                id: 1, pid: 42, title: "Main", frame: CGRect(x: 0, y: 0, width: 800, height: 600)),
            WindowCandidate(
                id: 2, pid: 42, title: nil, frame: CGRect(x: 100, y: 120, width: 300, height: 200)),
            WindowCandidate(
                id: 3, pid: 7, title: nil, frame: CGRect(x: 100, y: 120, width: 300, height: 200)),
        ]

        let selected = try selectWindow(
            candidates,
            pid: 42,
            selector: .frame(WindowFrame(x: 100, y: 120, width: 300, height: 200)))

        XCTAssertEqual(selected, 2)
    }

    func testFrameSelectorToleratesOnePointOfRounding() throws {
        let candidates = [
            WindowCandidate(
                id: 9, pid: 42, title: nil,
                frame: CGRect(x: 100.5, y: 119, width: 301, height: 199.5))
        ]

        let selected = try selectWindow(
            candidates,
            pid: 42,
            selector: .frame(WindowFrame(x: 100, y: 120, width: 300, height: 200)))

        XCTAssertEqual(selected, 9)
    }

    func testFrameSelectorReturnsNilWhenNoWindowMatches() throws {
        let candidates = [
            WindowCandidate(
                id: 1, pid: 42, title: nil, frame: CGRect(x: 0, y: 0, width: 800, height: 600)),
            WindowCandidate(
                id: 2, pid: 42, title: nil, frame: CGRect(x: 103, y: 120, width: 300, height: 200)),
        ]

        let selected = try selectWindow(
            candidates,
            pid: 42,
            selector: .frame(WindowFrame(x: 100, y: 120, width: 300, height: 200)))

        XCTAssertNil(selected)
    }

    func testFrameSelectorFailsWhenTwoWindowsShareTheFrame() {
        let candidates = [
            WindowCandidate(
                id: 1, pid: 42, title: nil, frame: CGRect(x: 100, y: 120, width: 300, height: 200)),
            WindowCandidate(
                id: 2, pid: 42, title: "Other",
                frame: CGRect(x: 100, y: 120, width: 300, height: 200)),
        ]

        XCTAssertThrowsError(
            try selectWindow(
                candidates,
                pid: 42,
                selector: .frame(WindowFrame(x: 100, y: 120, width: 300, height: 200)))
        ) { error in
            XCTAssertEqual((error as? CLIError)?.code, 7)
            XCTAssertTrue((error as? CLIError)?.message.contains("2 windows") == true)
        }
    }

    func testTitleSelectorRejectsAmbiguousSubstringMatches() throws {
        let candidates = [
            WindowCandidate(
                id: 1, pid: 42, title: nil, frame: CGRect(x: 0, y: 0, width: 10, height: 10)),
            WindowCandidate(
                id: 2, pid: 42, title: "App Spectre/abc",
                frame: CGRect(x: 0, y: 0, width: 10, height: 10)),
            WindowCandidate(
                id: 3, pid: 42, title: "Spectre/abc too",
                frame: CGRect(x: 0, y: 0, width: 10, height: 10)),
        ]

        XCTAssertThrowsError(
            try selectWindow(candidates, pid: 42, selector: .titleContains("Spectre/abc"))
        ) { error in
            XCTAssertEqual((error as? CLIError)?.code, 7)
            XCTAssertTrue((error as? CLIError)?.message.contains("2 windows") == true)
        }
    }

    func testDiscoveryWaitsWhileAClosedWindowWithTheSameTitleFadesOut() async throws {
        let frame = CGRect(x: 0, y: 0, width: 10, height: 10)
        let open = WindowCandidate(id: 1, pid: 42, title: "Same", frame: frame)
        let closing = WindowCandidate(id: 2, pid: 42, title: "Same", frame: frame)
        var polls = 0

        let selected = try await pollForWindow(
            pid: 42, selector: .titleContains("Same"), timeout: 5
        ) {
            polls += 1
            return polls < 3 ? [open, closing] : [open]
        }

        XCTAssertEqual(selected, 1)
        XCTAssertEqual(polls, 3)
    }

    func testDiscoveryStillFailsWhenTheTitleStaysAmbiguous() async {
        let frame = CGRect(x: 0, y: 0, width: 10, height: 10)
        let windows = [1, 2].map { WindowCandidate(id: $0, pid: 42, title: "Same", frame: frame) }
        do {
            _ = try await pollForWindow(pid: 42, selector: .titleContains("Same"), timeout: 0.2) {
                windows
            }
            XCTFail("two windows share the title")
        } catch {
            XCTAssertEqual((error as? CLIError)?.code, 7)
        }
    }

    func testWindowIdSelectorPicksThatWindowAndChecksItsOwner() throws {
        let frame = CGRect(x: 0, y: 0, width: 10, height: 10)
        let candidates = [
            WindowCandidate(id: "a", windowId: 100, pid: 42, title: "Same", frame: frame),
            WindowCandidate(id: "b", windowId: 101, pid: 42, title: "Same", frame: frame),
            WindowCandidate(id: "c", windowId: 102, pid: 7, title: "Same", frame: frame),
        ]

        XCTAssertEqual(try selectWindow(candidates, pid: 42, selector: .windowId(101)), "b")
        XCTAssertNil(try selectWindow(candidates, pid: 42, selector: .windowId(102)))
        XCTAssertNil(try selectWindow(candidates, pid: 42, selector: .windowId(999)))
    }

    func testArgumentsAcceptWindowIdOnItsOwn() throws {
        let args = try Arguments.parse([
            "spectre-screencapture", "--pid", "123", "--window-id", "4711",
            "--output", "/tmp/out.mp4",
        ])

        XCTAssertEqual(args.windowId, 4711)
        XCTAssertNil(args.titleContains)
        XCTAssertNil(args.frame)
    }

    func testArgumentsRejectInvalidOrCombinedWindowIds() {
        for extra in [
            ["--window-id", "0"], ["--window-id", "nope"],
            ["--window-id", "1", "--title-contains", "Main"],
            ["--window-id", "1", "--frame", "0,0,10,10"],
        ] {
            XCTAssertThrowsError(
                try Arguments.parse(
                    ["spectre-screencapture", "--pid", "123", "--output", "/tmp/out.mp4"] + extra),
                "\(extra)"
            ) { error in
                XCTAssertEqual((error as? CLIError)?.code, 2)
            }
        }
    }
}
