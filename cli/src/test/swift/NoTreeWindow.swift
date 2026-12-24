// A red window of an app that offers no accessibility windows, for AppWindowCaptureLiveTest.
import AppKit

final class NoTreeApplication: NSApplication {
    override func accessibilityWindows() -> [Any]? { [] }
    override func accessibilityChildren() -> [Any]? { [] }
    override func accessibilityMainWindow() -> Any? { nil }
    override func accessibilityFocusedWindow() -> Any? { nil }
}

let app = NoTreeApplication.shared
app.setActivationPolicy(.regular)
let window = NSWindow(
    contentRect: NSRect(x: 200, y: 300, width: 400, height: 300), styleMask: [.titled],
    backing: .buffered, defer: false)
window.title = "Spectre no tree"
let view = NSView(frame: NSRect(x: 0, y: 0, width: 400, height: 300))
view.wantsLayer = true
view.layer?.backgroundColor = NSColor(srgbRed: 1, green: 0, blue: 0, alpha: 1).cgColor
window.contentView = view
window.makeKeyAndOrderFront(nil)
print("CAPTURE_FIXTURE_READY")
fflush(stdout)
app.run()
