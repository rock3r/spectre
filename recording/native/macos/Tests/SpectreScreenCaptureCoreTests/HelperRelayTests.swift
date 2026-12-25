import XCTest
@testable import SpectreScreenCaptureCore

final class HelperRelayTests: XCTestCase {
    private func needsRelay(_ arguments: [String], isApp: Bool = true, isWorker: Bool = false,
                            screenRecording: Bool = false, accessibility: Bool = false) -> Bool {
        HelperRelay.needsRelay(arguments: arguments, isApp: isApp, isWorker: isWorker,
                               screenRecording: { screenRecording }, accessibility: { accessibility })
    }

    func testRelaysOnlyWhenTheStartingProgramLacksThePermissionTheModeNeeds() {
        XCTAssertTrue(needsRelay(["--mode", "preflight"], accessibility: true))
        XCTAssertFalse(needsRelay(["--mode", "preflight"], screenRecording: true))
        XCTAssertTrue(needsRelay(["accessibility-session"], screenRecording: true))
        XCTAssertFalse(needsRelay(["accessibility-session"], accessibility: true))
        XCTAssertTrue(needsRelay(["accessibility-snapshot"], screenRecording: true))
    }

    func testAskingForPermissionAlwaysActsForTheHelperItself() {
        for arguments in [["--mode", "guide-permissions"], ["--guide-permissions"], ["--mode", "request"]] {
            XCTAssertTrue(needsRelay(arguments, screenRecording: true, accessibility: true))
        }
    }

    func testTheAppLauncherStaysAChildOfTheDaemon() {
        XCTAssertFalse(needsRelay(["app-launcher"]))
    }

    func testAWorkerThatIsQuitContinuesOnceInANewProcess() {
        XCTAssertTrue(HelperRelay.canRestart([HelperRelay.workerVariable: "1"]))
        XCTAssertFalse(HelperRelay.canRestart([HelperRelay.workerVariable: "2"]))
        XCTAssertFalse(HelperRelay.canRestart([:]))
    }

    func testNeverRelaysAgainOrOutsideTheAppBundle() {
        XCTAssertFalse(needsRelay(["--mode", "guide-permissions"], isWorker: true))
        XCTAssertFalse(needsRelay(["--mode", "preflight"], isApp: false))
    }
}
