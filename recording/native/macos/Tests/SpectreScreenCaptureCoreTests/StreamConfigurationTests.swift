import CoreGraphics
import CoreMedia
import XCTest

@testable import SpectreScreenCaptureCore

final class StreamConfigurationTests: XCTestCase {
    func testCapturesAreInSRGBOnEveryDisplay() {
        let config = streamConfiguration(
            width: 640, height: 480, sourceRect: nil, fps: 30, captureCursor: false)

        XCTAssertEqual(config.colorSpaceName as String, CGColorSpace.sRGB as String)
    }

    func testKeepsTheRequestedSizeCropRateAndCursor() {
        let crop = CGRect(x: 10, y: 20, width: 30, height: 40)

        let config = streamConfiguration(
            width: 60, height: 80, sourceRect: crop, fps: 15, captureCursor: true)

        XCTAssertEqual(config.width, 60)
        XCTAssertEqual(config.height, 80)
        XCTAssertEqual(config.sourceRect, crop)
        XCTAssertEqual(config.minimumFrameInterval, CMTime(value: 1, timescale: 15))
        XCTAssertTrue(config.showsCursor)
    }
}
