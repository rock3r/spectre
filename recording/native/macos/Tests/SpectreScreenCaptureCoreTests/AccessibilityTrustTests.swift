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

    func testUsesTheGeneralCheckOnOlderSystemsAndForAppsWithoutABundleIdentifier() {
        XCTAssertNil(options(bundleIdentifier: "com.example.app", perApp: false)[AccessibilityTrust.targetOption])
        XCTAssertNil(options(bundleIdentifier: nil, perApp: true)[AccessibilityTrust.targetOption])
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
