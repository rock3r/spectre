import XCTest
@testable import SpectreScreenCaptureCore

final class AccessibilityTrustTests: XCTestCase {
    private func options(bundleIdentifier: String?, perApp: Bool) -> [String: Any] {
        var seen: [String: Any] = [:]
        _ = AccessibilityTrust.isAllowed(bundleIdentifier: bundleIdentifier, perApp: perApp) {
            seen = $0
            return true
        }
        return seen
    }

    func testNamesTheTargetAppWherePermissionIsPerApp() {
        let seen = options(bundleIdentifier: "com.example.app", perApp: true)
        XCTAssertEqual(seen[AccessibilityTrust.targetOption] as? String, "com.example.app")
    }

    func testUsesTheGeneralCheckOnOlderSystems() {
        XCTAssertNil(options(bundleIdentifier: "com.example.app", perApp: false)[AccessibilityTrust.targetOption])
        XCTAssertNil(options(bundleIdentifier: nil, perApp: false)[AccessibilityTrust.targetOption])
    }

    func testAnAppWithoutABundleIdentifierNeedsControlOfAllApps() throws {
        guard AccessibilityTrust.supportsPerApp else { throw XCTSkip("needs macOS 27.3") }
        let all = try XCTUnwrap(AccessibilityTrust.allApplications)
        XCTAssertEqual(options(bundleIdentifier: nil, perApp: true)[AccessibilityTrust.targetOption] as? String, all)
    }

    func testControlOfOneAppIsNotControlOfAllApps() throws {
        guard AccessibilityTrust.supportsPerApp else { throw XCTSkip("needs macOS 27.3") }
        // AXIsProcessTrusted, the check without a target, is true here.
        XCTAssertFalse(AccessibilityTrust.isAllowedForAllApps(perApp: true) {
            [nil, "com.example.app"].contains($0[AccessibilityTrust.targetOption] as? String)
        })
    }

    func testNeverPrompts() {
        for perApp in [true, false] {
            let seen = options(bundleIdentifier: "com.example.app", perApp: perApp)
            XCTAssertEqual(seen[AccessibilityTrust.promptOption] as? Bool, false)
        }
    }

    func testReturnsTheAnswerForTheTarget() {
        XCTAssertFalse(AccessibilityTrust.isAllowed(bundleIdentifier: "com.example.other", perApp: true) {
            $0[AccessibilityTrust.targetOption] == nil
        })
    }
}
