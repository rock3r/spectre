import AVFoundation
import AppKit
import CoreGraphics
import CoreImage
import CoreMedia
import Foundation
import ImageIO
import ScreenCaptureKit
import UniformTypeIdentifiers

struct DisplayPixelDimensions: Equatable {
    let width: Int
    let height: Int

    func outputSize(for logicalSize: CGSize, in bounds: CGRect) throws -> CGSize {
        guard width > 0, height > 0, bounds.width > 0, bounds.height > 0 else {
            throw CLIError(code: 5, message: "display has invalid logical or backing dimensions")
        }
        return CGSize(
            width: max(1, Int((logicalSize.width * CGFloat(width) / bounds.width).rounded())),
            height: max(1, Int((logicalSize.height * CGFloat(height) / bounds.height).rounded())))
    }
}

struct DisplayDimensionResolver {
    let bounds: (CGDirectDisplayID) -> CGRect
    let modePixels: (CGDirectDisplayID) -> CGSize?
    let rotation: (CGDirectDisplayID) -> Double
    let screenScale: (CGDirectDisplayID) -> CGFloat?

    init(
        bounds: @escaping (CGDirectDisplayID) -> CGRect = CGDisplayBounds,
        modePixels: @escaping (CGDirectDisplayID) -> CGSize? = { displayID in
            guard let mode = CGDisplayCopyDisplayMode(displayID) else { return nil }
            return CGSize(width: CGFloat(mode.pixelWidth), height: CGFloat(mode.pixelHeight))
        },
        rotation: @escaping (CGDirectDisplayID) -> Double = CGDisplayRotation,
        screenScale: @escaping (CGDirectDisplayID) -> CGFloat? = { displayID in
            NSScreen.screens.first { screen in
                (screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?
                    .uint32Value == displayID
            }?.backingScaleFactor
        }
    ) {
        self.bounds = bounds
        self.modePixels = modePixels
        self.rotation = rotation
        self.screenScale = screenScale
    }

    func pixelDimensions(for displayID: CGDirectDisplayID) throws -> DisplayPixelDimensions {
        let displayBounds = bounds(displayID)
        guard displayBounds.width > 0, displayBounds.height > 0 else {
            throw CLIError(code: 5, message: "display \(displayID) has invalid logical bounds")
        }
        if let pixels = modePixels(displayID), pixels.width > 0, pixels.height > 0 {
            if abs(rotation(displayID).truncatingRemainder(dividingBy: 180)) == 90 {
                return DisplayPixelDimensions(width: Int(pixels.height), height: Int(pixels.width))
            }
            return DisplayPixelDimensions(width: Int(pixels.width), height: Int(pixels.height))
        }
        if let scale = screenScale(displayID), scale > 0 {
            return DisplayPixelDimensions(
                width: Int((displayBounds.width * scale).rounded()),
                height: Int((displayBounds.height * scale).rounded()))
        }
        throw CLIError(code: 5, message: "cannot resolve backing pixels for display \(displayID)")
    }

    func outputSize(
        for logicalSize: CGSize, on displayID: CGDirectDisplayID, minimumDimension: Int
    ) throws -> CGSize {
        let output = try pixelDimensions(for: displayID).outputSize(
            for: logicalSize, in: bounds(displayID))
        return CGSize(
            width: max(minimumDimension, Int(output.width)),
            height: max(minimumDimension, Int(output.height)))
    }
}

func dominantDisplayID(
    for frame: CGRect, displays: [(CGDirectDisplayID, CGRect)]
) -> CGDirectDisplayID? {
    displays
        .map { display -> (CGDirectDisplayID, CGFloat) in
            let overlap = frame.intersection(display.1)
            return (display.0, overlap.isNull ? 0 : overlap.width * overlap.height)
        }
        .filter { $0.1 > 0 }
        .max(by: { $0.1 < $1.1 })?
        .0
}

// MARK: - CLI contract
//
// spectre-screencapture
//   --mode <recording|screenshot|stills|preflight|request|guide-permissions>
//                              Optional. Default recording.
//                              stills:    keeps one stream on the window and answers still
//                                         requests on stdin (see StillsProtocol.swift).
//                              preflight: CGPreflightScreenCaptureAccess only (never prompts).
//                              request:   CGRequestScreenCaptureAccess (human-invoked only).
//                              guide-permissions: SwiftUI guided Settings flow (#192).
//   --source <window|region>   Optional. Default window. Ignored for preflight/request.
//   --pid <jvm pid>            Required for window source. Filters CGWindowList by owner PID so we never
//                              capture another process's window matching the discriminator.
//   --title-contains <suffix>  Window source selector. Substring match on the target window's kCGWindowName.
//                              Ambiguous substring matches fail with exit 7.
//   --frame <x,y,w,h>          Window source selector for untitled or shared-title windows (JWindow, plain AWT
//                              Window). Matches the on-screen window of --pid whose frame equals
//                              this rect within 1 point. Global CG coordinates in points, top-left
//                              origin (the same space as AWT bounds). x/y may be negative.
//                              Exactly one of --title-contains and --frame is required.
//   --region <x,y,w,h>         Required for region source. Coordinates use the selected
//                              display's top-left ScreenCaptureKit sourceRect space.
//   --crop <x,y,w,h>           Optional for window source. Crop rect relative to the window's
//                              top-left in the same point space as SCWindow.frame / AWT user
//                              space. Fixed for the recording lifetime (issue #186).
//   --display-index <int>      Optional for region source. Default 0; primary display first.
//   --output <path>            Required for recording/screenshot. Destination .mov/.mp4/.png.
//                              Not used by stills, which write pixels to stdout.
//   --fps <int>                Optional. Default 30.
//   --cursor <true|false>      Optional. Default true.
//   --file-type <mov|mp4>      Optional. AVAssetWriter container type. Defaults from output path.
//   --discovery-timeout-ms <int>  Optional. Default 2000.
//
// Lifecycle (recording/screenshot):
//   - On start, scans CGWindowListCopyWindowInfo until a window matching (pid, title-contains)
//     appears or the discovery timeout elapses.
//   - Streams frames via SCStream into AVAssetWriter (H.264) until either:
//       * stdin reads `q\n` (graceful, mirrors FfmpegRecorder's shutdown contract)
//       * stdin closes
//       * SIGTERM
//   - Always finalises the writer before exit so the requested movie file is playable.
//
// Preflight / request:
//   - Emit one JSON object on stdout (see ScreenCaptureAccessResult).
//   - Never start ScreenCaptureKit capture.
//
// Exit codes:
//   0  clean shutdown / access granted (preflight/request)
//   2  bad arguments
//   3  window not found within the discovery timeout
//   4  permission denied mid-capture (Screen Recording TCC during SCStream)
//   5  capture pipeline error after start
//   6  preflight/request: Screen Recording not granted (structured JSON on stdout)
//   7  --frame matched more than one window of --pid

public enum SpectreScreenCaptureCommand {
    public static func main(_ argv: [String] = CommandLine.arguments) async -> Never {
        do {
            let args = try Arguments.parse(argv)
            switch args.mode {
            case .preflight:
                let result = ScreenCaptureAccess.preflight(binaryPath: argv.first ?? "spectre-screencapture")
                FileHandle.standardOutput.write(Data(result.jsonLine.utf8))
                exit(result.granted ? 0 : 6)
            case .request:
                let result = ScreenCaptureAccess.request(binaryPath: argv.first ?? "spectre-screencapture")
                FileHandle.standardOutput.write(Data(result.jsonLine.utf8))
                exit(result.granted ? 0 : 6)
            case .guidePermissions:
                // Handled in SpectreScreenCaptureMain on the real main thread before any Task.
                FileHandle.standardError.write(
                    Data(
                        "spectre-screencapture: guide-permissions must be entered from the process main thread\n"
                            .utf8
                    )
                )
                exit(2)
            case .recording, .screenshot:
                let recorder = Recorder(arguments: args)
                try await recorder.run()
                exit(0)
            case .stills:
                let recorder = Recorder(arguments: args)
                try await recorder.serveStills()
                exit(0)
            }
        } catch let error as CLIError {
            FileHandle.standardError.write(Data("spectre-screencapture: \(error.message)\n".utf8))
            exit(error.code)
        } catch {
            FileHandle.standardError.write(
                Data("spectre-screencapture: unexpected error: \(error)\n".utf8))
            exit(5)
        }
    }
}

/// Structured TCC preflight / request result. One JSON object per line on stdout.
struct ScreenCaptureAccessResult {
    let granted: Bool
    let binaryPath: String
    let settingsPath: String
    let deepLink: String
    let guidance: String

    var jsonLine: String {
        // Manual JSON — keep the helper free of extra dependencies.
        let esc: (String) -> String = { raw in
            raw
                .replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"")
                .replacingOccurrences(of: "\n", with: "\\n")
        }
        return
            "{"
            + "\"granted\":\(granted ? "true" : "false"),"
            + "\"api\":\"CGPreflightScreenCaptureAccess\","
            + "\"binary\":\"\(esc(binaryPath))\","
            + "\"settings_path\":\"\(esc(settingsPath))\","
            + "\"deep_link\":\"\(esc(deepLink))\","
            + "\"guidance\":\"\(esc(guidance))\""
            + "}\n"
    }
}

enum ScreenCaptureAccess {
    static let settingsPath =
        "System Settings → Privacy & Security → Screen & System Audio Recording"
    static let deepLink =
        "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"

    /// Never prompts. Uses CGPreflightScreenCaptureAccess only.
    static func preflight(binaryPath: String) -> ScreenCaptureAccessResult {
        let granted = CGPreflightScreenCaptureAccess()
        return result(granted: granted, binaryPath: binaryPath)
    }

    /// May prompt / create a System Settings row. Human-invoked only.
    static func request(binaryPath: String) -> ScreenCaptureAccessResult {
        _ = CGRequestScreenCaptureAccess()
        // Re-check; the user may still deny.
        let granted = CGPreflightScreenCaptureAccess()
        return result(granted: granted, binaryPath: binaryPath)
    }

    /// The guide's result: Screen Recording, plus a note when Accessibility is still missing.
    static func guideResult(screenRecording: Bool, accessibility: Bool, binaryPath: String)
        -> ScreenCaptureAccessResult {
        let base = result(granted: screenRecording, binaryPath: binaryPath)
        guard !accessibility else { return base }
        return ScreenCaptureAccessResult(
            granted: base.granted, binaryPath: base.binaryPath, settingsPath: base.settingsPath,
            deepLink: base.deepLink,
            guidance: base.guidance + " Accessibility is not granted. Only app sessions need it.")
    }

    static func result(granted: Bool, binaryPath: String) -> ScreenCaptureAccessResult {
        let guidance: String
        if granted {
            guidance =
                "Screen Recording is granted for \(binaryPath). Capture may proceed."
        } else {
            guidance =
                "Screen Recording is NOT granted for \(binaryPath). "
                + "An agent cannot click the TCC prompt (SecurityAgent is not automatable). "
                + "A human must open \(settingsPath) (deep link: \(deepLink)), enable "
                + "\(binaryPath) (or the host JVM that launches it), then restart that process. "
                + "Run `spectre permissions request` only when a human is present to approve."
        }
        return ScreenCaptureAccessResult(
            granted: granted,
            binaryPath: binaryPath,
            settingsPath: settingsPath,
            deepLink: deepLink,
            guidance: guidance
        )
    }
}

struct CLIError: Error {
    let code: Int32
    let message: String
}

struct Arguments {
    let mode: CaptureMode
    let source: CaptureSource
    let pid: pid_t?
    let titleContains: String?
    /// Exact CGWindowID selector. Exclusive with titleContains and frame.
    let windowId: CGWindowID?
    /// Untitled-window selector (points, global CG space). Exclusive with [titleContains].
    let frame: WindowFrame?
    let region: CaptureRegion?
    /// Optional window-relative crop (points). Only valid for window source.
    let crop: CaptureRegion?
    let displayIndex: Int
    let output: URL
    let fps: Int
    let captureCursor: Bool
    let fileType: RecordingFileType
    let discoveryTimeoutMs: Int
    /// When true, guide UI uses re-approval copy (#192).
    let reapproval: Bool

    static func parse(_ argv: [String]) throws -> Arguments {
        var mode = CaptureMode.recording
        var source = CaptureSource.window
        var pid: pid_t?
        var titleContains: String?
        var windowId: CGWindowID?
        var frame: WindowFrame?
        var region: CaptureRegion?
        var crop: CaptureRegion?
        var displayIndex = 0
        var output: String?
        var fps = 30
        var cursor = true
        var fileType: RecordingFileType?
        var discoveryTimeoutMs = 2000
        var reapproval = false

        var i = 1
        while i < argv.count {
            let key = argv[i]
            // Boolean flag form for preflight (issue #187): --preflight with no value.
            if key == "--preflight" {
                mode = .preflight
                i += 1
                continue
            }
            if key == "--request-access" {
                mode = .request
                i += 1
                continue
            }
            if key == "--guide-permissions" {
                mode = .guidePermissions
                i += 1
                continue
            }
            if key == "--reapproval" {
                reapproval = true
                i += 1
                continue
            }
            guard i + 1 < argv.count else {
                throw CLIError(code: 2, message: "missing value for \(key)")
            }
            let value = argv[i + 1]
            switch key {
            case "--mode":
                guard let parsed = CaptureMode(rawValue: value) else {
                    throw CLIError(
                        code: 2,
                        message:
                            "--mode must be recording, screenshot, stills, preflight, request, or guide-permissions"
                    )
                }
                mode = parsed
            case "--source":
                guard let parsed = CaptureSource(rawValue: value) else {
                    throw CLIError(code: 2, message: "--source must be window or region")
                }
                source = parsed
            case "--pid":
                guard let parsed = pid_t(value) else {
                    throw CLIError(code: 2, message: "--pid must be an integer")
                }
                pid = parsed
            case "--title-contains":
                titleContains = value
            case "--window-id":
                guard let parsed = UInt32(value), parsed > 0 else {
                    throw CLIError(code: 2, message: "--window-id must be a positive CGWindowID")
                }
                windowId = CGWindowID(parsed)
            case "--frame":
                frame = try WindowFrame.parse(value)
            case "--region":
                region = try CaptureRegion.parse(value, flag: "--region")
            case "--crop":
                crop = try CaptureRegion.parse(value, flag: "--crop")
            case "--display-index":
                guard let parsed = Int(value), parsed >= 0 else {
                    throw CLIError(code: 2, message: "--display-index must be >= 0")
                }
                displayIndex = parsed
            case "--output":
                output = value
            case "--fps":
                guard let parsed = Int(value), parsed > 0 else {
                    throw CLIError(code: 2, message: "--fps must be a positive integer")
                }
                fps = parsed
            case "--cursor":
                guard let parsed = Bool(value) else {
                    throw CLIError(code: 2, message: "--cursor must be true or false")
                }
                cursor = parsed
            case "--file-type":
                guard let parsed = RecordingFileType(rawValue: value) else {
                    throw CLIError(code: 2, message: "--file-type must be mov or mp4")
                }
                fileType = parsed
            case "--discovery-timeout-ms":
                guard let parsed = Int(value), parsed >= 0 else {
                    throw CLIError(code: 2, message: "--discovery-timeout-ms must be >= 0")
                }
                discoveryTimeoutMs = parsed
            default:
                throw CLIError(code: 2, message: "unknown argument: \(key)")
            }
            i += 2
        }

        if mode == .preflight || mode == .request || mode == .guidePermissions {
            // Dummy output — preflight/request/guide never open the file.
            let dummy = URL(fileURLWithPath: "/dev/null")
            return Arguments(
                mode: mode,
                source: source,
                pid: pid,
                titleContains: titleContains,
                windowId: windowId,
                frame: frame,
                region: region,
                crop: crop,
                displayIndex: displayIndex,
                output: dummy,
                fps: fps,
                captureCursor: cursor,
                fileType: fileType ?? .mp4,
                discoveryTimeoutMs: discoveryTimeoutMs,
                reapproval: reapproval
            )
        }

        switch source {
        case .window:
            guard pid != nil else { throw CLIError(code: 2, message: "--pid is required") }
            let selectorCount =
                (titleContains != nil ? 1 : 0) + (windowId != nil ? 1 : 0) + (frame != nil ? 1 : 0)
            if selectorCount > 1 {
                throw CLIError(
                    code: 2,
                    message: "--title-contains, --window-id and --frame are mutually exclusive")
            }
            if selectorCount == 0 {
                throw CLIError(
                    code: 2,
                    message: "--title-contains, --window-id or --frame is required")
            }
        case .region:
            if mode == .stills {
                throw CLIError(code: 2, message: "--mode stills only supports --source window")
            }
            guard region != nil else { throw CLIError(code: 2, message: "--region is required") }
            guard mode == .recording || mode == .screenshot else {
                throw CLIError(
                    code: 2, message: "region source only supports --mode recording or screenshot")
            }
            if crop != nil {
                throw CLIError(
                    code: 2,
                    message: "--crop is only valid with --source window (region uses --region)")
            }
            if frame != nil || windowId != nil {
                throw CLIError(
                    code: 2,
                    message: "--frame and --window-id are only valid with --source window")
            }
        }
        // Stills go to stdout; a dummy output keeps the struct total. An explicit output is
        // rejected so a stills session can never remove a file it does not write.
        if mode == .stills && output != nil {
            throw CLIError(code: 2, message: "--output is not valid with --mode stills")
        }
        let resolvedOutput = mode == .stills ? "/dev/null" : output
        guard let resolvedOutput, !resolvedOutput.isEmpty else {
            throw CLIError(code: 2, message: "--output is required")
        }
        let outputUrl = URL(fileURLWithPath: resolvedOutput)

        return Arguments(
            mode: mode,
            source: source,
            pid: pid,
            titleContains: titleContains,
            windowId: windowId,
            frame: frame,
            region: region,
            crop: crop,
            displayIndex: displayIndex,
            output: outputUrl,
            fps: fps,
            captureCursor: cursor,
            fileType: fileType ?? RecordingFileType.forOutput(outputUrl),
            discoveryTimeoutMs: discoveryTimeoutMs,
            reapproval: reapproval
        )
    }
}

enum CaptureMode: String {
    case recording
    case screenshot
    case stills
    case preflight
    case request
    case guidePermissions = "guide-permissions"
}

enum CaptureSource: String {
    case window
    case region
}

enum RecordingFileType: String {
    case mov
    case mp4

    static func forOutput(_ output: URL) -> RecordingFileType {
        if output.pathExtension.lowercased() == "mp4" {
            return .mp4
        }
        return .mov
    }

    var assetWriterFileType: AVFileType {
        switch self {
        case .mov:
            return .mov
        case .mp4:
            return .mp4
        }
    }
}

struct CaptureRegion: Equatable {
    let x: Int
    let y: Int
    let width: Int
    let height: Int

    static func parse(_ value: String, flag: String = "--region") throws -> CaptureRegion {
        let parts = value.split(separator: ",", omittingEmptySubsequences: false)
        guard parts.count == 4, let x = Int(parts[0]), let y = Int(parts[1]),
            let width = Int(parts[2]), let height = Int(parts[3])
        else {
            throw CLIError(code: 2, message: "\(flag) must be x,y,width,height")
        }
        guard x >= 0, y >= 0, width > 0, height > 0 else {
            throw CLIError(
                code: 2,
                message:
                    "\(flag) x/y must be non-negative and width/height must be positive")
        }
        return CaptureRegion(x: x, y: y, width: width, height: height)
    }

    func sourceRect() -> CGRect {
        CGRect(
            x: CGFloat(x),
            y: CGFloat(y),
            width: CGFloat(width),
            height: CGFloat(height)
        )
    }
}

/// On-screen frame of an untitled target window, in global CG points (top-left origin).
struct WindowFrame: Equatable {
    let x: Int
    let y: Int
    let width: Int
    let height: Int

    /// Rounding slack between AWT's integer bounds and the window server's frame.
    static let tolerance: CGFloat = 1

    static func parse(_ value: String) throws -> WindowFrame {
        let parts = value.split(separator: ",", omittingEmptySubsequences: false)
        guard parts.count == 4, let x = Int(parts[0]), let y = Int(parts[1]),
            let width = Int(parts[2]), let height = Int(parts[3])
        else {
            throw CLIError(code: 2, message: "--frame must be x,y,width,height")
        }
        guard width > 0, height > 0 else {
            throw CLIError(code: 2, message: "--frame width/height must be positive")
        }
        return WindowFrame(x: x, y: y, width: width, height: height)
    }

    func matches(_ rect: CGRect) -> Bool {
        abs(rect.minX - CGFloat(x)) <= WindowFrame.tolerance
            && abs(rect.minY - CGFloat(y)) <= WindowFrame.tolerance
            && abs(rect.width - CGFloat(width)) <= WindowFrame.tolerance
            && abs(rect.height - CGFloat(height)) <= WindowFrame.tolerance
    }

    var description: String { "\(x),\(y),\(width),\(height)" }
}

/// How the helper picks the target among the windows of `--pid`.
enum WindowSelector {
    case titleContains(String)
    case windowId(CGWindowID)
    case frame(WindowFrame)

    var description: String {
        switch self {
        case .titleContains(let title): return "title containing '\(title)'"
        case .windowId(let id): return "window id \(id)"
        case .frame(let frame): return "frame \(frame.description)"
        }
    }
}

/// The window-server facts the selector needs, detached from `SCWindow` so it can be tested.
struct WindowCandidate<ID> {
    let id: ID
    /// The window-server id, kept apart from `id`, which may be an `SCWindow`.
    var windowId: CGWindowID? = nil
    let pid: pid_t
    let title: String?
    let frame: CGRect
}

/// Returns the selected window, or nil when no window matches yet (the caller keeps polling).
///
/// Every selector must match exactly one owned window. More than one match would make capture a
/// guess, so ambiguity fails with exit 7 instead. The caller keeps polling then too, because macOS
/// lists a closed window until its closing animation ends.
func selectWindow<ID>(
    _ candidates: [WindowCandidate<ID>],
    pid: pid_t,
    selector: WindowSelector
) throws -> ID? {
    let owned = candidates.filter { $0.pid == pid }
    switch selector {
    case .titleContains(let titleContains):
        let matches = owned.filter { candidate in
            guard let title = candidate.title, !title.isEmpty else { return false }
            return title.contains(titleContains)
        }
        if matches.count > 1 {
            throw CLIError(
                code: 7,
                message:
                    "\(matches.count) windows with pid=\(pid) have titles containing '\(titleContains)'; "
                    + "cannot select one of them")
        }
        return matches.first?.id
    case .windowId(let windowId):
        return owned.first { $0.windowId == windowId }?.id
    case .frame(let frame):
        let matches = owned.filter { frame.matches($0.frame) }
        if matches.count > 1 {
            throw CLIError(
                code: 7,
                message:
                    "\(matches.count) windows with pid=\(pid) have frame \(frame.description); "
                    + "cannot select one of them")
        }
        return matches.first?.id
    }
}

/// Polls `candidates` until exactly one window matches. After `timeout` it fails with the reason of
/// the last poll: no match (exit 3) or more than one (exit 7).
func pollForWindow<ID>(
    pid: pid_t,
    selector: WindowSelector,
    timeout: TimeInterval,
    candidates: () async throws -> [WindowCandidate<ID>]
) async throws -> ID {
    let deadline = Date().addingTimeInterval(timeout)
    var failure: CLIError
    repeat {
        let current = try await candidates()
        do {
            if let match = try selectWindow(current, pid: pid, selector: selector) { return match }
            failure = CLIError(
                code: 3,
                message:
                    "no window with pid=\(pid) and \(selector.description) found within \(Int(timeout * 1000)) ms"
            )
        } catch let ambiguous as CLIError {
            failure = ambiguous
        }
        try await Task.sleep(nanoseconds: 50_000_000)  // 50 ms
    } while Date() < deadline
    throw failure
}

/// Why an open stills session no longer shows the window its selector picks, or nil (#605).
///
/// The JVM keys a session by its selector, so the session's window must still be the one the
/// selector would pick: its title must still contain the title selector, and its frame must still
/// be the only frame of `pid` that matches the frame selector.
///
/// The window must also still have `sessionSize`, which set the size of the stills. macOS animates a
/// new window past its final size, and the frame geometry does not show that change.
func staleSelectorReason<ID: Equatable>(
    _ candidates: [WindowCandidate<ID>],
    pid: pid_t,
    selector: WindowSelector,
    sessionWindow: ID,
    sessionSize: CGSize
) -> String? {
    let owned = candidates.filter { $0.pid == pid }
    guard let current = owned.first(where: { $0.id == sessionWindow }) else {
        return "the window was closed or hidden"
    }
    guard abs(current.frame.width - sessionSize.width) <= 0.5,
        abs(current.frame.height - sessionSize.height) <= 0.5
    else {
        return "the window size changed"
    }
    switch selector {
    case .titleContains(let titleContains):
        guard let title = current.title, title.contains(titleContains) else {
            return "the window title changed"
        }
        if owned.filter({ $0.title?.contains(titleContains) == true }).count > 1 {
            return "another window now has a matching title"
        }
        return nil
    case .windowId:
        return nil
    case .frame(let frame):
        guard frame.matches(current.frame) else { return "the window frame changed" }
        if owned.filter({ frame.matches($0.frame) }).count > 1 {
            return "another window now has the same frame"
        }
        return nil
    }
}

/// The on-screen windows as `WindowCandidate`s, from the window server's window list. Cheaper than
/// `SCShareableContent`, so a stills session can check its window on every still.
func onScreenWindowCandidates() -> [WindowCandidate<CGWindowID>] {
    guard
        let list = CGWindowListCopyWindowInfo(
            [.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]]
    else {
        return []
    }
    return list.compactMap { info in
        guard let number = info[kCGWindowNumber as String] as? NSNumber,
            let owner = info[kCGWindowOwnerPID as String] as? NSNumber,
            let boundsDictionary = info[kCGWindowBounds as String] as? NSDictionary,
            let bounds = CGRect(dictionaryRepresentation: boundsDictionary as CFDictionary)
        else {
            return nil
        }
        return WindowCandidate(
            id: CGWindowID(number.uint32Value), windowId: CGWindowID(number.uint32Value),
            pid: owner.int32Value,
            title: info[kCGWindowName as String] as? String, frame: bounds)
    }
}

/// The stream settings for a still or a recording.
func streamConfiguration(
    width: Int, height: Int, sourceRect: CGRect?, fps: Int, captureCursor: Bool
) -> SCStreamConfiguration {
    let config = SCStreamConfiguration()
    config.width = width
    config.height = height
    if let sourceRect {
        config.sourceRect = sourceRect
    }
    config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
    config.showsCursor = captureCursor
    config.queueDepth = 8
    config.pixelFormat = kCVPixelFormatType_32BGRA
    // Without this, the pixels have the display's own colour values, so the same window gives
    // different colours on another display.
    config.colorSpaceName = CGColorSpace.sRGB
    return config
}

// Frame handling lives in a final class with a NSLock rather than an actor. Two reasons:
//
// 1. SCStream invokes `stream(_:didOutputSampleBuffer:of:)` synchronously on the dispatch
//    queue we hand it. CMSampleBuffer instances handed in are owned by the SCStream and freed
//    when the callback returns — bouncing them across an actor boundary via `Task { await }`
//    races against that deallocation and produces SIGABRT during AVAssetWriter consumption.
//    Processing on-queue with a lock keeps the buffer alive for the whole append.
//
// 2. AVAssetWriter / AVAssetWriterInput don't tolerate concurrent calls. A serial lock is
//    cheaper than serialising through an actor's executor and avoids the actor-reentrancy
//    foot-gun on `await writer.finishWriting()`.
final class Recorder {
    private let args: Arguments
    private let displayDimensions: DisplayDimensionResolver
    private let lock = NSLock()
    private var stream: SCStream?
    private var writer: AVAssetWriter?
    private var videoInput: AVAssetWriterInput?
    private var pixelBufferAdaptor: AVAssetWriterInputPixelBufferAdaptor?
    private var sessionStarted = false
    private var pipelineError: Error?
    private var framesSeen: Int = 0
    private var recordingFile: URL?
    private var framesAppended: Int = 0
    // Wakes startup after either its first successfully appended frame or a terminal pipeline
    // error. The waiter inspects the protected state to distinguish the two outcomes.
    private let firstRecordingFrameResult = DispatchSemaphore(value: 0)
    private var framesDropped: Int = 0
    // Stills mode: the newest complete frame, its geometry, and a counter that tells a still
    // request whether a frame arrived after it. Guarded by `stillsCondition`, not `lock`.
    private let stillsCondition = NSCondition()
    private var latestStill: CVPixelBuffer?
    private var latestStillGeometry: StillGeometry?
    private var stillFrameCount: Int = 0
    private var streamDelegate: StreamLogger?
    private var frameOutput: FrameOutput?
    private let ciContext = CIContext()
    // Retained for the lifetime of `run()` so the SIGTERM dispatch source isn't deallocated
    // when `waitForStop`'s continuation-setup closure returns. Without this, the source goes
    // away — and `signal(SIGTERM, SIG_IGN)` is still in effect, which means SIGTERM gets
    // silently swallowed and the JVM-side `process.destroy()` fallback does nothing useful.
    // (Same FrameOutput-style retain bug pattern, second instance.)
    private var sigtermSource: DispatchSourceSignal?
    // Signalled by either the stdin reader (q on stdin / EOF) or the SIGTERM dispatch source.
    // `waitForStop` blocks on this; whichever signal arrives first wakes the recorder up so
    // `finalize()` can run. Created up front so the SIGTERM handler installed in `run()`
    // before READY is emitted has a valid target — otherwise there'd be a race between READY
    // and the handler being wired up.
    private let stopRequested = DispatchSemaphore(value: 0)

    init(arguments: Arguments, displayDimensions: DisplayDimensionResolver = DisplayDimensionResolver()) {
        self.args = arguments
        self.displayDimensions = displayDimensions
    }

    func run() async throws {
        // Install the SIGTERM handler BEFORE startCapture writes the READY marker. The
        // JVM-side recorder treats READY as "you may now call stop() / process.destroy()", so
        // by the time the JVM is allowed to send SIGTERM the dispatch source is guaranteed
        // to be in place. Without this ordering, there'd be a brief window where SIGTERM
        // could arrive after `signal(SIGTERM, SIG_IGN)` was set but before the dispatch
        // source resumed — silently dropping the signal.
        installSigtermHandler()

        // Validate output path before doing any expensive setup. Catches the common
        // typo case (caller passed a directory path) without first paying the SCK init
        // + window discovery cost. Pure precondition check, doesn't depend on a window
        // existing.
        try validateOutputPath(args.output)
        defer {
            if let recordingFile { _ = unlink(recordingFile.path) }
        }

        let target = try await discoverTarget()
        try await startCapture(target: target)
        var waitError: Error?
        if args.mode == .recording {
            await waitForStop()
        } else {
            do {
                try await waitForScreenshot()
            } catch {
                waitError = error
            }
        }
        try await finalize()
        let (seen, appended, dropped) = frameCounts()
        // Diagnostic counters always printed to stderr so the JVM-side smoke can see whether
        // the helper actually saw frames or was just sat there idle.
        FileHandle.standardError.write(
            Data(
                "spectre-screencapture: frames seen=\(seen) accepted=\(appended) dropped=\(dropped)\n"
                    .utf8)
        )
        if let pipelineError = currentPipelineError() {
            throw CLIError(
                code: 5, message: "capture pipeline error: \(pipelineError.localizedDescription)")
        }
        if let waitError {
            throw waitError
        }
        if let recordingFile {
            guard rename(recordingFile.path, args.output.path) == 0 else {
                throw CLIError(code: 5, message: "cannot install finalized recording: \(String(cString: strerror(errno)))")
            }
        }
        if args.mode == .recording && ProcessInfo.processInfo.environment["SPECTRE_RECORDING_RESULT"] == "1" {
            FileHandle.standardOutput.write(Data("RECORDING_RESULT \(dropped) \(args.crop != nil)\n".utf8))
        }
    }

    /// Pick scale from CoreGraphics display IDs. SCDisplay and CGDisplayBounds both use the
    /// top-left display coordinate space; NSScreen.frame uses AppKit's bottom-left space and must
    /// never be intersected with either one on vertically arranged desktops.
    private func backingPixelDimensions(for windowFrame: CGRect) throws -> (CGRect, DisplayPixelDimensions) {
        var count: UInt32 = 0
        guard CGGetActiveDisplayList(0, nil, &count) == .success, count > 0 else {
            throw CLIError(code: 5, message: "cannot enumerate active displays")
        }
        var ids = [CGDirectDisplayID](repeating: 0, count: Int(count))
        guard CGGetActiveDisplayList(count, &ids, &count) == .success else {
            throw CLIError(code: 5, message: "cannot read active displays")
        }
        let displays = ids.prefix(Int(count)).map { ($0, CGDisplayBounds($0)) }
        let id = dominantDisplayID(for: windowFrame, displays: displays) ?? CGMainDisplayID()
        return (displayDimensions.bounds(id), try displayDimensions.pixelDimensions(for: id))
    }

    /// Refuse to overwrite a directory if the caller mistakenly passed one as `--output`.
    /// AVAssetWriter would later fail on this anyway, but `try? FileManager.removeItem` would
    /// silently `rm -rf` the directory first — much worse failure mode for a typo. Run this
    /// up-front in `run()` so we fail fast on a precondition error before paying for SCK init
    /// and window discovery.
    private func validateOutputPath(_ url: URL) throws {
        var isDir: ObjCBool = false
        if FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), isDir.boolValue {
            throw CLIError(
                code: 2,
                message:
                    "--output points at an existing directory (\(url.path)); refusing to overwrite. Pass a file path."
            )
        }
    }

    private enum CaptureTarget {
        case window(SCWindow)
        case region(display: SCDisplay, region: CaptureRegion)
    }

    private func requirePid() throws -> pid_t {
        guard let pid = args.pid else { throw CLIError(code: 2, message: "--pid is required") }
        return pid
    }

    private func requireWindowSelector() throws -> WindowSelector {
        if let windowId = args.windowId {
            return .windowId(windowId)
        }
        if let frame = args.frame {
            return .frame(frame)
        }
        guard let titleContains = args.titleContains, !titleContains.isEmpty else {
            throw CLIError(code: 2, message: "--title-contains, --window-id or --frame is required")
        }
        return .titleContains(titleContains)
    }

    private func requireRegion() throws -> CaptureRegion {
        guard let region = args.region else {
            throw CLIError(code: 2, message: "--region is required")
        }
        return region
    }

    private func discoverTarget() async throws -> CaptureTarget {
        switch args.source {
        case .window:
            return .window(try await discoverTargetWindow())
        case .region:
            let region = try requireRegion()
            return .region(display: try await discoverTargetDisplay(), region: region)
        }
    }

    private func discoverTargetWindow() async throws -> SCWindow {
        let pid = try requirePid()
        let selector = try requireWindowSelector()
        return try await pollForWindow(
            pid: pid, selector: selector,
            timeout: Double(args.discoveryTimeoutMs) / 1000.0
        ) {
            let content: SCShareableContent
            do {
                content = try await SCShareableContent.excludingDesktopWindows(
                    false, onScreenWindowsOnly: true)
            } catch {
                throw CLIError(
                    code: 4, message: "screen recording permission denied: \(error)")
            }

            return content.windows.compactMap { window -> WindowCandidate<SCWindow>? in
                guard let owner = window.owningApplication?.processID else { return nil }
                return WindowCandidate(
                    id: window, windowId: window.windowID, pid: owner, title: window.title,
                    frame: window.frame)
            }
        }
    }

    private func discoverTargetDisplay() async throws -> SCDisplay {
        let content: SCShareableContent
        do {
            content = try await SCShareableContent.excludingDesktopWindows(
                false, onScreenWindowsOnly: true)
        } catch {
            throw CLIError(code: 4, message: "screen recording permission denied: \(error)")
        }
        let displays = sortedDisplays(content.displays)
        guard args.displayIndex < displays.count else {
            throw CLIError(
                code: 3,
                message:
                    "display index \(args.displayIndex) is out of range; only \(displays.count) display(s) are shareable"
            )
        }
        return displays[args.displayIndex]
    }

    private func sortedDisplays(_ displays: [SCDisplay]) -> [SCDisplay] {
        let mainDisplayId = CGMainDisplayID()
        let sorted = displays.sorted { lhs, rhs in
            if lhs.displayID == mainDisplayId { return true }
            if rhs.displayID == mainDisplayId { return false }
            if lhs.frame.minX != rhs.frame.minX { return lhs.frame.minX < rhs.frame.minX }
            return lhs.frame.minY < rhs.frame.minY
        }
        // A mirrored display can be present as a second SCDisplay at the same desktop frame while
        // AWT exposes only one capture rectangle (or vice versa). Both sides number unique frames,
        // so a mirror never shifts every later --display-index onto the wrong physical display.
        return sorted.reduce(into: [SCDisplay]()) { unique, display in
            if !unique.contains(where: { $0.frame == display.frame }) { unique.append(display) }
        }
    }

    private func startCapture(target: CaptureTarget) async throws {
        let filter: SCContentFilter
        let sourceRect: CGRect?
        let width: Int
        let height: Int

        switch target {
        case .window(let targetWindow):
            // Use the CG display ID whose top-left-space bounds dominate the window.
            let (displayBounds, pixels) = try backingPixelDimensions(for: targetWindow.frame)

            // Window-attached filter — output is the target window's pixels (optionally cropped
            // via sourceRect for embedded Compose surfaces / handle-less panels, issue #186).
            // Display-mode filters leave large black areas outside the window in the buffer.
            filter = SCContentFilter(desktopIndependentWindow: targetWindow)
            if let crop = args.crop {
                let validatedCrop = try validateWindowCrop(crop, windowSize: targetWindow.frame.size)
                // Crop is window-relative points (same space as SCWindow.frame / AWT user space).
                // Fixed at start for v1 — mid-recording resize/move of the surface is not followed.
                sourceRect = validatedCrop.sourceRect()
                let output = try pixels.outputSize(for: validatedCrop.sourceRect().size, in: displayBounds)
                width = max(2, Int(output.width))
                height = max(2, Int(output.height))
            } else {
                sourceRect = nil
                let output = try pixels.outputSize(for: targetWindow.frame.size, in: displayBounds)
                width = max(2, Int(output.width))
                height = max(2, Int(output.height))
            }
        case .region(let display, let region):
            // Both stills and movies preserve the selected display's backing pixels. Keep the
            // original point-space sourceRect; only the output buffer dimensions are scaled.
            let minimumDimension = args.mode == .recording ? 2 : 1
            let output = try displayDimensions.outputSize(
                for: region.sourceRect().size,
                on: display.displayID,
                minimumDimension: minimumDimension)
            width = Int(output.width)
            height = Int(output.height)
            filter = SCContentFilter(display: display, excludingWindows: [])
            sourceRect = region.sourceRect()
        }
        let config = streamConfiguration(
            width: width, height: height, sourceRect: sourceRect, fps: args.fps,
            captureCursor: args.captureCursor)

        // Re-validate the output path immediately before removing whatever's there. The
        // up-front `validateOutputPath` call in `run()` happens before window discovery, so
        // a directory could theoretically appear at the path during the discovery window.
        // Without this re-check, the unconditional `removeItem` would silently `rm -rf`
        // that directory tree — the destructive failure mode the guard is supposed to
        // prevent. Cheap stat call; runs once per recording start.
        if args.mode == .screenshot {
            try validateOutputPath(args.output)
            try? FileManager.default.removeItem(at: args.output)
        }

        if args.mode == .recording {
            // Publish only after a frame was accepted and AVAssetWriter finished successfully.
            let temporary = args.output.deletingLastPathComponent()
                .appendingPathComponent(".spectre-\(UUID().uuidString).\(args.output.pathExtension)")
            recordingFile = temporary
            let writer = try AVAssetWriter(
                outputURL: temporary, fileType: args.fileType.assetWriterFileType)
            let videoSettings: [String: Any] = [
                AVVideoCodecKey: AVVideoCodecType.h264,
                AVVideoWidthKey: width,
                AVVideoHeightKey: height,
            ]
            let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: videoSettings)
            videoInput.expectsMediaDataInRealTime = true

            let adaptor = AVAssetWriterInputPixelBufferAdaptor(
                assetWriterInput: videoInput,
                sourcePixelBufferAttributes: [
                    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                    kCVPixelBufferWidthKey as String: width,
                    kCVPixelBufferHeightKey as String: height,
                ]
            )

            guard writer.canAdd(videoInput) else {
                throw CLIError(
                    code: 5, message: "AVAssetWriter cannot accept the configured video input")
            }
            writer.add(videoInput)

            // Start writing BEFORE the stream so we never see a frame before the writer is ready.
            guard writer.startWriting() else {
                throw CLIError(
                    code: 5,
                    message:
                        "AVAssetWriter.startWriting returned false: \(writer.error?.localizedDescription ?? "unknown")"
                )
            }

            self.writer = writer
            self.videoInput = videoInput
            self.pixelBufferAdaptor = adaptor
        }

        let delegate = StreamLogger()
        delegate.recorder = self
        let stream = SCStream(filter: filter, configuration: config, delegate: delegate)
        // Keep the delegate alive for the stream's lifetime — SCStream stores it weakly.
        self.streamDelegate = delegate
        // Retain the frame output as a member — although `addStreamOutput` documents holding a
        // strong reference, in practice the only delivered frame in repeated runs was the very
        // first sample buffer, suggesting the output was being released right after start.
        // Holding a strong reference here removes the ambiguity.
        let output = FrameOutput { [weak self] sampleBuffer in
            self?.handleFrame(sampleBuffer)
        }
        self.frameOutput = output
        try stream.addStreamOutput(
            output, type: .screen,
            sampleHandlerQueue: DispatchQueue(label: "dev.sebastiano.spectre.frames"))

        try await stream.startCapture()
        self.stream = stream

        if args.mode == .recording {
            try await waitForFirstRecordingFrame()
        }

        // Signal the JVM-side recorder that capture is fully running. The JVM blocks on
        // reading this line from stdout in `start()` so it can return a recording handle
        // synchronously rather than racing against the helper's window-discovery + SCK init.
        // Keep this line single-token + newline-terminated; the JVM matches via `trim() ==
        // "READY"`.
        if args.mode != .stills {
            FileHandle.standardOutput.write(Data("READY\n".utf8))
        }
    }

    // Called on the SCStream's frame queue. Holds a lock for the whole pixel append so writer
    // mutations stay serial. Sample buffer is consumed synchronously, so we don't need to
    // CFRetain it across an async boundary.
    private func handleFrame(_ sampleBuffer: CMSampleBuffer) {
        lock.lock()
        defer { lock.unlock() }

        framesSeen += 1
        guard sampleBuffer.isValid else {
            framesDropped += 1
            return
        }

        if args.mode == .stills {
            guard isAcceptableFrameStatus(sampleBuffer),
                let imageBuffer = CMSampleBufferGetImageBuffer(sampleBuffer)
            else {
                framesDropped += 1
                return
            }
            framesAppended += 1
            let geometry = stillGeometry(of: sampleBuffer)
            stillsCondition.lock()
            latestStill = imageBuffer
            latestStillGeometry = geometry
            stillFrameCount += 1
            stillsCondition.broadcast()
            stillsCondition.unlock()
            return
        }

        if args.mode == .screenshot {
            guard framesAppended == 0 else { return }
            guard isAcceptableFrameStatus(sampleBuffer) else {
                framesDropped += 1
                return
            }
            guard let imageBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else {
                framesDropped += 1
                return
            }
            do {
                try writePng(imageBuffer)
                framesAppended += 1
                pipelineError = nil
                stopRequested.signal()
            } catch {
                framesDropped += 1
                if pipelineError == nil { pipelineError = error }
            }
            return
        }

        guard
            let writer = self.writer,
            let videoInput = self.videoInput,
            let adaptor = self.pixelBufferAdaptor
        else {
            framesDropped += 1
            return
        }

        guard isAcceptableFrameStatus(sampleBuffer) else {
            framesDropped += 1
            return
        }

        guard let imageBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else {
            framesDropped += 1
            return
        }

        let presentationTime = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        if !sessionStarted {
            writer.startSession(atSourceTime: presentationTime)
            sessionStarted = true
        }
        guard videoInput.isReadyForMoreMediaData else {
            framesDropped += 1
            return
        }
        if adaptor.append(imageBuffer, withPresentationTime: presentationTime) {
            framesAppended += 1
            if framesAppended == 1 {
                firstRecordingFrameResult.signal()
            }
        } else {
            framesDropped += 1
            if pipelineError == nil { pipelineError = writer.error }
            firstRecordingFrameResult.signal()
        }
    }

    // SCK tags each frame with an SCFrameStatus. We accept `complete` (content changed) and
    // `idle` (same pixels as last frame but a fresh timestamp at the configured cadence).
    // Filtering out `idle` produces a video that only contains transition frames — fine
    // for change-detection, useless for recording. The remaining states (`blank`,
    // `suspended`, `started`, `stopped`) carry no pixels worth writing.
    private func isAcceptableFrameStatus(_ sampleBuffer: CMSampleBuffer) -> Bool {
        guard
            let attachments =
                CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
                as? [[SCStreamFrameInfo: Any]],
            let status = attachments.first?[.status] as? Int
        else {
            return true
        }
        let acceptable: Set<Int> = [
            SCFrameStatus.complete.rawValue,
            SCFrameStatus.idle.rawValue,
        ]
        return acceptable.contains(status)
    }

    private func writePng(_ imageBuffer: CVImageBuffer) throws {
        let ciImage = CIImage(cvImageBuffer: imageBuffer)
        guard let cgImage = ciContext.createCGImage(ciImage, from: ciImage.extent) else {
            throw CLIError(code: 5, message: "could not create CGImage from ScreenCaptureKit frame")
        }
        guard
            let destination = CGImageDestinationCreateWithURL(
                args.output as CFURL, UTType.png.identifier as CFString, 1, nil)
        else {
            throw CLIError(code: 5, message: "could not create PNG destination at \(args.output.path)")
        }
        CGImageDestinationAddImage(destination, cgImage, nil)
        guard CGImageDestinationFinalize(destination) else {
            throw CLIError(code: 5, message: "could not write PNG screenshot to \(args.output.path)")
        }
    }

    /// Called by [StreamLogger.stream(_:didStopWithError:)] when SCStream stops unexpectedly
    /// (target window closed, display reconfigured, source invalidated, etc.). Stashes the
    /// error so [finalize] surfaces it as exit 5 AND signals [stopRequested] so the helper
    /// exits promptly rather than waiting for the JVM-side stop. Without the stop signal a
    /// dead-stream helper would hang on stdin until the JVM-side `RecordingHandle.stop()` was
    /// called (which might be much later, or never, depending on caller behaviour).
    func recordPipelineError(_ error: Error) {
        lock.lock()
        if pipelineError == nil { pipelineError = error }
        lock.unlock()
        stopRequested.signal()
        firstRecordingFrameResult.signal()
    }

    /// Installs a SIGTERM handler that wakes [waitForStop] via [stopRequested]. Called from
    /// [run] before [startCapture] writes the READY marker, so by the time the JVM is allowed
    /// to send SIGTERM the dispatch source is guaranteed to be in place.
    ///
    /// `signal(SIGTERM, SIG_IGN)` prevents the default action from firing; the dispatch source
    /// then picks up the signal instead. The source is retained on the recorder so the
    /// closure-scope lifetime issue that bit the FrameOutput / earlier sigtermSource retain
    /// bugs doesn't repeat — see `frameOutput` / earlier `sigtermSource` doc above.
    private func installSigtermHandler() {
        signal(SIGTERM, SIG_IGN)
        let source = DispatchSource.makeSignalSource(signal: SIGTERM, queue: .global())
        source.setEventHandler { [weak self] in
            self?.stopRequested.signal()
        }
        source.resume()
        self.sigtermSource = source
    }

    /// `--mode stills` (#605): one stream on the window, one still per `c` line on stdin.
    ///
    /// Starting and stopping a ScreenCaptureKit capture costs about a second per still in steady
    /// state, most of it in the stop: the next capture only starts once the last one has stopped.
    /// Visual idle takes several stills per sample, so an open stream answers each still from the
    /// newest frame instead.
    func serveStills() async throws {
        // No SIGTERM handler here: stills have no file to finalise, so the default action is fine.
        let target = try await discoverTarget()
        guard case .window(let window) = target else {
            throw CLIError(code: 2, message: "--mode stills only supports --source window")
        }
        let selector = try requireWindowSelector()
        let pid = try requirePid()
        try await startCapture(target: target)
        guard waitForStill(after: 0, timeout: .now() + 10) else {
            throw CLIError(code: 5, message: "timed out waiting for the first stills frame")
        }
        let sessionGeometry = currentStillGeometry()
        writeStdout(Data((StillsProtocol.ready + "\n").utf8))

        loop: while true {
            switch StillsProtocol.parseCommand(readLine()) {
            case .quit:
                break loop
            case .unknown:
                continue
            case .capture:
                writeStdout(
                    still(
                        sessionGeometry: sessionGeometry,
                        currentSelectorProblem: {
                            staleSelectorReason(
                                onScreenWindowCandidates(), pid: pid, selector: selector,
                                sessionWindow: window.windowID, sessionSize: window.frame.size)
                        }))
            }
        }
        if let stream {
            try? await stream.stopCapture()
        }
    }

    /// The reply to one still request. ScreenCaptureKit delivers a frame only when the window
    /// changes, so an unchanged window's newest frame is current. A request right after a change
    /// waits briefly for the frame that shows it.
    private func still(
        sessionGeometry: StillGeometry?,
        currentSelectorProblem: () -> String?
    ) -> Data {
        stillsCondition.lock()
        let requestedAt = stillFrameCount
        stillsCondition.unlock()
        _ = waitForStill(after: requestedAt, timeout: .now() + .milliseconds(50))

        if let error = currentPipelineError() {
            return staleReply("the capture stopped: \(error.localizedDescription)")
        }
        // Check the window after the wait: the frame that arrived may be the first one after a
        // change.
        if let problem = currentSelectorProblem() {
            return staleReply(problem)
        }
        stillsCondition.lock()
        let frame = latestStill
        let geometry = latestStillGeometry
        stillsCondition.unlock()
        guard let frame else { return staleReply("no frame") }
        if let sessionGeometry, let geometry, !sessionGeometry.matches(geometry) {
            return staleReply("the window size changed")
        }
        return frameReply(frame)
    }

    /// Waits until more than `count` stills frames have arrived, or until `timeout`.
    private func waitForStill(after count: Int, timeout: DispatchTime) -> Bool {
        let deadline = Date().addingTimeInterval(
            Double(Int64(timeout.uptimeNanoseconds) - Int64(DispatchTime.now().uptimeNanoseconds))
                / 1_000_000_000)
        stillsCondition.lock()
        defer { stillsCondition.unlock() }
        while stillFrameCount <= count {
            if !stillsCondition.wait(until: deadline) {
                return stillFrameCount > count
            }
        }
        return true
    }

    private func currentStillGeometry() -> StillGeometry? {
        stillsCondition.lock()
        defer { stillsCondition.unlock() }
        return latestStillGeometry
    }

    private func staleReply(_ reason: String) -> Data {
        Data((StillsProtocol.staleHeader(reason) + "\n").utf8)
    }

    /// `FRAME <width> <height>` and the BGRA rows, without the pixel buffer's row padding.
    private func frameReply(_ frame: CVPixelBuffer) -> Data {
        CVPixelBufferLockBaseAddress(frame, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(frame, .readOnly) }
        let width = CVPixelBufferGetWidth(frame)
        let height = CVPixelBufferGetHeight(frame)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(frame)
        guard let base = CVPixelBufferGetBaseAddress(frame) else {
            return staleReply("the frame has no pixels")
        }
        let rowBytes = width * 4
        var reply = Data((StillsProtocol.frameHeader(width: width, height: height) + "\n").utf8)
        reply.reserveCapacity(reply.count + rowBytes * height)
        for row in 0..<height {
            reply.append(base.advanced(by: row * bytesPerRow).assumingMemoryBound(to: UInt8.self),
                count: rowBytes)
        }
        return reply
    }

    private func stillGeometry(of sampleBuffer: CMSampleBuffer) -> StillGeometry? {
        guard
            let attachments =
                CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
                as? [[SCStreamFrameInfo: Any]],
            let info = attachments.first,
            let rectDictionary = info[.contentRect] as? NSDictionary,
            let contentRect = CGRect(dictionaryRepresentation: rectDictionary as CFDictionary)
        else {
            return nil
        }
        let contentScale = (info[.contentScale] as? NSNumber).map { CGFloat($0.doubleValue) } ?? 1
        let scaleFactor = (info[.scaleFactor] as? NSNumber).map { CGFloat($0.doubleValue) } ?? 1
        return StillGeometry(
            contentRect: contentRect, contentScale: contentScale, scaleFactor: scaleFactor)
    }

    private func writeStdout(_ data: Data) {
        FileHandle.standardOutput.write(data)
    }

    private func waitForStop() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let resumed = AtomicFlag()

            // Stdin reader — primary clean shutdown path. JVM-side `RecordingHandle.stop()`
            // writes `q` to stdin (mirrors `FfmpegRecorder`).
            DispatchQueue.global(qos: .utility).async {
                let handle = FileHandle.standardInput
                while true {
                    let chunk = try? handle.read(upToCount: 1)
                    guard let chunk, !chunk.isEmpty else {
                        if resumed.set() { continuation.resume() }
                        return
                    }
                    if chunk == Data([0x71]) {  // 'q'
                        if resumed.set() { continuation.resume() }
                        return
                    }
                }
            }

            // SIGTERM listener — wakes when the dispatch source installed in
            // `installSigtermHandler()` (called before READY) signals the semaphore. By
            // putting the wait on its own dispatch queue we don't block the continuation
            // setup closure.
            DispatchQueue.global(qos: .utility).async { [stopRequested = self.stopRequested] in
                stopRequested.wait()
                if resumed.set() { continuation.resume() }
            }
        }
    }

    private func waitForScreenshot() async throws {
        let completed = await withCheckedContinuation {
            (continuation: CheckedContinuation<Bool, Never>) in
            DispatchQueue.global(qos: .utility).async { [stopRequested = self.stopRequested] in
                let result = stopRequested.wait(timeout: .now() + 10)
                continuation.resume(returning: result == .success)
            }
        }
        if !completed {
            throw CLIError(code: 5, message: "timed out waiting for first screenshot frame")
        }
        if !didAppendFrame() {
            throw CLIError(code: 5, message: "screenshot capture stopped before writing a PNG")
        }
    }

    private func frameCounts() -> (Int, Int, Int) {
        lock.lock()
        defer { lock.unlock() }
        return (framesSeen, framesAppended, framesDropped)
    }

    private func didAppendFrame() -> Bool {
        lock.lock()
        let didAppendFrame = framesAppended > 0
        lock.unlock()
        return didAppendFrame
    }

    private func waitForFirstRecordingFrame() async throws {
        let completed = await withCheckedContinuation {
            (continuation: CheckedContinuation<Bool, Never>) in
            DispatchQueue.global(qos: .utility).async { [firstRecordingFrameResult] in
                continuation.resume(
                    returning: firstRecordingFrameResult.wait(timeout: .now() + 10) == .success)
            }
        }
        if !completed {
            throw CLIError(code: 5, message: "timed out waiting for first recording frame")
        }
        if let pipelineError = currentPipelineError() {
            throw CLIError(
                code: 5,
                message: "capture pipeline failed before first recording frame: \(pipelineError.localizedDescription)")
        }
        if !didAppendFrame() {
            throw CLIError(code: 5, message: "capture stopped before appending the first recording frame")
        }
    }

    private func currentPipelineError() -> Error? {
        lock.lock()
        let current = pipelineError
        lock.unlock()
        return current
    }

    private func finalize() async throws {
        if let stream {
            try? await stream.stopCapture()
        }
        // After stopCapture, drain any frame callbacks already in flight by acquiring + releasing
        // the lock once. The frame queue is serial so by the time we hold the lock there's no
        // append pending behind us.
        lock.lock()
        let writer = self.writer
        let videoInput = self.videoInput
        // Null out so any late frame callback after we release the lock is a no-op.
        self.writer = nil
        self.videoInput = nil
        self.pixelBufferAdaptor = nil
        lock.unlock()

        guard let writer, let videoInput else {
            if args.mode == .recording {
                throw CLIError(code: 5, message: "missing recording writer at finalization")
            }
            return
        }
        videoInput.markAsFinished()
        await writer.finishWriting()
        if writer.status != .completed {
            throw CLIError(
                code: 5,
                message:
                    "AVAssetWriter finalize failed: \(writer.error?.localizedDescription ?? "unknown")"
            )
        }
    }
}

func validateWindowCrop(_ crop: CaptureRegion, windowSize: CGSize) throws -> CaptureRegion {
    guard crop.width > 0, crop.height > 0, windowSize.width > 0, windowSize.height > 0,
        windowSize.width.isFinite, windowSize.height.isFinite,
        windowSize.width <= CGFloat(Int.max), windowSize.height <= CGFloat(Int.max)
    else { throw CLIError(code: 2, message: "window crop and window must have positive finite dimensions") }
    let (right, rightOverflow) = crop.x.addingReportingOverflow(crop.width)
    let (bottom, bottomOverflow) = crop.y.addingReportingOverflow(crop.height)
    guard !rightOverflow, !bottomOverflow else {
        throw CLIError(code: 2, message: "window crop coordinate arithmetic overflowed")
    }
    let windowWidth = Int(windowSize.width)
    let windowHeight = Int(windowSize.height)
    let overflow = max(
        max(max(-min(CGFloat(crop.x), 0), -min(CGFloat(crop.y), 0)),
            max(CGFloat(right) - CGFloat(windowWidth), 0)),
        max(CGFloat(bottom) - CGFloat(windowHeight), 0)
    )
    if overflow > 1 {
        throw CLIError(
            code: 2,
            message: "window crop \(crop.x),\(crop.y) \(crop.width)x\(crop.height) is not fully inside " +
                "window 0,0 \(Int(windowSize.width))x\(Int(windowSize.height)); overflow=\(overflow)px"
        )
    }
    let left = max(0, crop.x)
    let top = max(0, crop.y)
    let clippedRight = min(windowWidth, right)
    let clippedBottom = min(windowHeight, bottom)
    guard clippedRight > left, clippedBottom > top else {
        throw CLIError(code: 2, message: "window crop has an empty intersection with the selected window")
    }
    return CaptureRegion(x: left, y: top, width: clippedRight - left, height: clippedBottom - top)
}

// SCStreamOutput needs an NSObject conforming class. Hand the buffer off synchronously so the
// frame queue manages CMSampleBuffer lifetime correctly.
private final class FrameOutput: NSObject, SCStreamOutput {
    private let handler: (CMSampleBuffer) -> Void

    init(handler: @escaping (CMSampleBuffer) -> Void) {
        self.handler = handler
    }

    func stream(
        _ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer,
        of type: SCStreamOutputType
    ) {
        guard type == .screen else { return }
        handler(sampleBuffer)
    }
}

// Bridges SCStream-level events back to the recorder. SCStream.delegate is a weak reference,
// so the recorder retains an instance for the stream's lifetime via `streamDelegate`.
//
// `didStopWithError` fires when ScreenCaptureKit stops unexpectedly — e.g. the target window
// closes, display configuration changes, source becomes invalid. Without propagating this back
// to the recorder, `run()` would complete with exit code 0 after the SIGTERM/stdin shutdown
// path, and the JVM side would treat a mid-recording failure as a successful capture. We
// stash the error on the recorder (so `finalize()` surfaces exit 5) AND trigger graceful
// shutdown so the helper exits promptly rather than waiting for the JVM-side stop.
final class StreamLogger: NSObject, SCStreamDelegate {
    weak var recorder: Recorder?

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        FileHandle.standardError.write(
            Data("spectre-screencapture: SCStream stopped with error: \(error)\n".utf8))
        recorder?.recordPipelineError(error)
    }

    @available(macOS 14.0, *)
    func outputVideoEffectDidStart(for stream: SCStream) {
        FileHandle.standardError.write(
            Data("spectre-screencapture: outputVideoEffectDidStart\n".utf8))
    }
}

// Single-shot atomic flag so a CheckedContinuation can be resumed by exactly one of
// (stdin closes, stdin sees `q`).
final class AtomicFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    func set() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if value { return false }
        value = true
        return true
    }
}
