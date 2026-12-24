import AppKit
import ApplicationServices

/// Whether macOS lets the helper read and control one app. Never prompts.
///
/// Since macOS 27.3 people allow control per app, and `AXIsProcessTrusted` is true as soon as any one
/// app is allowed. So the check has to name the app.
enum AccessibilityTrust {
    // The values of kAXTrustedCheckOptionPrompt and kAXTrustedCheckOptionTargetBundleIdentifier.
    // SDKs before 27.3 do not have the second constant.
    static let promptOption = "AXTrustedCheckOptionPrompt"
    static let targetOption = "AXTrustedCheckOptionTargetBundleIdentifier"

    static var supportsPerApp: Bool {
        if #available(macOS 27.3, *) { return true }
        return false
    }

    static func isAllowed(pid: pid_t) -> Bool {
        isAllowed(bundleIdentifier: NSRunningApplication(processIdentifier: pid)?.bundleIdentifier,
                  perApp: supportsPerApp,
                  check: { AXIsProcessTrustedWithOptions($0 as CFDictionary) })
    }

    /// An app without a bundle identifier cannot be named, so the general check has to do. A read of
    /// an app that is not allowed then fails with `apiDisabled`, which is reported the same way.
    static func isAllowed(bundleIdentifier: String?, perApp: Bool,
                          check: ([String: Any]) -> Bool) -> Bool {
        var options: [String: Any] = [promptOption: false]
        if perApp, let bundleIdentifier { options[targetOption] = bundleIdentifier }
        return check(options)
    }
}
