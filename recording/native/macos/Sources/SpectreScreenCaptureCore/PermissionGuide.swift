import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
import SwiftUI

// Guided permission setup (#192, #758). Human-only: `spectre permissions request` starts it.
// Capture and app sessions never do; they fail with a structured error instead.
//
// The panel shows the next clicks beside the System Settings window. It does not mark the real
// controls, because finding them would need permission to control System Settings. The position of
// a window is public, so the panel can follow it.

enum GuidedPermission: Equatable {
    case screenRecording, accessibility

    static func nextMissing(screenRecording: Bool, accessibility: Bool) -> GuidedPermission? {
        if !screenRecording { return .screenRecording }
        return accessibility ? nil : .accessibility
    }

    var deepLink: String {
        self == .screenRecording ? ScreenCaptureAccess.deepLink : accessibilityDeepLink
    }

    /// Puts the helper into the list, or under Recently Requested. macOS may show its own message.
    func request() {
        switch self {
        case .screenRecording: _ = CGRequestScreenCaptureAccess()
        case .accessibility: AccessibilityTrust.requestAllApps()
        }
    }
}

struct PermissionGuideStep: Equatable {
    /// A copy of the control to look for.
    enum Sample: Equatable {
        case none, helperSwitch, addButton, recentlyRequested
    }
    let title: String
    var hint: String?
    var sample: Sample = .none
}

enum PermissionGuideCopy {
    static let helperName = "Spectre Capture Helper"

    static func title(_ permission: GuidedPermission, reapproval: Bool) -> String {
        switch permission {
        case .screenRecording: reapproval ? "Allow Screen Recording again" : "Allow Screen Recording"
        case .accessibility: "Allow Accessibility"
        }
    }

    static func reason(_ permission: GuidedPermission) -> String {
        switch permission {
        case .screenRecording: "Spectre captures a window or screen only when you or an agent asks for it."
        case .accessibility: "Only app sessions need this. They read and control the app you test."
        }
    }

    /// The system's message stays open after the permission is there, and an app cannot close it.
    static let systemMessage = "macOS may also show its own message. You can close it."

    static func steps(_ permission: GuidedPermission, perApp: Bool) -> [PermissionGuideStep] {
        guard permission == .accessibility, perApp else {
            return [.init(title: "Turn on this switch",
                          hint: "Not in the list? Click + below it and choose \(helperName).",
                          sample: .helperSwitch)]
        }
        return [
            .init(title: "Click + below the list", sample: .addButton),
            .init(title: "Choose \(helperName)", hint: "Not there? Click Choose App… and find it.",
                  sample: .recentlyRequested),
            .init(title: "Click Override System Protections",
                  hint: "Not Choose Apps: apps you build yourself often cannot be allowed one by one."),
            .init(title: "Confirm with Allow System & App Protection Override"),
        ]
    }
}

// MARK: - Placement

/// All rects use AppKit coordinates (origin bottom-left).
enum PermissionGuidePlacement {
    /// Beside the window. With no space on either side, over its sidebar and not over the list.
    static func panelFrame(size: CGSize, beside window: CGRect, in area: CGRect) -> CGRect {
        var x = window.maxX
        if x + size.width > area.maxX { x = window.minX - size.width }
        if x < area.minX { x = max(area.minX, window.minX) }
        let y = max(min(window.midY - size.height / 2, area.maxY - size.height), area.minY)
        return CGRect(x: x.rounded(), y: y.rounded(), width: size.width, height: size.height)
    }

    static func visibleArea(for window: CGRect) -> CGRect? {
        func overlap(_ screen: NSScreen) -> CGFloat {
            let common = screen.frame.intersection(window)
            return common.isNull ? 0 : common.width * common.height
        }
        return NSScreen.screens.max { overlap($0) < overlap($1) }?.visibleFrame
    }

    /// PIDs for System Settings / Preferences (bundle-ID based — locale-safe).
    static func systemSettingsProcessIDs() -> Set<pid_t> {
        var pids = Set<pid_t>()
        for app in NSRunningApplication.runningApplications(withBundleIdentifier: "com.apple.SystemSettings")
        {
            pids.insert(app.processIdentifier)
        }
        for app in NSRunningApplication.runningApplications(
            withBundleIdentifier: "com.apple.systempreferences"
        ) {
            pids.insert(app.processIdentifier)
        }
        // English-name fallback when bundle queries are empty (older OS edge cases).
        if pids.isEmpty {
            for app in NSWorkspace.shared.runningApplications
            where app.localizedName == "System Settings" || app.localizedName == "System Preferences"
            {
                pids.insert(app.processIdentifier)
            }
        }
        return pids
    }

    /// Whether a CG window belongs to System Settings (prefer PID over localized owner name).
    static func isSystemSettingsWindow(ownerName: String, ownerPID: pid_t?) -> Bool {
        if let ownerPID, systemSettingsProcessIDs().contains(ownerPID) {
            return true
        }
        // Fallback for tests / when process list is empty mid-launch.
        return ownerName == "System Settings" || ownerName == "System Preferences"
    }

    /// Whether System Settings / Preferences is still running (any Space).
    /// `optionOnScreenOnly` window list misses other Spaces — use this to distinguish
    /// Space switch (keep waiting) from the user quitting Settings (recover / exit).
    static func isSystemSettingsRunning() -> Bool {
        !systemSettingsProcessIDs().isEmpty
    }

    static func systemSettingsWindowBoundsFromCG() -> CGRect? {
        guard
            let infoList = CGWindowListCopyWindowInfo(
                [.optionOnScreenOnly, .excludeDesktopElements],
                kCGNullWindowID
            ) as? [[String: Any]]
        else {
            return nil
        }

        let settingsPIDs = systemSettingsProcessIDs()
        for info in infoList {
            let owner = info[kCGWindowOwnerName as String] as? String ?? ""
            let ownerPID = info[kCGWindowOwnerPID as String] as? pid_t
            // Prefer PID match (works when kCGWindowOwnerName is localized).
            let isSettings: Bool
            if let ownerPID, settingsPIDs.contains(ownerPID) {
                isSettings = true
            } else {
                isSettings = owner == "System Settings" || owner == "System Preferences"
            }
            guard isSettings else { continue }
            let layer = info[kCGWindowLayer as String] as? Int ?? 0
            guard layer == 0 else { continue }
            guard let boundsDict = info[kCGWindowBounds as String] as? NSDictionary,
                let cgRect = CGRect(dictionaryRepresentation: boundsDict)
            else {
                continue
            }
            guard cgRect.width > 100, cgRect.height > 100 else { continue }
            return cgWindowBoundsToAppKit(cgRect)
        }
        return nil
    }

    /// CGWindow bounds: origin top-left of main display.
    static func cgWindowBoundsToAppKit(_ cg: CGRect) -> CGRect {
        let main = NSScreen.screens.first(where: { $0.frame.origin == .zero }) ?? NSScreen.main
            ?? NSScreen.screens[0]
        let cocoaY = main.frame.maxY - cg.origin.y - cg.height
        return CGRect(x: cg.origin.x, y: cocoaY, width: cg.width, height: cg.height)
    }

    /// On-screen window snapshot used for system-UI detection (testable).
    struct OnScreenWindow: Equatable {
        var owner: String
        var name: String
        var layer: Int
        var bounds: CGRect
        var ownerPID: pid_t?

        init(
            owner: String,
            name: String = "",
            layer: Int = 0,
            bounds: CGRect,
            ownerPID: pid_t? = nil
        ) {
            self.owner = owner
            self.name = name
            self.layer = layer
            self.bounds = bounds
            self.ownerPID = ownerPID
        }
    }

    /// Touch ID, password, and System Settings sheets/alerts — bar must yield (hide).
    static func isAuthenticationUIVisible() -> Bool {
        shouldYieldToSystemUI(windows: onScreenWindows())
    }

    static func onScreenWindows() -> [OnScreenWindow] {
        guard
            let infoList = CGWindowListCopyWindowInfo(
                [.optionOnScreenOnly, .excludeDesktopElements],
                kCGNullWindowID
            ) as? [[String: Any]]
        else {
            return []
        }
        var result: [OnScreenWindow] = []
        for info in infoList {
            let owner = info[kCGWindowOwnerName as String] as? String ?? ""
            let name = info[kCGWindowName as String] as? String ?? ""
            let layer = info[kCGWindowLayer as String] as? Int ?? 0
            let ownerPID = info[kCGWindowOwnerPID as String] as? pid_t
            guard let boundsDict = info[kCGWindowBounds as String] as? NSDictionary,
                let cgRect = CGRect(dictionaryRepresentation: boundsDict),
                cgRect.width > 2,
                cgRect.height > 2
            else {
                continue
            }
            result.append(
                OnScreenWindow(
                    owner: owner,
                    name: name,
                    layer: layer,
                    bounds: cgRect,
                    ownerPID: ownerPID
                )
            )
        }
        return result
    }

    /// Pure: whether the guide HUD should hide so system UI is not obscured.
    static func shouldYieldToSystemUI(windows: [OnScreenWindow]) -> Bool {
        let authOwners: Set<String> = [
            "SecurityAgent",
            "coreautha",
            "coreauthd",
            "localauthenticationd",
        ]
        func isAuthOwner(_ owner: String) -> Bool {
            authOwners.contains(owner)
                || owner.localizedCaseInsensitiveContains("LocalAuthentication")
                || owner.localizedCaseInsensitiveContains("SecurityAgent")
        }
        func isSettingsWindow(_ w: OnScreenWindow) -> Bool {
            isSystemSettingsWindow(ownerName: w.owner, ownerPID: w.ownerPID)
        }
        for w in windows {
            let owner = w.owner
            if isAuthOwner(owner) {
                // Ignore tiny helper surfaces; real auth sheets are sizable.
                if w.bounds.width > 160, w.bounds.height > 80 {
                    return true
                }
            }
            // Named auth / quit-reopen surfaces — only for Settings / auth agents.
            // Unrelated apps with "quit" in the title must not hide the guide.
            let n = w.name
            if (isAuthOwner(owner) || isSettingsWindow(w)),
                n.localizedCaseInsensitiveContains("Touch ID")
                    || n.localizedCaseInsensitiveContains("Use Password")
                    || n.localizedCaseInsensitiveContains("reopen")
                    || n.localizedCaseInsensitiveContains("quit")
            {
                if w.bounds.width > 160, w.bounds.height > 80 {
                    return true
                }
            }
        }

        // System Settings sheets / alerts: extra windows or elevated layer.
        // Touch ID and "quit & reopen" are Settings-owned dialogs, not always SecurityAgent.
        let settings = windows.filter { isSettingsWindow($0) }
        if settings.contains(where: { $0.layer != 0 }) {
            return true
        }
        if settings.count >= 2 {
            // Main privacy window is large; sheets/alerts are smaller overlays.
            let sorted = settings.sorted {
                ($0.bounds.width * $0.bounds.height) > ($1.bounds.width * $1.bounds.height)
            }
            if let main = sorted.first {
                for dialog in sorted.dropFirst() {
                    let area = dialog.bounds.width * dialog.bounds.height
                    let mainArea = main.bounds.width * main.bounds.height
                    // Dialog-sized secondary Settings window (Touch ID, quit/reopen, etc.).
                    if area < mainArea * 0.55,
                        dialog.bounds.width > 200,
                        dialog.bounds.height > 120
                    {
                        return true
                    }
                }
            }
        }
        return false
    }
}

// MARK: - App

@MainActor
final class PermissionGuideModel: ObservableObject {
    /// The permission to explain now, or nil when both are there.
    @Published private(set) var missing: GuidedPermission?
    let reapproval: Bool
    let perApp: Bool
    private let screenRecording: () -> Bool
    private let accessibility: () -> Bool
    private let show: (GuidedPermission) -> Void
    private var shown: GuidedPermission?

    init(reapproval: Bool, perApp: Bool, screenRecording: @escaping () -> Bool,
         accessibility: @escaping () -> Bool, show: @escaping (GuidedPermission) -> Void) {
        self.reapproval = reapproval
        self.perApp = perApp
        self.screenRecording = screenRecording
        self.accessibility = accessibility
        self.show = show
    }

    /// Opens the matching pane once each time the permission to explain changes.
    func refresh() {
        let next = GuidedPermission.nextMissing(screenRecording: screenRecording(), accessibility: accessibility())
        if next != missing { missing = next }
        guard let next, next != shown else { return }
        shown = next
        show(next)
    }
}

/// The permissions as a new process sees them. A running process can miss a change: on macOS 27.3 the
/// guide was still told "not trusted" long after the person had allowed control of all apps.
struct PermissionStatus: Codable, Equatable {
    static let command = "permission-status"
    var screenRecording: Bool
    var accessibility: Bool

    static func current() -> Self {
        Self(screenRecording: CGPreflightScreenCaptureAccess(),
             accessibility: AccessibilityTrust.isAllowedForAllApps())
    }

    /// Asks a new copy of [executable], which inherits this process's identity. Nil if it gives no answer.
    static func fromNewProcess(_ executable: URL) -> Self? {
        let process = Process()
        let output = Pipe()
        process.executableURL = executable
        process.arguments = [command]
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = output
        do { try process.run() } catch { return nil }
        let data = output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        return try? JSONDecoder().decode(Self.self, from: data)
    }
}

public enum PermissionStatusCommand {
    public static let name = PermissionStatus.command

    public static func run() -> Int32 {
        guard let data = try? JSONEncoder().encode(PermissionStatus.current()) else { return 5 }
        FileHandle.standardOutput.write(data)
        return 0
    }
}

/// Asks again and again in the background, and keeps the last answer.
private final class PermissionWatch: @unchecked Sendable {
    private static let interval: TimeInterval = 0.5
    private let lock = NSLock()
    private var last: PermissionStatus

    init(_ first: PermissionStatus) { last = first }

    var status: PermissionStatus {
        lock.lock(); defer { lock.unlock() }
        return last
    }

    func update(_ executable: URL) {
        guard let next = PermissionStatus.fromNewProcess(executable) else { return }
        lock.lock(); defer { lock.unlock() }
        last = next
    }

    func start(_ executable: URL) {
        Thread.detachNewThread { [self] in
            while true { update(executable); Thread.sleep(forTimeInterval: Self.interval) }
        }
    }
}

private final class QuitHandler: NSObject, NSApplicationDelegate {
    private let quit: () -> Never

    init(quit: @escaping () -> Never) { self.quit = quit }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply { quit() }
}

public enum PermissionGuideApp {
    private static let settingsGoneExit: TimeInterval = 25
    private static let doneDelay: TimeInterval = 3

    @MainActor
    public static func run(binaryPath: String, reapproval: Bool) {
        let executable = Bundle.main.executableURL ?? URL(fileURLWithPath: binaryPath)
        let watch = PermissionWatch(.current())
        // Screen Recording decides the result. Accessibility is only needed for app sessions.
        func finish() -> Never {
            let status = watch.status
            let result = ScreenCaptureAccess.guideResult(
                screenRecording: status.screenRecording, accessibility: status.accessibility,
                binaryPath: binaryPath)
            FileHandle.standardOutput.write(Data(result.jsonLine.utf8))
            exit(status.screenRecording ? 0 : 6)
        }
        if watch.status == PermissionStatus(screenRecording: true, accessibility: true) { finish() }
        watch.start(executable)

        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        // Without this, "Quit & Reopen" in System Settings ends the guide without a result.
        let quitHandler = QuitHandler {
            if HelperRelay.canRestart(ProcessInfo.processInfo.environment) { exit(HelperRelay.restartExit) }
            finish()
        }
        app.delegate = quitHandler
        let model = PermissionGuideModel(
            reapproval: reapproval, perApp: AccessibilityTrust.supportsPerApp,
            screenRecording: { watch.status.screenRecording }, accessibility: { watch.status.accessibility },
            show: { permission in
                permission.request()
                if let url = URL(string: permission.deepLink) { NSWorkspace.shared.open(url) }
            })
        model.refresh()

        let view = NSHostingView(rootView: PermissionGuideView(model: model, close: { finish() }))
        let panel = NSPanel(contentRect: CGRect(origin: .zero, size: view.fittingSize),
                            styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        panel.level = .floating
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.hasShadow = false
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.collectionBehavior = [.transient, .fullScreenAuxiliary]
        panel.contentView = view

        var settingsGoneSince: Date?
        var doneSince: Date?
        let timer = Timer(timeInterval: 0.15, repeats: true) { _ in
            MainActor.assumeIsolated {
                model.refresh()
                if model.missing == nil {
                    let since = doneSince ?? Date()
                    doneSince = since
                    if Date().timeIntervalSince(since) > doneDelay { finish() }
                } else { doneSince = nil }
                // A closed System Settings ends the guide, so that the caller does not wait for minutes.
                if PermissionGuidePlacement.isSystemSettingsRunning() { settingsGoneSince = nil } else {
                    let since = settingsGoneSince ?? Date()
                    settingsGoneSince = since
                    if Date().timeIntervalSince(since) > settingsGoneExit { finish() }
                }
                // Never cover Touch ID, a password field or a Settings sheet.
                guard !PermissionGuidePlacement.isAuthenticationUIVisible(),
                      let window = PermissionGuidePlacement.systemSettingsWindowBoundsFromCG(),
                      let area = PermissionGuidePlacement.visibleArea(for: window) else {
                    panel.orderOut(nil)
                    return
                }
                let frame = PermissionGuidePlacement.panelFrame(size: view.fittingSize, beside: window, in: area)
                if panel.frame != frame { panel.setFrame(frame, display: true) }
                if !panel.isVisible { panel.orderFront(nil) }
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        withExtendedLifetime(quitHandler) { app.run() }
        exit(6)
    }
}

// MARK: - Views

struct PermissionGuideView: View {
    @ObservedObject var model: PermissionGuideModel
    let close: () -> Void

    var body: some View {
        PermissionGuideCard(permission: model.missing, reapproval: model.reapproval, perApp: model.perApp,
                            close: close)
    }
}

struct PermissionGuideCard: View {
    let permission: GuidedPermission?
    let reapproval: Bool
    let perApp: Bool
    let close: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(permission.map { PermissionGuideCopy.title($0, reapproval: reapproval) } ?? "All set")
                    .font(.headline)
                Spacer()
                Button(action: close) { Image(systemName: "xmark.circle.fill") }
                    .buttonStyle(.plain)
                    .foregroundStyle(.secondary)
                    .accessibilityLabel("Close")
            }
            if let permission {
                Text(PermissionGuideCopy.reason(permission)).font(.caption).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                Text(PermissionGuideCopy.systemMessage).font(.caption).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                let steps = PermissionGuideCopy.steps(permission, perApp: perApp)
                ForEach(Array(steps.enumerated()), id: \.offset) { index, step in
                    PermissionGuideStepView(number: index + 1, step: step)
                }
            } else {
                Label("You can close System Settings.", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.green)
            }
        }
        .padding(16)
        .frame(width: 300)
        .background(Color(nsColor: .windowBackgroundColor), in: RoundedRectangle(cornerRadius: 18))
        .overlay { RoundedRectangle(cornerRadius: 18).stroke(Color.primary.opacity(0.12)) }
        .padding(12)
    }
}

private struct PermissionGuideStepView: View {
    let number: Int
    let step: PermissionGuideStep

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Text("\(number)").font(.caption.bold()).frame(width: 20, height: 20)
                .background(Color.accentColor.opacity(0.3), in: Circle())
            VStack(alignment: .leading, spacing: 6) {
                Text(step.title).font(.callout.weight(.medium)).fixedSize(horizontal: false, vertical: true)
                sample
                if let hint = step.hint {
                    Text(hint).font(.caption).foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder private var sample: some View {
        switch step.sample {
        case .none: EmptyView()
        case .helperSwitch:
            row { helper; Spacer(minLength: 0); switchOn }
        case .addButton:
            HStack(spacing: 10) {
                Image(systemName: "plus").foregroundStyle(Color.accentColor).frame(width: 22, height: 22)
                    .overlay { RoundedRectangle(cornerRadius: 6).stroke(Color.accentColor, lineWidth: 2) }
                Image(systemName: "minus").foregroundStyle(.tertiary)
                Spacer()
            }
            .modifier(SampleControl())
        case .recentlyRequested:
            VStack(alignment: .leading, spacing: 6) {
                Text("Recently Requested").font(.caption.bold()).foregroundStyle(.secondary)
                HStack(spacing: 8) { helper; Spacer(minLength: 0) }
            }
            .modifier(SampleControl())
        }
    }

    @ViewBuilder private var helper: some View {
        Image(nsImage: NSWorkspace.shared.icon(forFile: Bundle.main.bundlePath)).resizable()
            .frame(width: 22, height: 22)
        Text(PermissionGuideCopy.helperName).font(.callout)
    }

    /// Drawn by hand: a real switch looks gray here, because the panel is never the active window.
    private var switchOn: some View {
        Capsule().fill(Color.accentColor).frame(width: 34, height: 18)
            .overlay(alignment: .trailing) { Capsule().fill(.white).frame(width: 20, height: 14).padding(2) }
    }

    private func row<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        HStack(spacing: 8, content: content).modifier(SampleControl())
    }
}

/// The look of a control in System Settings. It takes no clicks.
private struct SampleControl: ViewModifier {
    func body(content: Content) -> some View {
        content.padding(8)
            .background(Color(nsColor: .textBackgroundColor), in: RoundedRectangle(cornerRadius: 10))
            .overlay { RoundedRectangle(cornerRadius: 10).stroke(Color.accentColor, lineWidth: 2) }
            .allowsHitTesting(false)
            .accessibilityElement(children: .combine)
    }
}
