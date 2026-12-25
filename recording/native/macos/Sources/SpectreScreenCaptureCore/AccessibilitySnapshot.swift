import AppKit
import ApplicationServices
import CoreGraphics
import Darwin
import Foundation

private let attributes: [String] = [
    kAXRoleAttribute, kAXSubroleAttribute, kAXTitleAttribute, kAXDescriptionAttribute, "AXLabel",
    kAXValueAttribute, kAXEnabledAttribute, kAXFocusedAttribute, kAXSelectedAttribute,
    kAXPositionAttribute, kAXSizeAttribute, kAXIdentifierAttribute, kAXChildrenAttribute,
]
private var accessibilitySettingsPath: String {
    // macOS 27.3 renamed the pane and lets people allow single apps. The link still opens it.
    let pane = AccessibilityTrust.supportsPerApp ? "System & App Protection Override" : "Accessibility"
    return "System Settings → Privacy & Security → \(pane)"
}
private var accessibilityPermissionMessage: String {
    let step = AccessibilityTrust.supportsPerApp
        ? "allow Spectre Capture Helper to override system protections" : "enable the signed helper"
    return "Accessibility is not granted for Spectre Capture Helper. Open \(accessibilitySettingsPath) "
        + "(\(accessibilityDeepLink)), \(step), then retry in a new session. Spectre did not request permission."
}
let accessibilityDeepLink = "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility"

enum AccessibilityTarget: Equatable {
    case processID(pid_t)
    case windowID(String)
    case windowTitle(String, processID: pid_t?)
}

struct AccessibilitySnapshotRequest: Equatable {
    let target: AccessibilityTarget
    let maximumDepth: Int
    let maximumNodeCount: Int
    let timeoutMs: Int

    static func decode(_ data: Data) throws -> Self {
        let wire = try JSONDecoder().decode(WireRequest.self, from: data)
        guard wire.maximumDepth > 0 else { throw RequestError("maximumDepth must be positive") }
        guard wire.maximumNodeCount > 0 else { throw RequestError("maximumNodeCount must be positive") }
        guard wire.timeoutMs > 0 else { throw RequestError("timeoutMs must be positive") }
        let target: AccessibilityTarget
        let targetProcessID = try wire.target.processId.map { value in
            guard value > 0, value <= Int64(Int32.max) else {
                throw RequestError("target processId must be a positive OS PID")
            }
            return pid_t(value)
        }
        switch wire.target.type {
        case "process-id":
            guard case let .integer(value) = wire.target.value, value > 0, value <= Int64(Int32.max)
            else { throw RequestError("process-id value must be a positive OS PID") }
            target = .processID(pid_t(value))
        case "window-id":
            guard case let .string(value) = wire.target.value, !value.isEmpty else {
                throw RequestError("window-id value must be a non-empty string")
            }
            target = .windowID(value)
        case "window-title":
            guard case let .string(value) = wire.target.value, !value.isEmpty else {
                throw RequestError("window-title value must be a non-empty string")
            }
            target = .windowTitle(value, processID: targetProcessID)
        default: throw RequestError("unsupported target type \(wire.target.type)")
        }
        return Self(target: target, maximumDepth: wire.maximumDepth,
                    maximumNodeCount: wire.maximumNodeCount, timeoutMs: wire.timeoutMs)
    }
}

private struct RequestError: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}
private struct WireRequest: Decodable {
    struct Target: Decodable { let type: String; let value: JSONScalar; let processId: Int64? }
    let target: Target; let maximumDepth: Int; let maximumNodeCount: Int; let timeoutMs: Int
}
private enum JSONScalar: Decodable {
    case integer(Int64), string(String)
    init(from decoder: Decoder) throws {
        let value = try decoder.singleValueContainer()
        if let integer = try? value.decode(Int64.self) { self = .integer(integer) }
        else if let string = try? value.decode(String.self) { self = .string(string) }
        else { throw DecodingError.typeMismatch(Self.self, .init(codingPath: decoder.codingPath,
            debugDescription: "expected integer or string")) }
    }
}

struct AccessibilityBounds: Codable, Equatable {
    let x: Int; let y: Int; let width: Int; let height: Int
    func intersects(_ other: Self) -> Bool {
        width > 0 && height > 0 && other.width > 0 && other.height > 0 &&
            x < other.x + other.width && x + width > other.x &&
            y < other.y + other.height && y + height > other.y
    }
}
struct AccessibilityWindowSnapshot: Codable, Equatable {
    let key: String; let title: String?; let bounds: AccessibilityBounds
    let boundsSpace = "screen"

    enum CodingKeys: String, CodingKey { case key, title, bounds, boundsSpace }
    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(key, forKey: .key)
        try container.encode(title, forKey: .title)
        try container.encode(bounds, forKey: .bounds)
        try container.encode(boundsSpace, forKey: .boundsSpace)
    }
}
struct AccessibilityNodeSnapshot: Codable, Equatable {
    let key: String; let parentKey: String?; let id: String?; let platformRole: String?
    let role: String?; let name: String?; let states: [String]; let value: String?
    let bounds: AccessibilityBounds; let onScreen: Bool

    enum CodingKeys: String, CodingKey {
        case key, parentKey, id, platformRole, role, name, states, value, bounds, onScreen
    }
    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(key, forKey: .key)
        try container.encode(parentKey, forKey: .parentKey)
        try container.encode(id, forKey: .id)
        try container.encode(platformRole, forKey: .platformRole)
        try container.encode(role, forKey: .role)
        try container.encode(name, forKey: .name)
        try container.encode(states, forKey: .states)
        try container.encode(value, forKey: .value)
        try container.encode(bounds, forKey: .bounds)
        try container.encode(onScreen, forKey: .onScreen)
    }
}
struct AccessibilitySnapshot: Codable, Equatable {
    let schemaVersion = 2; let source = "os-accessibility"; let capturedAt: String
    var windows: [AccessibilityWindowSnapshot]; var nodes: [AccessibilityNodeSnapshot]
    var notes: [String]
}
enum AccessibilityCaptureError: Error {
    case targetNotFound(String), noAccessibilityTree(String)
    case limitReached(AccessibilitySnapshot, String), timeout(AccessibilitySnapshot?)
    case permissionMissing
}
enum TraversalTruncation: Equatable { case depth, nodeCount }
struct LoadedAccessibilityNode {
    let id: String?; let role: String?; let subrole: String?; let title: String?
    let description: String?; let label: String?; let value: String?
    let enabled: Bool?; let focusable: Bool?; let focused: Bool?; let selected: Bool?
    let bounds: AccessibilityBounds
    let children: [LoadedAccessibilityNode]; let truncated: TraversalTruncation?
    /// The platform element behind this node, kept so `act` uses exactly what was read.
    var live: AnyObject? = nil
}
protocol AccessibilityTree {
    var windows: [AccessibilityWindowSnapshot] { get }
    var roots: [LoadedAccessibilityNode] { get }
    var trailingTruncation: TraversalTruncation? { get }
}
extension AccessibilityTree { var trailingTruncation: TraversalTruncation? { nil } }

struct SyntheticAccessibilityNode {
    let loaded: LoadedAccessibilityNode
    static func node(id: String?, role: String? = "AXGroup", subrole: String? = nil,
                     title: String? = nil, description: String? = nil, label: String? = nil,
                     value: String? = nil, enabled: Bool? = true, focused: Bool? = false,
                     focusable: Bool? = nil, selected: Bool? = false,
                     bounds: AccessibilityBounds = .init(x: 0, y: 0, width: 10, height: 10),
                     children: [Self] = []) -> Self {
        Self(loaded: .init(id: id, role: role, subrole: subrole, title: title,
            description: description, label: label, value: value, enabled: enabled,
            focusable: focusable, focused: focused, selected: selected, bounds: bounds,
            children: children.map(\.loaded),
            truncated: nil))
    }
}
struct SyntheticAccessibilityTree: AccessibilityTree {
    let windows: [AccessibilityWindowSnapshot]; let roots: [LoadedAccessibilityNode]
    init(windowBounds: AccessibilityBounds = .init(x: 0, y: 0, width: 100, height: 100),
         roots: [SyntheticAccessibilityNode]) {
        windows = [.init(key: "w0", title: "Fixture", bounds: windowBounds)]
        self.roots = roots.map(\.loaded)
    }
    init(windowBounds: AccessibilityBounds = .init(x: 0, y: 0, width: 100, height: 100),
         loadedRoots: [LoadedAccessibilityNode]) {
        windows = loadedRoots.indices.map {
            .init(key: "w\($0)", title: "Fixture", bounds: windowBounds)
        }
        roots = loadedRoots
    }
}

enum AccessibilitySnapshotBuilder {
    static func capture(tree: AccessibilityTree, maximumDepth: Int, maximumNodeCount: Int,
                        deadline: Date, now: () -> Date = Date.init,
                        retain: (String, AnyObject) -> Void = { _, _ in }) throws
        -> AccessibilitySnapshot {
        var snapshot = AccessibilitySnapshot(capturedAt: timestamp(), windows: tree.windows,
                                             nodes: [], notes: [])
        for (windowIndex, root) in tree.roots.enumerated() {
            try append(root, windowIndex: windowIndex, segment: Self.segment(root.id, fallback: 0),
                parentKey: nil, depth: 0, windowBounds: tree.windows[windowIndex].bounds,
                maximumDepth: maximumDepth, maximumNodeCount: maximumNodeCount,
                deadline: deadline, now: now, retain: retain, snapshot: &snapshot)
        }
        if tree.trailingTruncation == .nodeCount {
            throw AccessibilityCaptureError.limitReached(snapshot,
                "maximumNodeCount \(maximumNodeCount) reached")
        }
        return snapshot
    }
    private static func append(_ node: LoadedAccessibilityNode, windowIndex: Int, segment: String,
        parentKey: String?, depth: Int, windowBounds: AccessibilityBounds, maximumDepth: Int,
        maximumNodeCount: Int, deadline: Date, now: () -> Date,
        retain: (String, AnyObject) -> Void, snapshot: inout AccessibilitySnapshot) throws {
        if now() >= deadline { throw AccessibilityCaptureError.timeout(snapshot) }
        if snapshot.nodes.count >= maximumNodeCount {
            throw AccessibilityCaptureError.limitReached(snapshot,
                "maximumNodeCount \(maximumNodeCount) reached")
        }
        let key = parentKey.map { "\($0)/\(segment)" } ?? "w\(windowIndex)/\(segment)"
        snapshot.nodes.append(map(node, key: key, parentKey: parentKey, windowBounds: windowBounds))
        if let live = node.live { retain(key, live) }
        if depth == maximumDepth, !node.children.isEmpty {
            throw AccessibilityCaptureError.limitReached(snapshot, "maximumDepth \(maximumDepth) reached")
        }
        let counts = Dictionary(grouping: node.children.compactMap(\.id), by: { $0 }).mapValues(\.count)
        for (index, child) in node.children.enumerated() {
            let unique = child.id.flatMap { counts[$0] == 1 ? $0 : nil }
            try append(child, windowIndex: windowIndex, segment: Self.segment(unique, fallback: index),
                parentKey: key, depth: depth + 1, windowBounds: windowBounds,
                maximumDepth: maximumDepth, maximumNodeCount: maximumNodeCount,
                deadline: deadline, now: now, retain: retain, snapshot: &snapshot)
        }
        if let truncated = node.truncated {
            let message = truncated == .depth ? "maximumDepth \(maximumDepth) reached" :
                "maximumNodeCount \(maximumNodeCount) reached"
            throw AccessibilityCaptureError.limitReached(snapshot, message)
        }
    }
    static func segment(_ id: String?, fallback: Int) -> String {
        guard let id, !id.isEmpty else { return String(fallback) }
        let escaped = id.replacingOccurrences(of: "~", with: "~0")
            .replacingOccurrences(of: "/", with: "~1")
        let isASCIIInteger = !id.isEmpty && id.utf8.allSatisfy { $0 >= 48 && $0 <= 57 }
        return isASCIIInteger ? "~2\(escaped)" : escaped
    }
    private static func map(_ node: LoadedAccessibilityNode, key: String, parentKey: String?,
                            windowBounds: AccessibilityBounds) -> AccessibilityNodeSnapshot {
        var states: [String] = []
        if let enabled = node.enabled { states.append(enabled ? "enabled" : "disabled") }
        if node.focusable == true { states.append("focusable") }
        if node.focused == true { states.append("focused") }; if node.selected == true { states.append("selected") }
        if node.role == "AXCheckBox" || node.role == "AXRadioButton" {
            if let checkedState = checkedState(node.value) { states.append(checkedState) }
        }
        let roles = ["AXButton":"button", "AXCheckBox":"checkbox", "AXRadioButton":"radio-button",
            "AXTextField":"text-field", "AXTextArea":"text-field", "AXStaticText":"text",
            "AXWindow":"window", "AXDialog":"dialog", "AXLink":"link", "AXImage":"image",
            "AXMenuItem":"menu-item", "AXSlider":"slider", "AXGroup":"group"]
        let role = node.role.map { roles[$0] ?? String($0.dropFirst($0.hasPrefix("AX") ? 2 : 0)).lowercased() }
        let name = [node.title, node.description, node.label].compactMap { $0 }.first { !$0.isEmpty }
        return .init(key: key, parentKey: parentKey, id: node.id,
            platformRole: node.subrole ?? node.role, role: role, name: name, states: states,
            value: node.value, bounds: node.bounds, onScreen: node.bounds.intersects(windowBounds))
    }
    private static func checkedState(_ value: String?) -> String? {
        switch value?.lowercased() {
        case "0", "false": return "unchecked"
        case "1", "true": return "checked"
        case "2", "mixed": return "mixed"
        default: return nil
        }
    }
    private static func timestamp() -> String {
        let formatter = ISO8601DateFormatter(); formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter.string(from: Date())
    }
}

struct AccessibilityWindowIdentity: Equatable {
    let title: String?; let bounds: AccessibilityBounds?
}
enum AccessibilityWindowMatcher {
    static func uniqueMatch(_ candidates: [AccessibilityWindowIdentity], title: String,
                            bounds: AccessibilityBounds? = nil) throws -> Int {
        let matches = candidates.indices.filter { index in
            candidates[index].title == title && (bounds == nil || candidates[index].bounds.map {
                approximatelyEqual($0, bounds!) } == true)
        }
        guard matches.count == 1 else {
            let reason = matches.isEmpty ? "was not found" : "is ambiguous (\(matches.count) matches)"
            throw AccessibilityCaptureError.targetNotFound("window \(title.debugDescription) \(reason)")
        }
        return matches[0]
    }
    private static func approximatelyEqual(_ lhs: AccessibilityBounds, _ rhs: AccessibilityBounds) -> Bool {
        abs(lhs.x-rhs.x) <= 2 && abs(lhs.y-rhs.y) <= 2 && abs(lhs.width-rhs.width) <= 2 && abs(lhs.height-rhs.height) <= 2
    }
}

struct AccessibilityNativeWindowIdentity: Equatable {
    let title: String?
    let bounds: AccessibilityBounds?
    let processID: pid_t
}
enum AccessibilityNativeWindowLookup {
    static func uniqueMatch(_ candidates: [AccessibilityNativeWindowIdentity], title: String,
                            processID: pid_t?) throws -> Int {
        let matches = candidates.indices.filter {
            candidates[$0].title == title &&
                (processID == nil || candidates[$0].processID == processID)
        }
        guard matches.count == 1 else {
            let reason = matches.isEmpty ? "was not found" : "is ambiguous (\(matches.count) matches)"
            throw AccessibilityCaptureError.targetNotFound("window \(title.debugDescription) \(reason)")
        }
        return matches[0]
    }
}

struct AccessibilityReadBudget {
    let deadline: Date
    var now: () -> Date = Date.init

    func beforeRead(_ applyTimeout: (TimeInterval) -> Void) throws {
        let remaining = deadline.timeIntervalSince(now())
        guard remaining > 0 else { throw AccessibilityCaptureError.timeout(nil) }
        applyTimeout(remaining)
    }
}

struct NativeAccessibilityNode<Element> {
    let id: String?; let role: String?; let subrole: String?; let title: String?
    let description: String?; let label: String?; let value: String?
    let enabled: Bool?; let focusable: Bool?; let focused: Bool?; let selected: Bool?
    let bounds: AccessibilityBounds; let children: [Element]
}
struct NativeAccessibilityLoadResult {
    let node: LoadedAccessibilityNode; let firstTruncation: TraversalTruncation?
    var didTruncate: Bool { firstTruncation != nil }
}
struct NativeAccessibilityRootsResult {
    let roots: [LoadedAccessibilityNode]; let trailingTruncation: TraversalTruncation?
}
enum AccessibilityNativeTraversal {
    static func loadRoots<Element>(_ elements: [Element], maximumDepth: Int,
                                   maximumNodeCount: Int,
                                   read: (Element) throws -> NativeAccessibilityNode<Element>) rethrows
        -> NativeAccessibilityRootsResult {
        var roots: [LoadedAccessibilityNode] = []
        var remaining = maximumNodeCount
        var truncation: TraversalTruncation?
        for element in elements {
            guard remaining > 0 else { truncation = .nodeCount; break }
            let result = try load(element, depth: 0, maximumDepth: maximumDepth,
                                  remainingNodes: &remaining, read: read)
            roots.append(result.node)
            if let firstTruncation = result.firstTruncation {
                truncation = firstTruncation
                break
            }
        }
        if truncation == nil, roots.count < elements.count { truncation = .nodeCount }
        return .init(roots: roots, trailingTruncation: truncation)
    }

    static func load<Element>(_ element: Element, depth: Int, maximumDepth: Int,
                              remainingNodes: inout Int,
                              read: (Element) throws -> NativeAccessibilityNode<Element>) rethrows
        -> NativeAccessibilityLoadResult {
        let raw = try read(element)
        remainingNodes -= 1
        var children: [LoadedAccessibilityNode] = []
        var truncation: TraversalTruncation?
        var firstTruncation: TraversalTruncation?
        if depth == maximumDepth, !raw.children.isEmpty {
            truncation = .depth
            firstTruncation = .depth
        } else {
            for child in raw.children {
                guard remainingNodes > 0 else {
                    truncation = .nodeCount
                    firstTruncation = .nodeCount
                    break
                }
                let result = try load(child, depth: depth + 1, maximumDepth: maximumDepth,
                                      remainingNodes: &remainingNodes, read: read)
                children.append(result.node)
                if let descendantTruncation = result.firstTruncation {
                    firstTruncation = descendantTruncation
                    break
                }
            }
        }
        let node = LoadedAccessibilityNode(id: raw.id, role: raw.role, subrole: raw.subrole,
            title: raw.title, description: raw.description, label: raw.label, value: raw.value,
            enabled: raw.enabled, focusable: raw.focusable, focused: raw.focused,
            selected: raw.selected, bounds: raw.bounds, children: children,
            truncated: truncation, live: element as AnyObject)
        return .init(node: node, firstTruncation: firstTruncation)
    }
}

enum AccessibilityReadFailure {
    /// A query that runs out of time fails with a general error, so the deadline decides.
    static func error(for error: AXError, deadline: Date, now: Date = Date(), message: String)
        -> AccessibilityCaptureError {
        if error == .apiDisabled { return .permissionMissing }
        return now >= deadline ? .timeout(nil) : .noAccessibilityTree(message)
    }
}

private final class AXAccessibilityTree: AccessibilityTree {
    let windows: [AccessibilityWindowSnapshot]; let roots: [LoadedAccessibilityNode]
    let trailingTruncation: TraversalTruncation?
    init(target: AccessibilityTarget, maximumDepth: Int, maximumNodeCount: Int, deadline: Date) throws {
        let selection = try Self.selectWindows(target: target, deadline: deadline)
        let loaded = try AccessibilityNativeTraversal.loadRoots(selection,
            maximumDepth: maximumDepth, maximumNodeCount: maximumNodeCount) {
                try Self.read($0, deadline: deadline)
            }
        let roots = loaded.roots
        let snapshots = roots.enumerated().map {
            AccessibilityWindowSnapshot(key: "w\($0.offset)", title: $0.element.title,
                                        bounds: $0.element.bounds)
        }
        guard !roots.isEmpty else { throw AccessibilityCaptureError.noAccessibilityTree("target has no accessibility windows") }
        windows = snapshots; self.roots = roots
        trailingTruncation = loaded.trailingTruncation
    }
    private static func selectWindows(target: AccessibilityTarget, deadline: Date) throws -> [AXUIElement] {
        let pid: pid_t; var requestedTitle: String?; var requestedBounds: AccessibilityBounds?
        switch target {
        case let .processID(value):
            guard NSRunningApplication(processIdentifier: value) != nil else {
                throw AccessibilityCaptureError.targetNotFound("process \(value) was not found") }
            pid = value
        case let .windowID(value):
            guard let id = UInt32(value), let info = windowInfo(id: id),
                  let owner = info[kCGWindowOwnerPID as String] as? NSNumber else {
                throw AccessibilityCaptureError.targetNotFound("window \(value) was not found") }
            guard let title = info[kCGWindowName as String] as? String, !title.isEmpty,
                  let bounds = cgWindowBounds(info) else {
                throw AccessibilityCaptureError.targetNotFound("window \(value) identity could not be verified") }
            pid = pid_t(owner.int32Value); requestedTitle = title; requestedBounds = bounds
        case let .windowTitle(title, processID):
            let info = CGWindowListCopyWindowInfo(.optionOnScreenOnly, kCGNullWindowID)
                as? [[String: Any]] ?? []
            let identities = info.compactMap { candidate -> AccessibilityNativeWindowIdentity? in
                guard let owner = candidate[kCGWindowOwnerPID as String] as? NSNumber else {
                    return nil
                }
                return .init(title: candidate[kCGWindowName as String] as? String,
                             bounds: cgWindowBounds(candidate),
                             processID: pid_t(owner.int32Value))
            }
            let index = try AccessibilityNativeWindowLookup.uniqueMatch(
                identities, title: title, processID: processID)
            pid = identities[index].processID
            requestedTitle = title
            requestedBounds = identities[index].bounds
        }
        guard AccessibilityTrust.isAllowed(pid: pid) else { throw AccessibilityCaptureError.permissionMissing }
        let app = AXUIElementCreateApplication(pid)
        var raw: CFTypeRef?
        let windowsError = try copyAttribute(app, kAXWindowsAttribute, deadline: deadline, value: &raw)
        guard windowsError == .success, let axWindows = raw as? [AXUIElement] else {
            throw AccessibilityReadFailure.error(for: windowsError, deadline: deadline,
                                                 message: "target has no accessibility windows")
        }
        guard let title = requestedTitle else { return axWindows }
        var identities: [AccessibilityWindowIdentity] = []
        for window in axWindows {
            let identityAttributes = [kAXTitleAttribute, kAXPositionAttribute, kAXSizeAttribute]
            let values = try copyAttributes(window, identityAttributes, deadline: deadline)
            identities.append(.init(title: values[0] as? String,
                                    bounds: bounds(values[1], values[2])))
        }
        let index = try AccessibilityWindowMatcher.uniqueMatch(identities, title: title, bounds: requestedBounds)
        return [axWindows[index]]
    }
    private static func read(_ element: AXUIElement, deadline: Date) throws
        -> NativeAccessibilityNode<AXUIElement> {
        let values: [Any]
        do {
            values = try copyAttributes(element, attributes, deadline: deadline)
        } catch let error as AccessibilityCaptureError { throw error }
        catch {
            if Date() >= deadline { throw AccessibilityCaptureError.timeout(nil) }
            throw AccessibilityCaptureError.noAccessibilityTree("AX attribute read failed")
        }
        return .init(id: values[11] as? String, role: values[0] as? String, subrole: values[1] as? String,
            title: values[2] as? String, description: values[3] as? String, label: values[4] as? String,
            value: display(values[5]), enabled: (values[6] as? NSNumber)?.boolValue,
            focusable: values[7] is NSNumber, focused: (values[7] as? NSNumber)?.boolValue,
            selected: (values[8] as? NSNumber)?.boolValue,
            bounds: bounds(values[9], values[10]) ?? .init(x: 0,y: 0,width: 0,height: 0),
            children: values[12] as? [AXUIElement] ?? [])
    }
    private static func display(_ value: Any) -> String? { (value as? String) ?? (value as? NSNumber)?.stringValue }
    private static func bounds(_ position: Any?, _ sizeValue: Any?) -> AccessibilityBounds? {
        guard let position, let sizeValue, CFGetTypeID(position as CFTypeRef) == AXValueGetTypeID(),
              CFGetTypeID(sizeValue as CFTypeRef) == AXValueGetTypeID() else { return nil }
        var point = CGPoint.zero; var size = CGSize.zero
        guard AXValueGetValue(position as! AXValue, .cgPoint, &point),
              AXValueGetValue(sizeValue as! AXValue, .cgSize, &size) else { return nil }
        return .init(x: Int(point.x.rounded()), y: Int(point.y.rounded()),
                     width: Int(size.width.rounded()), height: Int(size.height.rounded()))
    }
    private static func windowInfo(id: CGWindowID) -> [String: Any]? {
        (CGWindowListCopyWindowInfo(.optionIncludingWindow, id) as? [[String: Any]])?.first
    }
    private static func cgWindowBounds(_ info: [String: Any]) -> AccessibilityBounds? {
        guard let dictionary = info[kCGWindowBounds as String] as? [String: Any],
              let rect = CGRect(dictionaryRepresentation: dictionary as CFDictionary) else { return nil }
        return .init(x: Int(rect.origin.x.rounded()), y: Int(rect.origin.y.rounded()),
                     width: Int(rect.width.rounded()), height: Int(rect.height.rounded()))
    }
    private static func copyAttribute(_ element: AXUIElement, _ attribute: String, deadline: Date,
                                      value: inout CFTypeRef?) throws -> AXError {
        try AccessibilityReadBudget(deadline: deadline).beforeRead {
            AXUIElementSetMessagingTimeout(element, Float($0))
        }
        return AXUIElementCopyAttributeValue(element, attribute as CFString, &value)
    }
    private static func copyAttributes(_ element: AXUIElement, _ names: [String], deadline: Date) throws
        -> [Any] {
        var copied: CFArray?
        try AccessibilityReadBudget(deadline: deadline).beforeRead {
            AXUIElementSetMessagingTimeout(element, Float($0))
        }
        let error = AXUIElementCopyMultipleAttributeValues(element, names as CFArray, [], &copied)
        guard error == .success, let values = copied as? [Any], values.count == names.count else {
            throw AccessibilityReadFailure.error(for: error, deadline: deadline,
                                                 message: "AX attribute read failed (\(error.rawValue))")
        }
        return values
    }
}

/// Some apps build their tree only when something reads it, answer with a placeholder until it is
/// ready, and drop it again after a pause (Rune: 30 s). This rereads until the tree stops changing.
enum AccessibilityTreeSettler {
    static let unsettledNote = "The accessibility tree may be incomplete: Spectre could not confirm that "
        + "it had stopped changing. Read it again."
    private static let pause: TimeInterval = 0.1
    private static let budget: TimeInterval = 1.5
    private static let readsStayFreshFor: TimeInterval = 5

    static func isNeeded(lastRead: Date?, now: Date = Date()) -> Bool {
        lastRead.map { now.timeIntervalSince($0) >= readsStayFreshFor } ?? true
    }

    /// Returns the last successful read. The first one can be a placeholder, so it never counts.
    static func settle(deadline: Date, now: () -> Date = Date.init,
                       sleep: (TimeInterval) -> Void = { Thread.sleep(forTimeInterval: $0) },
                       read: (Date) throws -> AccessibilitySnapshot) throws -> AccessibilitySnapshot {
        var latest = try read(deadline)
        let until = min(deadline, now().addingTimeInterval(budget))
        var isFirst = true
        var failure: AccessibilityCaptureError?
        while now().addingTimeInterval(pause) < until {
            sleep(pause)
            let next: AccessibilitySnapshot
            do {
                next = try read(until)
                failure = nil
            } catch AccessibilityCaptureError.timeout {
                break
            } catch let error as AccessibilityCaptureError {
                // An app that replaces its tree during a read invalidates the old elements.
                guard case .noAccessibilityTree = error else { throw error }
                failure = error
                continue
            }
            // Names and values can change all the time, for example in a clock. The structure settles.
            if !isFirst, next.nodes.map(\.key) == latest.nodes.map(\.key) { return next }
            isFirst = false
            latest = next
        }
        if let failure { throw failure }
        latest.notes.append(unsettledNote)
        return latest
    }
}

public enum AccessibilitySnapshotCommand {
    public static func run(stdin: FileHandle = .standardInput, stdout: FileHandle = .standardOutput,
                           stderr: FileHandle = .standardError) -> Int32 {
        run(stdin: stdin, stdout: stdout, stderr: stderr, trusted: AXIsProcessTrusted)
    }
    static func run(stdin: FileHandle, stdout: FileHandle, stderr: FileHandle,
                    trusted: () -> Bool) -> Int32 {
        do {
            let request = try AccessibilitySnapshotRequest.decode(stdin.readDataToEndOfFile())
            guard trusted() else {
                write(ErrorEnvelope(error: .init(code: "permission-missing",
                    message: accessibilityPermissionMessage,
                    partialSnapshot: nil)), to: stdout); return 0
            }
            let deadline = Date().addingTimeInterval(Double(request.timeoutMs)/1000)
            let snapshot = try AccessibilityTreeSettler.settle(deadline: deadline) { limit in
                let tree = try AXAccessibilityTree(target: request.target, maximumDepth: request.maximumDepth,
                                                   maximumNodeCount: request.maximumNodeCount, deadline: limit)
                return try AccessibilitySnapshotBuilder.capture(tree: tree, maximumDepth: request.maximumDepth,
                    maximumNodeCount: request.maximumNodeCount, deadline: limit)
            }
            write(SuccessEnvelope(snapshot: snapshot), to: stdout); return 0
        } catch let error as AccessibilityCaptureError {
            let payload: AccessibilityErrorPayload
            switch error {
            case let .targetNotFound(message): payload = .init(code:"target-not-found",message:message,partialSnapshot:nil)
            case let .noAccessibilityTree(message): payload = .init(code:"no-accessibility-tree",message:message,partialSnapshot:nil)
            case let .limitReached(partial,message): payload = .init(code:"limit-reached",message:message,partialSnapshot:partial)
            case .permissionMissing: payload = .init(code:"permission-missing",message:accessibilityPermissionMessage,partialSnapshot:nil)
            case let .timeout(partial): payload = .init(code:"timeout",message:"accessibility snapshot timed out",partialSnapshot:partial)
            }
            write(ErrorEnvelope(error: payload), to: stdout); return 0
        } catch {
            stderr.write(Data("spectre-screencapture: invalid accessibility request: \(error)\n".utf8)); return 2
        }
    }
    private static func write<T: Encodable>(_ value: T, to output: FileHandle) {
        let encoder = JSONEncoder(); encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(value) else { return }
        output.write(data); output.write(Data("\n".utf8))
    }
}

private struct AccessibilitySessionError: Error, CustomStringConvertible {
    let code: String
    let description: String
    init(_ code: String, _ description: String) { self.code = code; self.description = description }
}

private final class AccessibilityProcessPin {
    let pid: pid_t
    let startIdentity: String
    private let queue: Int32

    init(pid: pid_t) throws {
        guard pid > 0 else {
            throw AccessibilitySessionError("invalid-request", "pin pid must be positive")
        }
        let queue = kqueue()
        guard queue >= 0 else {
            throw AccessibilitySessionError("target-not-found",
                "failed to create kqueue for process \(pid)")
        }
        var change = kevent()
        change.ident = UInt(pid)
        change.filter = Int16(EVFILT_PROC)
        change.flags = UInt16(EV_ADD | EV_ENABLE)
        change.fflags = UInt32(NOTE_EXIT)
        change.data = 0
        change.udata = nil
        if kevent(queue, &change, 1, nil, 0, nil) < 0 {
            Darwin.close(queue)
            throw AccessibilitySessionError("target-not-found",
                "failed to register NOTE_EXIT for process \(pid)")
        }
        var info = proc_bsdinfo()
        let size = Int32(MemoryLayout<proc_bsdinfo>.size)
        let got = proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &info, size)
        guard got == size, info.pbi_pid == UInt32(pid) else {
            Darwin.close(queue)
            throw AccessibilitySessionError("target-not-found", "process \(pid) was not found")
        }
        self.pid = pid
        self.queue = queue
        self.startIdentity = "\(info.pbi_start_tvsec):\(info.pbi_start_tvusec)"
    }

    func isAlive() -> Bool {
        var info = proc_bsdinfo()
        let size = Int32(MemoryLayout<proc_bsdinfo>.size)
        let got = proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &info, size)
        guard got == size, info.pbi_pid == UInt32(pid),
              "\(info.pbi_start_tvsec):\(info.pbi_start_tvusec)" == startIdentity else {
            return false
        }
        var event = kevent()
        var timeout = timespec(tv_sec: 0, tv_nsec: 0)
        let count = kevent(queue, nil, 0, &event, 1, &timeout)
        return count == 0
    }

    func close() {
        Darwin.close(queue)
    }
}

private final class AccessibilityLineReader {
    private let handle: FileHandle
    private var buffer = Data()

    init(_ handle: FileHandle) { self.handle = handle }

    func nextLine() -> String? {
        while true {
            if let newline = buffer.firstIndex(of: 0x0A) {
                let lineData = buffer.subdata(in: buffer.startIndex..<newline)
                buffer.removeSubrange(buffer.startIndex...newline)
                return String(decoding: lineData, as: UTF8.self)
            }
            // POSIX read returns as soon as bytes are available. FileHandle.read(upToCount:)
            // waits for the full count (or EOF) on a pipe, which stalls a short request line
            // while the daemon keeps stdin open for the session.
            var bytes = [UInt8](repeating: 0, count: 4096)
            let count = bytes.withUnsafeMutableBytes { raw -> Int in
                guard let base = raw.baseAddress else { return 0 }
                return Darwin.read(handle.fileDescriptor, base, raw.count)
            }
            if count < 0 {
                if errno == EINTR { continue }
                return nil
            }
            if count == 0 {
                if buffer.isEmpty { return nil }
                let line = String(decoding: buffer, as: UTF8.self)
                buffer = Data()
                return line
            }
            buffer.append(contentsOf: bytes[0..<count])
        }
    }
}

private final class AccessibilitySessionState {
    var pinned: AccessibilityProcessPin?
    var windows: MacAppWindowCatalog?
    var nextSnapshotId: Int64 = Int64(Date().timeIntervalSince1970 * 1_000_000)
    var retained = AccessibilityElementRetention()
    var lastRead: Date?

    func retainSnapshot(_ elements: [String: AnyObject]) -> Int64 {
        let value = nextSnapshotId
        nextSnapshotId += 1
        retained.store(elements, for: value)
        return value
    }
}

/// Live elements of the most recent snapshots, by snapshot id and node key.
struct AccessibilityElementRetention {
    enum Lookup { case found(AnyObject), staleRef, staleNode }
    static let limit = 4
    private var snapshots: [(id: Int64, elements: [String: AnyObject])] = []

    mutating func store(_ elements: [String: AnyObject], for id: Int64) {
        snapshots.append((id, elements))
        if snapshots.count > Self.limit { snapshots.removeFirst(snapshots.count - Self.limit) }
    }

    mutating func clear() { snapshots.removeAll() }

    func lookup(snapshotId: Int64, nodeKey: String) -> Lookup {
        guard let snapshot = snapshots.first(where: { $0.id == snapshotId }) else { return .staleRef }
        return snapshot.elements[nodeKey].map { .found($0) } ?? .staleNode
    }
}

public enum AccessibilitySessionCommand {
    public static func run(stdin: FileHandle = .standardInput, stdout: FileHandle = .standardOutput,
                           stderr: FileHandle = .standardError,
                           trusted: () -> Bool = { AXIsProcessTrusted() }) -> Int32 {
        let reader = AccessibilityLineReader(stdin)
        let state = AccessibilitySessionState()
        while let line = reader.nextLine() {
            if line.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { continue }
            let response = handle(line: line, state: state, trusted: trusted)
            if let data = try? JSONSerialization.data(withJSONObject: response,
                                                       options: [.sortedKeys]) {
                stdout.write(data)
                stdout.write(Data("\n".utf8))
            }
            _ = stderr
        }
        state.pinned?.close()
        return 0
    }

    private static func handle(line: String, state: AccessibilitySessionState,
                               trusted: () -> Bool) -> [String: Any] {
        guard let data = line.data(using: .utf8),
              let raw = try? JSONSerialization.jsonObject(with: data),
              let object = raw as? [String: Any] else {
            return sessionError(id: 0, code: "invalid-request", message: "invalid session request")
        }
        let id = (object["id"] as? NSNumber)?.int64Value ?? 0
        guard let op = object["op"] as? String else {
            return sessionError(id: id, code: "invalid-request", message: "op is required")
        }
        switch op {
        case "pin": return pin(id: id, object: object, state: state)
        case "snapshot":
            return snapshot(id: id, object: object, state: state, trusted: trusted)
        case "windows": return windows(id: id, state: state)
        case "act": return act(id: id, object: object, state: state, trusted: trusted)
        case "apps": return apps(id: id)
        default:
            return sessionError(id: id, code: "invalid-request", message: "unknown op \(op)")
        }
    }

    private static func pin(id: Int64, object: [String: Any],
                            state: AccessibilitySessionState) -> [String: Any] {
        guard let raw = (object["pid"] as? NSNumber)?.int64Value,
              raw > 0, raw <= Int64(Int32.max) else {
            return sessionError(id: id, code: "invalid-request",
                                message: "pin pid must be a positive OS PID")
        }
        do {
            let next = try AccessibilityProcessPin(pid: pid_t(raw))
            state.pinned?.close()
            state.pinned = next
            state.retained.clear()
            state.lastRead = nil
            state.windows = MacAppWindowCatalog(pid: pid_t(raw))
            return ["id": id, "ok": true,
                    "pin": ["pid": raw, "startIdentity": next.startIdentity]]
        } catch let error as AccessibilitySessionError {
            return sessionError(id: id, code: error.code, message: error.description)
        } catch {
            return sessionError(id: id, code: "target-not-found",
                                message: "process \(raw) could not be pinned: \(error)")
        }
    }

    private static func snapshot(id: Int64, object: [String: Any],
                                 state: AccessibilitySessionState, trusted: () -> Bool) -> [String: Any] {
        guard let pin = state.pinned else {
            return sessionError(id: id, code: "target-exited",
                                message: "process must be pinned before reading the tree")
        }
        guard pin.isAlive() else {
            return sessionError(id: id, code: "target-exited",
                                message: "pinned process \(pin.pid) exited or its pid was reused")
        }
        guard trusted() else { return permissionMissing(id: id) }
        guard let maximumDepth = (object["maximumDepth"] as? NSNumber)?.intValue, maximumDepth > 0,
              let maximumNodeCount = (object["maximumNodeCount"] as? NSNumber)?.intValue,
              maximumNodeCount > 0,
              let timeoutMs = (object["timeoutMs"] as? NSNumber)?.intValue, timeoutMs > 0 else {
            return sessionError(id: id, code: "invalid-request",
                                message: "maximumDepth, maximumNodeCount and timeoutMs must be positive")
        }
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000)
        do {
            // Only the elements of the returned read are kept, so rereads do not make older refs stale.
            var elements: [String: AnyObject] = [:]
            let read = { (limit: Date) throws -> AccessibilitySnapshot in
                let tree = try AXAccessibilityTree(target: .processID(pin.pid),
                    maximumDepth: maximumDepth, maximumNodeCount: maximumNodeCount, deadline: limit)
                var found: [String: AnyObject] = [:]
                let snapshot = try AccessibilitySnapshotBuilder.capture(tree: tree,
                    maximumDepth: maximumDepth, maximumNodeCount: maximumNodeCount, deadline: limit,
                    retain: { found[$0] = $1 })
                elements = found
                return snapshot
            }
            let snapshot = AccessibilityTreeSettler.isNeeded(lastRead: state.lastRead)
                ? try AccessibilityTreeSettler.settle(deadline: deadline, read: read) : try read(deadline)
            state.lastRead = Date()
            guard let encoded = try? JSONEncoder().encode(snapshot),
                  let snapshotObject = try? JSONSerialization.jsonObject(with: encoded) else {
                return sessionError(id: id, code: "unknown", message: "snapshot could not be encoded")
            }
            return ["id": id, "ok": true, "snapshotId": state.retainSnapshot(elements),
                    "snapshot": snapshotObject]
        } catch let error as AccessibilityCaptureError {
            switch error {
            case let .targetNotFound(message):
                return sessionError(id: id, code: "target-not-found", message: message)
            case let .noAccessibilityTree(message):
                return sessionError(id: id, code: "no-accessibility-tree", message: message)
            case let .limitReached(partial, message):
                return sessionError(id: id, code: "limit-reached", message: message,
                                    partial: Self.encode(partial))
            case .permissionMissing:
                return permissionMissing(id: id)
            case let .timeout(partial):
                return sessionError(id: id, code: "timeout",
                                    message: "accessibility snapshot timed out",
                                    partial: partial.flatMap { Self.encode($0) })
            }
        } catch {
            return sessionError(id: id, code: "unknown",
                                message: "accessibility snapshot failed: \(error)")
        }
    }

    private static func act(id: Int64, object: [String: Any], state: AccessibilitySessionState,
                            trusted: () -> Bool) -> [String: Any] {
        guard let snapshotId = (object["snapshotId"] as? NSNumber)?.int64Value,
              let nodeKey = object["nodeKey"] as? String,
              let action = object["action"] as? String,
              let timeoutMs = (object["timeoutMs"] as? NSNumber)?.intValue, timeoutMs > 0 else {
            return sessionError(id: id, code: "invalid-request",
                message: "act needs snapshotId, nodeKey, action and a positive timeoutMs")
        }
        guard let pin = state.pinned, pin.isAlive() else {
            return sessionError(id: id, code: "target-exited",
                                message: "the pinned process exited, or none was pinned")
        }
        guard trusted(), AccessibilityTrust.isAllowed(pid: pin.pid) else { return permissionMissing(id: id) }
        let live: AnyObject
        switch state.retained.lookup(snapshotId: snapshotId, nodeKey: nodeKey) {
        case let .found(element): live = element
        case .staleRef:
            return sessionError(id: id, code: "stale-ref",
                message: "the snapshot was evicted, detached or replaced by a helper restart")
        case .staleNode:
            return sessionError(id: id, code: "stale-node",
                                message: "the snapshot has no node \(nodeKey)")
        }
        guard CFGetTypeID(live) == AXUIElementGetTypeID() else {
            return sessionError(id: id, code: "unknown", message: "the retained node is not live")
        }
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000)
        let element = AXActionElement(element: live as! AXUIElement, deadline: deadline)
        // Apps apply changes on their own run loop, so give the new state a moment to appear.
        let settleUntil = min(deadline, Date().addingTimeInterval(0.5))
        do {
            let outcome = try AccessibilityActionRunner.run(
                action, value: object["value"] as? String, on: element,
                settle: {
                    guard settleUntil.timeIntervalSinceNow > 0.02 else { return false }
                    Thread.sleep(forTimeInterval: 0.02)
                    return true
                })
            return ["id": id, "ok": true,
                    "outcome": ["submission": outcome.submission.rawValue,
                                "effect": outcome.effect.rawValue, "sideEffects": [Any]()]]
        } catch let AccessibilityActionError.invalidRequest(message) {
            return sessionError(id: id, code: "invalid-request", message: message)
        } catch AccessibilityActionError.staleNode {
            return sessionError(id: id, code: "stale-node",
                                message: "the retained element no longer exists")
        } catch let AccessibilityActionError.failed(message) {
            return sessionError(id: id, code: "unknown", message: message)
        } catch {
            return sessionError(id: id, code: "unknown", message: "action failed: \(error)")
        }
    }

    private static func permissionMissing(id: Int64) -> [String: Any] {
        sessionError(id: id, code: "permission-missing",
            message: accessibilityPermissionMessage)
    }

    /// Lists processes that own windows. Needs no pinned process.
    private static func apps(id: Int64) -> [String: Any] {
        guard let owners = MacWindowOwner.list() else {
            return sessionError(id: id, code: "unknown", message: "could not list windows")
        }
        // Without Screen Recording permission macOS leaves out other apps' window titles.
        let notes = owners.contains { !$0.titles.isEmpty } || owners.isEmpty
            ? [] : ["window titles need Screen Recording permission"]
        return ["id": id, "ok": true, "discovery": "complete", "notes": notes,
                "apps": owners.map { ["pid": $0.pid, "titles": $0.titles] as [String: Any] }]
    }

    private static func windows(id: Int64, state: AccessibilitySessionState) -> [String: Any] {
        guard let pin = state.pinned, let catalog = state.windows else {
            return sessionError(id: id, code: "target-exited",
                                message: "process must be pinned before listing windows")
        }
        guard pin.isAlive() else {
            return sessionError(id: id, code: "target-exited",
                                message: "pinned process \(pin.pid) exited or its pid was reused")
        }
        guard let native = catalog.refresh() else {
            return sessionError(id: id, code: "unknown", message: "could not list windows")
        }
        let windows: [[String: Any]] = native.enumerated().map { index, window in
            let (outer, content) = frameDicts(window)
            var bindings = ["native-window"]
            if catalog.hasProviderBinding(window.id) { bindings.append("provider-frame") }
            return [
                "index": index,
                "nativeId": String(window.id),
                "title": (window.title as Any?) ?? NSNull(),
                "outerFrame": outer,
                "contentFrame": content,
                "scale": (window.scale() as Any?) ?? NSNull(),
                "display": (window.displayName() as Any?) ?? NSNull(),
                "boundsSpace": "screen",
                "providerState": NSNull(),
                "bindings": bindings,
            ]
        }
        return ["id": id, "ok": true, "discovery": "complete", "windows": windows, "notes": []]
    }

    private static func frameDict(_ bounds: AccessibilityBounds) -> [String: Any] {
        ["x": bounds.x, "y": bounds.y, "width": bounds.width, "height": bounds.height]
    }

    private static func frameDicts(_ window: MacNativeWindow) -> (Any, Any) {
        let dict = frameDict(window.bounds)
        return (dict, dict)
    }

    private static func encode(_ snapshot: AccessibilitySnapshot) -> Any? {
        guard let data = try? JSONEncoder().encode(snapshot) else { return nil }
        return try? JSONSerialization.jsonObject(with: data)
    }

    private static func sessionError(id: Int64, code: String, message: String,
                                     partial: Any? = nil) -> [String: Any] {
        var error: [String: Any] = ["code": code, "message": message]
        error["partialSnapshot"] = partial ?? NSNull()
        return ["id": id, "ok": false, "error": error]
    }
}
private struct SuccessEnvelope: Encodable { let ok = true; let snapshot: AccessibilitySnapshot }
private struct ErrorEnvelope: Encodable { let ok = false; let error: AccessibilityErrorPayload }
private struct AccessibilityErrorPayload: Codable {
    let code: String; let message: String; let partialSnapshot: AccessibilitySnapshot?

    enum CodingKeys: String, CodingKey { case code, message, partialSnapshot }
    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(code, forKey: .code)
        try container.encode(message, forKey: .message)
        try container.encode(partialSnapshot, forKey: .partialSnapshot)
    }
}
