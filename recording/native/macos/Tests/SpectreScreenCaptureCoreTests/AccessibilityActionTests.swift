import ApplicationServices
import XCTest
@testable import SpectreScreenCaptureCore

private final class FakeElement: AccessibilityActionElement {
    var attributes: [String: Any]
    var actions: [String]
    var settable: Set<String>
    var failure: AccessibilityElementFailure?
    var onPerform: (FakeElement) -> Void = { _ in }
    private(set) var sent: [String] = []

    init(_ attributes: [String: Any] = [:], actions: [String] = [], settable: Set<String> = []) {
        self.attributes = attributes
        self.actions = actions
        self.settable = settable
    }

    func actionNames() throws -> [String] { actions }
    func attribute(_ name: String) throws -> Any? { attributes[name] }
    func isSettable(_ name: String) throws -> Bool { settable.contains(name) }
    func perform(_ action: String) throws {
        sent.append(action)
        if let failure { throw failure }
        onPerform(self)
    }
    func set(_ name: String, to value: Any) throws {
        sent.append(name)
        if let failure { throw failure }
        attributes[name] = value
    }
}

final class AccessibilityActionTests: XCTestCase {
    private func run(_ action: String, _ element: FakeElement, value: String? = nil) throws
        -> AccessibilityActionOutcome {
        try AccessibilityActionRunner.run(action, value: value, on: element)
    }

    func testDisabledAndUnofferedActionsAreRefusedBeforeSending() throws {
        let disabled = FakeElement([kAXEnabledAttribute: false], actions: [kAXPressAction])
        let plain = FakeElement([kAXEnabledAttribute: true, kAXRoleAttribute: kAXButtonRole],
                                actions: [kAXPressAction])

        XCTAssertEqual(try run("press", disabled), .refused)
        for action in ["toggle", "expand", "collapse", "show-menu", "scroll-into-view", "increment"] {
            XCTAssertEqual(try run(action, plain), .refused, action)
        }
        XCTAssertEqual(disabled.sent + plain.sent, [])
    }

    func testPressIsSentOnce() throws {
        let button = FakeElement(actions: [kAXPressAction])

        XCTAssertEqual(try run("press", button), .init(submission: .complete, effect: .notChecked))
        XCTAssertEqual(button.sent, [kAXPressAction])
    }

    func testToggleReportsWhetherTheValueChanged() throws {
        let checkbox = FakeElement([kAXRoleAttribute: kAXCheckBoxRole, kAXValueAttribute: 0],
                                   actions: [kAXPressAction])

        XCTAssertEqual(try run("toggle", checkbox).effect, .notObserved)
        checkbox.onPerform = { $0.attributes[kAXValueAttribute] = 1 }
        XCTAssertEqual(try run("toggle", checkbox).effect, .observed)
    }

    func testALateStateChangeIsObserved() throws {
        let checkbox = FakeElement([kAXRoleAttribute: kAXCheckBoxRole, kAXValueAttribute: 0],
                                   actions: [kAXPressAction])
        var waits = 0

        let outcome = try AccessibilityActionRunner.run(
            "toggle", value: nil, on: checkbox,
            settle: {
                waits += 1
                if waits == 3 { checkbox.attributes[kAXValueAttribute] = 1 }
                return waits < 10
            })

        XCTAssertEqual(outcome.effect, .observed)
        XCTAssertEqual(checkbox.sent, [kAXPressAction])
    }

    func testExpandDoesNothingWhenAlreadyExpanded() throws {
        let row = FakeElement([kAXExpandedAttribute: true], settable: [kAXExpandedAttribute])

        XCTAssertEqual(try run("expand", row), .init(submission: .none, effect: .observed))
        XCTAssertEqual(row.sent, [])
        XCTAssertEqual(try run("collapse", row), .init(submission: .complete, effect: .observed))
    }

    func testSetValueKeepsTheAttributeType() throws {
        let text = FakeElement([kAXValueAttribute: "old"], settable: [kAXValueAttribute])
        let slider = FakeElement([kAXValueAttribute: 5], settable: [kAXValueAttribute])

        XCTAssertEqual(try run("set-value", text, value: "").effect, .observed)
        XCTAssertEqual(text.attributes[kAXValueAttribute] as? String, "")
        XCTAssertEqual(try run("set-value", slider, value: "7.5").effect, .observed)
        XCTAssertEqual(slider.attributes[kAXValueAttribute] as? Double, 7.5)
        XCTAssertThrowsError(try run("set-value", slider, value: "loud"))
        XCTAssertThrowsError(try run("set-value", text))
    }

    func testASliderThatShowsTextIsSetWithANumber() throws {
        let slider = FakeElement([kAXValueAttribute: "50%", kAXMaxValueAttribute: 100],
                                 settable: [kAXValueAttribute])

        // The app chooses the new text, so there is nothing to compare it with.
        XCTAssertEqual(try run("set-value", slider, value: "40"),
                       .init(submission: .complete, effect: .notChecked))
        XCTAssertEqual(slider.attributes[kAXValueAttribute] as? Double, 40)
        slider.attributes[kAXValueAttribute] = "40%"
        XCTAssertThrowsError(try run("set-value", slider, value: "40%"))
    }

    func testTimeoutIsUnknownAndADeadElementIsStale() {
        let button = FakeElement(actions: [kAXPressAction])
        button.failure = .timedOut
        XCTAssertEqual(try run("press", button), .unknown)
        XCTAssertEqual(button.sent.count, 1)

        button.failure = .defunct
        XCTAssertThrowsError(try run("press", button)) {
            XCTAssertEqual($0 as? AccessibilityActionError, .staleNode)
        }
    }

    func testRetentionKeepsTheLastFourSnapshots() {
        var retention = AccessibilityElementRetention()
        for id in 1...5 { retention.store(["w0/a": NSNumber(value: id)], for: Int64(id)) }

        guard case .staleRef = retention.lookup(snapshotId: 1, nodeKey: "w0/a") else {
            return XCTFail("the oldest snapshot must be evicted")
        }
        guard case .staleNode = retention.lookup(snapshotId: 5, nodeKey: "w0/b") else {
            return XCTFail("a missing key must be a stale node")
        }
        guard case let .found(element) = retention.lookup(snapshotId: 2, nodeKey: "w0/a") else {
            return XCTFail("a retained element must be found")
        }
        XCTAssertEqual(element as? NSNumber, 2)
    }
}
