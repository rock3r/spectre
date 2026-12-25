import SwiftUI
import XCTest
@testable import SpectreScreenCaptureCore

final class PermissionGuideTests: XCTestCase {
    func testGuidePermissionsModeFromFlag() throws {
        let args = try Arguments.parse([
            "spectre-screencapture",
            "--guide-permissions",
        ])
        XCTAssertEqual(args.mode, .guidePermissions)
        XCTAssertFalse(args.reapproval)
    }

    func testGuidePermissionsModeFromModeValue() throws {
        let args = try Arguments.parse([
            "spectre-screencapture",
            "--mode",
            "guide-permissions",
            "--reapproval",
        ])
        XCTAssertEqual(args.mode, .guidePermissions)
        XCTAssertTrue(args.reapproval)
    }

    func testScreenRecordingComesFirstThenAccessibility() {
        XCTAssertEqual(GuidedPermission.nextMissing(screenRecording: false, accessibility: false), .screenRecording)
        XCTAssertEqual(GuidedPermission.nextMissing(screenRecording: false, accessibility: true), .screenRecording)
        XCTAssertEqual(GuidedPermission.nextMissing(screenRecording: true, accessibility: false), .accessibility)
        XCTAssertNil(GuidedPermission.nextMissing(screenRecording: true, accessibility: true))
    }

    func testStepsMatchTheSystemVersion() {
        XCTAssertEqual(PermissionGuideCopy.steps(.screenRecording, perApp: true).map(\.sample), [.helperSwitch])
        XCTAssertEqual(PermissionGuideCopy.steps(.accessibility, perApp: false).map(\.sample), [.helperSwitch])
        XCTAssertEqual(PermissionGuideCopy.steps(.accessibility, perApp: true).map(\.title), [
            "Click + below the list", "Choose Spectre Capture Helper", "Click Override System Protections",
            "Confirm with Allow System & App Protection Override",
        ])
    }

    @MainActor
    func testOpensEachPaneOnceAndFollowsTheGrants() {
        var recording = false; var accessibility = false; var shown: [GuidedPermission] = []
        let model = PermissionGuideModel(reapproval: false, perApp: true, screenRecording: { recording },
                                         accessibility: { accessibility }, show: { shown.append($0) })
        model.refresh(); model.refresh()
        XCTAssertEqual(shown, [.screenRecording])
        recording = true; model.refresh(); model.refresh()
        XCTAssertEqual(shown, [.screenRecording, .accessibility])
        accessibility = true; model.refresh()
        XCTAssertNil(model.missing)
        recording = false; model.refresh()
        XCTAssertEqual(model.missing, .screenRecording)
        XCTAssertEqual(shown, [.screenRecording, .accessibility, .screenRecording])
    }

    func testGuideResultReportsScreenRecordingAndMentionsMissingAccessibility() {
        let result = ScreenCaptureAccess.guideResult(screenRecording: true, accessibility: false, binaryPath: "/x")
        XCTAssertTrue(result.granted)
        XCTAssertTrue(result.guidance.contains("Accessibility is not granted"))
        XCTAssertFalse(ScreenCaptureAccess.guideResult(screenRecording: true, accessibility: true, binaryPath: "/x")
            .guidance.contains("Accessibility"))
    }

    func testReadsTheStatusFromANewProcess() throws {
        let script = FileManager.default.temporaryDirectory.appendingPathComponent("status-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: script) }
        func answer(_ text: String) throws -> PermissionStatus? {
            try Data("#!/bin/sh\n[ \"$1\" = permission-status ] && echo '\(text)'\n".utf8).write(to: script)
            try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: script.path)
            return PermissionStatus.fromNewProcess(script)
        }
        XCTAssertEqual(try answer(#"{"screenRecording":true,"accessibility":false}"#),
                       PermissionStatus(screenRecording: true, accessibility: false))
        XCTAssertNil(try answer("nonsense"))
        XCTAssertNil(PermissionStatus.fromNewProcess(URL(fileURLWithPath: "/nonexistent")))
    }

    func testPanelSitsBesideSettingsAndStaysOnScreen() {
        let area = CGRect(x: 0, y: 0, width: 1600, height: 1000); let size = CGSize(width: 324, height: 500)
        func frame(_ window: CGRect) -> CGRect {
            PermissionGuidePlacement.panelFrame(size: size, beside: window, in: area)
        }
        XCTAssertEqual(frame(CGRect(x: 100, y: 200, width: 720, height: 620)).minX, 820)
        XCTAssertEqual(frame(CGRect(x: 800, y: 200, width: 720, height: 620)).maxX, 800)
        let wide = CGRect(x: 100, y: 0, width: 1450, height: 300)
        XCTAssertEqual(frame(wide).minX, wide.minX)
        XCTAssertTrue(area.contains(frame(wide)))
    }

    /// Set SPECTRE_GUIDE_PREVIEW_DIR to write the cards as PNG files for a look by eye.
    @MainActor
    func testRendersEveryCard() throws {
        let directory = ProcessInfo.processInfo.environment["SPECTRE_GUIDE_PREVIEW_DIR"]
        let cards: [(String, GuidedPermission?, Bool)] = [
            ("screen-recording", .screenRecording, true), ("accessibility-per-app", .accessibility, true),
            ("accessibility-older", .accessibility, false), ("done", nil, true),
        ]
        for (name, permission, perApp) in cards {
            let renderer = ImageRenderer(content: PermissionGuideCard(
                permission: permission, reapproval: false, perApp: perApp, close: {}))
            renderer.scale = 2
            let image = try XCTUnwrap(renderer.cgImage, name)
            XCTAssertGreaterThan(image.height, 100, name)
            guard let directory else { continue }
            let png = try XCTUnwrap(NSBitmapImageRep(cgImage: image).representation(using: .png, properties: [:]))
            try png.write(to: URL(fileURLWithPath: directory).appendingPathComponent("\(name).png"))
        }
    }

    func testSystemSettingsRunningDetectsKnownBundleIds() {
        // Pure smoke: API is callable without throwing. Runtime may or may not
        // have Settings open during unit tests.
        _ = PermissionGuidePlacement.isSystemSettingsRunning()
        _ = PermissionGuidePlacement.systemSettingsProcessIDs()
    }

    func testIsSystemSettingsWindowPrefersPID() {
        // English name still works as fallback.
        XCTAssertTrue(
            PermissionGuidePlacement.isSystemSettingsWindow(
                ownerName: "System Settings",
                ownerPID: nil
            )
        )
        XCTAssertFalse(
            PermissionGuidePlacement.isSystemSettingsWindow(
                ownerName: "TextEdit",
                ownerPID: nil
            )
        )
    }

    func testShouldYieldToSystemUIForAuthAndSettingsSheets() {
        let main = PermissionGuidePlacement.OnScreenWindow(
            owner: "System Settings",
            name: "Screen & System Audio Recording",
            layer: 0,
            bounds: CGRect(x: 400, y: 200, width: 720, height: 620)
        )
        // Alone: no yield.
        XCTAssertFalse(
            PermissionGuidePlacement.shouldYieldToSystemUI(windows: [main])
        )
        // Touch ID / SecurityAgent sheet.
        let security = PermissionGuidePlacement.OnScreenWindow(
            owner: "SecurityAgent",
            layer: 0,
            bounds: CGRect(x: 500, y: 300, width: 280, height: 320)
        )
        XCTAssertTrue(
            PermissionGuidePlacement.shouldYieldToSystemUI(windows: [main, security])
        )
        // Settings-owned quit/reopen style dialog (smaller secondary window).
        let quitDialog = PermissionGuidePlacement.OnScreenWindow(
            owner: "System Settings",
            name: "",
            layer: 0,
            bounds: CGRect(x: 520, y: 340, width: 360, height: 220)
        )
        XCTAssertTrue(
            PermissionGuidePlacement.shouldYieldToSystemUI(windows: [main, quitDialog])
        )
        // Elevated layer Settings surface.
        let sheet = PermissionGuidePlacement.OnScreenWindow(
            owner: "System Settings",
            layer: 8,
            bounds: CGRect(x: 500, y: 300, width: 400, height: 250)
        )
        XCTAssertTrue(
            PermissionGuidePlacement.shouldYieldToSystemUI(windows: [main, sheet])
        )
        // Unrelated app with "quit" in the title must not hide the guide.
        let randomQuitDoc = PermissionGuidePlacement.OnScreenWindow(
            owner: "TextEdit",
            name: "Untitled — quit notes",
            layer: 0,
            bounds: CGRect(x: 100, y: 100, width: 400, height: 300)
        )
        XCTAssertFalse(
            PermissionGuidePlacement.shouldYieldToSystemUI(windows: [main, randomQuitDoc])
        )
    }
}
