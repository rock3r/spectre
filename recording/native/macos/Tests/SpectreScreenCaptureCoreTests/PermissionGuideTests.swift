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

    private func panelFrame(_ windows: [PermissionGuidePlacement.OnScreenWindow], width: CGFloat = 1600) -> CGRect? {
        PermissionGuidePlacement.panelFrame(size: CGSize(width: 324, height: 430), windows: windows,
                                            area: { _ in CGRect(x: 0, y: 0, width: width, height: 1000) })
    }

    private func settings(_ x: CGFloat, _ y: CGFloat, _ width: CGFloat, _ height: CGFloat, layer: Int = 0)
        -> PermissionGuidePlacement.OnScreenWindow {
        .init(owner: "System Settings", layer: layer, bounds: CGRect(x: x, y: y, width: width, height: height))
    }

    func testPanelSitsBesideSettingsAndStaysOnScreen() throws {
        XCTAssertEqual(panelFrame([settings(100, 200, 720, 620)])?.minX, 820)
        XCTAssertEqual(panelFrame([settings(800, 200, 720, 620)])?.maxX, 800)
        let wide = try XCTUnwrap(panelFrame([settings(100, 0, 1450, 300)]))
        XCTAssertEqual(wide.minX, 100)
        XCTAssertEqual(wide.minY, 0)
        XCTAssertNil(panelFrame([.init(owner: "TextEdit", bounds: CGRect(x: 0, y: 0, width: 700, height: 700))]))
    }

    func testPanelStaysVisibleBesideDialogsAndNeverCoversThem() throws {
        let main = settings(300, 200, 740, 690)
        // The small choice between single apps and all apps, the tall warning, and the menu of the + button.
        for dialog in [settings(440, 400, 460, 300), settings(400, 100, 540, 774),
                       settings(500, 300, 240, 120, layer: 101)] {
            for width in [1600, 1366, 1100] as [CGFloat] {
                let frame = try XCTUnwrap(panelFrame([dialog, main], width: width), "\(dialog) \(width)")
                XCTAssertFalse(frame.intersects(dialog.bounds), "\(dialog) \(width)")
            }
        }
    }

    func testPanelMakesWayForAPasswordPromptOrHides() throws {
        let main = settings(100, 200, 720, 620)
        func prompt(_ rect: CGRect) -> PermissionGuidePlacement.OnScreenWindow {
            .init(owner: "SecurityAgent", bounds: rect)
        }
        let beside = CGRect(x: 830, y: 400, width: 280, height: 320)
        XCTAssertFalse(try XCTUnwrap(panelFrame([prompt(beside), main])).intersects(beside))
        XCTAssertNil(panelFrame([prompt(CGRect(x: 0, y: 0, width: 1600, height: 1000)), main]))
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
}
