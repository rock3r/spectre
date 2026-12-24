import AppKit
import ApplicationServices
import CoreGraphics
import Foundation

/// Native macOS window discovered from CGWindowListCopyWindowInfo.
struct MacNativeWindow: Equatable {
    let id: UInt32
    let title: String?
    let bounds: AccessibilityBounds
}

enum MacWindowFilter {
    /// Keep normal-layer, on-screen windows of [pid]. CGWindowListCopyWindowInfo reports the
    /// owner pid explicitly, so PID reuse cannot be papered over by a title match.
    private static func rectFrom(_ rawBounds: [String: Any]) -> CGRect? {
        var rect = CGRect.zero
        guard CGRectMakeWithDictionaryRepresentation(rawBounds as CFDictionary, &rect),
              rect.width > 0, rect.height > 0 else { return nil }
        return rect
    }

    static func filter(_ infos: [[String: Any]], pid: pid_t) -> [MacNativeWindow] {
        infos.compactMap { info in
            guard let owner = info[kCGWindowOwnerPID as String] as? NSNumber,
                  owner.int32Value == pid,
                  let layer = info[kCGWindowLayer as String] as? NSNumber,
                  layer.intValue == 0,
                  let number = info[kCGWindowNumber as String] as? NSNumber,
                  let rawBounds = info[kCGWindowBounds as String] as? [String: Any],
                  rectFrom(rawBounds) != nil else {
                return nil
            }
            let rect = rectFrom(rawBounds)!
            let title = (info[kCGWindowName as String] as? String).flatMap { $0.isEmpty ? nil : $0 }
            return MacNativeWindow(id: number.uint32Value, title: title,
                bounds: AccessibilityBounds(x: Int(rect.origin.x.rounded()),
                    y: Int(rect.origin.y.rounded()),
                    width: Int(rect.width.rounded()),
                    height: Int(rect.height.rounded())))
        }
    }
}

/// A process that owns at least one normal, on-screen window.
struct MacWindowOwner: Equatable {
    let pid: pid_t
    let titles: [String]

    static func list() -> [MacWindowOwner]? {
        let options: CGWindowListOption = [.optionOnScreenOnly, .excludeDesktopElements]
        return (CGWindowListCopyWindowInfo(options, kCGNullWindowID) as? [[String: Any]]).map(group)
    }

    static func group(_ infos: [[String: Any]]) -> [MacWindowOwner] {
        let pids = Set(infos.compactMap { ($0[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value })
        return pids.sorted().compactMap { pid in
            let windows = MacWindowFilter.filter(infos, pid: pid)
            return windows.isEmpty ? nil : .init(pid: pid, titles: windows.compactMap(\.title))
        }
    }
}

struct MacProviderWindow {
    let element: AXUIElement
    let title: String?
    let bounds: AccessibilityBounds?
}

enum MacProviderCorrelation {
    private static let tolerance = 2

    /// A candidate filter only: without a public exact AX-to-CGWindowID join, a unique
    /// same-title/same-frame AX window may be retained as the provider frame, but it never
    /// becomes a joined capture binding.
    static func uniqueMatch(_ native: MacNativeWindow,
                            providerWindows: [MacProviderWindow]) -> MacProviderWindow? {
        let matches = providerWindows.filter { candidate in
            guard let bounds = candidate.bounds else { return false }
            guard candidate.title == native.title else { return false }
            return abs(bounds.x - native.bounds.x) <= tolerance &&
                abs(bounds.y - native.bounds.y) <= tolerance &&
                abs(bounds.width - native.bounds.width) <= tolerance &&
                abs(bounds.height - native.bounds.height) <= tolerance
        }
        return matches.count == 1 ? matches[0] : nil
    }
}

/// Pure binding ledger used by the session catalog tests.
struct MacWindowBindingLedger {
    private(set) var nativeIds: Set<UInt32> = []
    private(set) var providerIds: Set<UInt32> = []

    mutating func refresh(native: [MacNativeWindow], providerMatches: [UInt32: Bool]) {
        let current = Set(native.map(\.id))
        nativeIds = current
        providerIds = Set(
            providerMatches.filter { $0.value && current.contains($0.key) }.map { $0.key })
    }
}

/// Retained window catalog for one pinned macOS process.
final class MacAppWindowCatalog {
    private let pid: pid_t
    private var ledger = MacWindowBindingLedger()
    private var retainedProvider: [UInt32: MacProviderWindow] = [:]

    init(pid: pid_t) { self.pid = pid }

    func refresh() -> [MacNativeWindow]? {
        let infos = CGWindowListCopyWindowInfo(
            [.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]]
            ?? []
        let windows = MacWindowFilter.filter(infos, pid: pid)
        let providers = readProviderWindows()
        var matches: [UInt32: Bool] = [:]
        for window in windows {
            if let match = MacProviderCorrelation.uniqueMatch(window, providerWindows: providers) {
                matches[window.id] = true
                retainedProvider[window.id] = match
            } else {
                retainedProvider.removeValue(forKey: window.id)
            }
        }
        ledger.refresh(native: windows, providerMatches: matches)
        return windows
    }

    func hasProviderBinding(_ id: UInt32) -> Bool {
        ledger.providerIds.contains(id)
    }

    private func readProviderWindows() -> [MacProviderWindow] {
        let app = AXUIElementCreateApplication(pid)
        var raw: CFTypeRef?
        guard AXUIElementCopyAttributeValue(app, kAXWindowsAttribute as CFString, &raw) == .success,
              let elements = raw as? [AXUIElement] else {
            return []
        }
        return elements.map { element in
            var titleValue: CFTypeRef?
            _ = AXUIElementCopyAttributeValue(element, kAXTitleAttribute as CFString, &titleValue)
            let title = (titleValue as? String).flatMap { $0.isEmpty ? nil : $0 }
            return MacProviderWindow(element: element, title: title, bounds: frame(of: element))
        }
    }

    private func frame(of element: AXUIElement) -> AccessibilityBounds? {
        var positionValue: CFTypeRef?
        var sizeValue: CFTypeRef?
        guard AXUIElementCopyAttributeValue(element, kAXPositionAttribute as CFString,
                                            &positionValue) == .success,
              AXUIElementCopyAttributeValue(element, kAXSizeAttribute as CFString,
                                            &sizeValue) == .success,
              let positionAX = positionValue, let sizeAX = sizeValue,
              CFGetTypeID(positionAX) == AXValueGetTypeID(),
              CFGetTypeID(sizeAX) == AXValueGetTypeID() else {
            return nil
        }
        var point = CGPoint.zero
        var size = CGSize.zero
        guard AXValueGetValue(positionAX as! AXValue, .cgPoint, &point),
              AXValueGetValue(sizeAX as! AXValue, .cgSize, &size) else {
            return nil
        }
        return AccessibilityBounds(x: Int(point.x.rounded()), y: Int(point.y.rounded()),
            width: Int(size.width.rounded()), height: Int(size.height.rounded()))
    }
}

enum MacScreenMapping {
    /// CGWindow bounds use top-left global coordinates; NSScreen frames use bottom-left.
    static func appKitRect(from bounds: AccessibilityBounds, primaryHeight: CGFloat) -> CGRect {
        CGRect(x: CGFloat(bounds.x), y: primaryHeight - CGFloat(bounds.y) - CGFloat(bounds.height),
               width: CGFloat(bounds.width), height: CGFloat(bounds.height))
    }

    static func screen(for bounds: AccessibilityBounds, screens: [CGRect],
                       primaryHeight: CGFloat) -> Int? {
        let rect = appKitRect(from: bounds, primaryHeight: primaryHeight)
        return screens.firstIndex { $0.intersects(rect) }
    }
}

extension MacNativeWindow {
    private func screen() -> NSScreen? {
        let screens = NSScreen.screens
        let primaryHeight = screens.first?.frame.height ?? NSScreen.main?.frame.height ?? 0
        if let index = MacScreenMapping.screen(for: bounds, screens: screens.map(\.frame),
                                               primaryHeight: primaryHeight),
           index < screens.count {
            return screens[index]
        }
        return NSScreen.main
    }

    func scale() -> Double? {
        screen().map { Double($0.backingScaleFactor) }
    }

    func displayName() -> String? {
        screen()?.localizedName
    }
}
