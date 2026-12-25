import AppKit
import ApplicationServices
import Darwin

/// Whether macOS lets the helper read and control one app. Never prompts.
///
/// Since macOS 27.3 people allow control per app, and `AXIsProcessTrusted` is true as soon as any one
/// app is allowed. So a check has to name the app, or ask for all of them.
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

    /// An app without a bundle identifier cannot be allowed by itself, so it needs control of all apps.
    static func isAllowed(bundleIdentifier: String?, perApp: Bool,
                          check: ([String: Any]) -> Bool) -> Bool {
        guard perApp, let bundleIdentifier else { return isAllowedForAllApps(perApp: perApp, check: check) }
        return check([promptOption: false, targetOption: bundleIdentifier])
    }

    /// The value of kAXTrustedCheckTargetAllApplications. Its header asks to use the constant and not a
    /// copy of its value, and SDKs before 27.3 do not have it, so it is looked up in the system.
    static let allApplications: String? = {
        let everywhere = UnsafeMutableRawPointer(bitPattern: -2)
        guard let symbol = dlsym(everywhere, "kAXTrustedCheckTargetAllApplications") else { return nil }
        return symbol.assumingMemoryBound(to: CFString.self).pointee as String
    }()

    static func isAllowedForAllApps() -> Bool {
        isAllowedForAllApps(perApp: supportsPerApp, check: { AXIsProcessTrustedWithOptions($0 as CFDictionary) })
    }

    static func isAllowedForAllApps(perApp: Bool, check: ([String: Any]) -> Bool) -> Bool {
        guard let options = allAppsOptions(prompt: false, perApp: perApp) else { return false }
        return check(options)
    }

    /// Lets macOS ask the person. Only the permission guide may call this.
    static func requestAllApps() {
        guard let options = allAppsOptions(prompt: true, perApp: supportsPerApp) else { return }
        _ = AXIsProcessTrustedWithOptions(options as CFDictionary)
    }

    private static func allAppsOptions(prompt: Bool, perApp: Bool) -> [String: Any]? {
        guard perApp else { return [promptOption: prompt] }
        return allApplications.map { [promptOption: prompt, targetOption: $0] }
    }
}
