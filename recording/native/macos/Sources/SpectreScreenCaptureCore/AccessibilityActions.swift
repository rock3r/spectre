import ApplicationServices
import Foundation

/// The result of one `act` request, in the helper protocol's wording.
struct AccessibilityActionOutcome: Equatable {
    enum Submission: String { case none, complete, unknown }
    enum Effect: String {
        case observed, notObserved = "not-observed", notChecked = "not-checked"
    }

    let submission: Submission
    let effect: Effect

    static let refused = Self(submission: .none, effect: .notChecked)
    static let unknown = Self(submission: .unknown, effect: .notChecked)
}

enum AccessibilityActionError: Error, Equatable {
    case invalidRequest(String), staleNode, failed(String)
}

/// Why one platform call failed. `timedOut` means the target may still have received it.
enum AccessibilityElementFailure: Error, Equatable {
    case timedOut, defunct, unsupported, other(Int32)
}

/// The calls an action needs, so the rules can be tested without a live AX element.
protocol AccessibilityActionElement {
    func actionNames() throws -> [String]
    func attribute(_ name: String) throws -> Any?
    func isSettable(_ name: String) throws -> Bool
    func perform(_ action: String) throws
    func set(_ name: String, to value: Any) throws
}

enum AccessibilityActionRunner {
    static func run(_ action: String, value: String?, on element: AccessibilityActionElement,
                    settle: () -> Bool = { false }) throws -> AccessibilityActionOutcome {
        do {
            return try dispatch(action, value: value, on: element, settle: settle)
        } catch let failure as AccessibilityElementFailure {
            switch failure {
            case .timedOut: return .unknown
            case .defunct: throw AccessibilityActionError.staleNode
            case .unsupported: return .refused
            case let .other(code):
                throw AccessibilityActionError.failed("accessibility call failed (AXError \(code))")
            }
        }
    }

    private static func dispatch(_ action: String, value: String?,
                                 on element: AccessibilityActionElement,
                                 settle: () -> Bool) throws -> AccessibilityActionOutcome {
        // AXPress on a disabled control can report success without doing anything.
        if let enabled = try element.attribute(kAXEnabledAttribute) as? NSNumber, !enabled.boolValue {
            return .refused
        }
        switch action {
        case "press": return try perform(kAXPressAction, on: element)
        case "show-menu": return try perform(kAXShowMenuAction, on: element)
        case "scroll-into-view": return try perform("AXScrollToVisible", on: element)
        case "increment", "decrement":
            let before = number(try element.attribute(kAXValueAttribute))
            let name = action == "increment" ? kAXIncrementAction : kAXDecrementAction
            return try perform(name, on: element, settle: settle) {
                guard let before, let after = number(try element.attribute(kAXValueAttribute)) else {
                    return nil
                }
                return action == "increment" ? after > before : after < before
            }
        case "toggle":
            // Only controls with an on/off value can be toggled; pressing others does something else.
            let role = try element.attribute(kAXRoleAttribute) as? String
            let subrole = try element.attribute(kAXSubroleAttribute) as? String
            guard role == kAXCheckBoxRole || subrole == "AXSwitch" || subrole == "AXToggle",
                  let before = number(try element.attribute(kAXValueAttribute)) else {
                return .refused
            }
            return try perform(kAXPressAction, on: element, settle: settle) {
                number(try element.attribute(kAXValueAttribute)).map { $0 != before }
            }
        case "expand", "collapse":
            let wanted = action == "expand"
            guard let expanded = (try element.attribute(kAXExpandedAttribute) as? NSNumber)?.boolValue
            else { return .refused }
            if expanded == wanted { return .init(submission: .none, effect: .observed) }
            return try set(kAXExpandedAttribute, to: wanted, on: element, settle: settle) {
                (try element.attribute(kAXExpandedAttribute) as? NSNumber).map {
                    $0.boolValue == wanted
                }
            }
        case "focus":
            return try set(kAXFocusedAttribute, to: true, on: element, settle: settle) {
                (try element.attribute(kAXFocusedAttribute) as? NSNumber)?.boolValue
            }
        case "set-value": return try setValue(value, on: element, settle: settle)
        default:
            throw AccessibilityActionError.invalidRequest("unknown action \(action)")
        }
    }

    private static func setValue(_ value: String?, on element: AccessibilityActionElement,
                                 settle: () -> Bool) throws -> AccessibilityActionOutcome {
        guard let value else {
            throw AccessibilityActionError.invalidRequest("set-value requires a value")
        }
        // Keep the attribute's own type: a slider rejects or misreads a string. A slider that shows
        // text such as "50%" has a string value, but its numeric range tells it apart.
        let hasNumber = try element.attribute(kAXValueAttribute) is NSNumber
        let hasRange = try element.attribute(kAXMaxValueAttribute) is NSNumber
        if hasNumber || hasRange {
            guard let wanted = Double(value), wanted.isFinite else {
                throw AccessibilityActionError.invalidRequest("set-value needs a numeric value")
            }
            guard hasNumber else {
                return try set(kAXValueAttribute, to: wanted, on: element, settle: settle) { nil }
            }
            return try set(kAXValueAttribute, to: wanted, on: element, settle: settle) {
                number(try element.attribute(kAXValueAttribute)).map {
                    abs($0 - wanted) <= 1e-6 * max(1, abs(wanted))
                }
            }
        }
        return try set(kAXValueAttribute, to: value, on: element, settle: settle) {
            (try element.attribute(kAXValueAttribute) as? String).map { $0 == value }
        }
    }

    private static func perform(_ name: String, on element: AccessibilityActionElement,
                                settle: () -> Bool = { false },
                                reached: (() throws -> Bool?)? = nil) throws
        -> AccessibilityActionOutcome {
        guard try element.actionNames().contains(name) else { return .refused }
        try element.perform(name)
        return submitted(settle: settle, reached: reached)
    }

    private static func set(_ name: String, to value: Any, on element: AccessibilityActionElement,
                            settle: () -> Bool, reached: @escaping () throws -> Bool?) throws
        -> AccessibilityActionOutcome {
        guard try element.isSettable(name) else { return .refused }
        try element.set(name, to: value)
        return submitted(settle: settle, reached: reached)
    }

    /// The action was accepted, so a failed read afterwards only leaves the effect unchecked.
    /// `settle` waits briefly for the app to apply the change; it returns false when time is up.
    private static func submitted(settle: () -> Bool, reached: (() throws -> Bool?)?)
        -> AccessibilityActionOutcome {
        guard let reached else { return .init(submission: .complete, effect: .notChecked) }
        while true {
            guard let done = try? reached() else {
                return .init(submission: .complete, effect: .notChecked)
            }
            if done { return .init(submission: .complete, effect: .observed) }
            if !settle() { return .init(submission: .complete, effect: .notObserved) }
        }
    }

    private static func number(_ value: Any?) -> Double? { (value as? NSNumber)?.doubleValue }
}

/// A live AX element. Every call gets the time left before the request's deadline.
struct AXActionElement: AccessibilityActionElement {
    let element: AXUIElement
    let deadline: Date

    func actionNames() throws -> [String] {
        try budget()
        var names: CFArray?
        let error = AXUIElementCopyActionNames(element, &names)
        if error == .actionUnsupported || error == .attributeUnsupported { return [] }
        try check(error)
        return names as? [String] ?? []
    }

    func attribute(_ name: String) throws -> Any? {
        try budget()
        var value: CFTypeRef?
        let error = AXUIElementCopyAttributeValue(element, name as CFString, &value)
        if error == .noValue || error == .attributeUnsupported { return nil }
        try check(error)
        return value
    }

    func isSettable(_ name: String) throws -> Bool {
        try budget()
        var settable: DarwinBoolean = false
        let error = AXUIElementIsAttributeSettable(element, name as CFString, &settable)
        if error == .noValue || error == .attributeUnsupported { return false }
        try check(error)
        return settable.boolValue
    }

    func perform(_ action: String) throws {
        try budget()
        try check(AXUIElementPerformAction(element, action as CFString))
    }

    func set(_ name: String, to value: Any) throws {
        try budget()
        try check(AXUIElementSetAttributeValue(element, name as CFString, value as CFTypeRef))
    }

    private func budget() throws {
        let remaining = deadline.timeIntervalSinceNow
        guard remaining > 0 else { throw AccessibilityElementFailure.timedOut }
        AXUIElementSetMessagingTimeout(element, Float(remaining))
    }

    private func check(_ error: AXError) throws {
        switch error {
        case .success: return
        case .cannotComplete: throw AccessibilityElementFailure.timedOut
        case .invalidUIElement: throw AccessibilityElementFailure.defunct
        case .actionUnsupported, .attributeUnsupported, .noValue, .notImplemented:
            throw AccessibilityElementFailure.unsupported
        default: throw AccessibilityElementFailure.other(error.rawValue)
        }
    }
}
