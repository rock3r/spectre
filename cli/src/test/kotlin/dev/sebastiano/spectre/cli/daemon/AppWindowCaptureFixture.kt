@file:JvmName("AppWindowCaptureFixture")

package dev.sebastiano.spectre.cli.daemon

import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal const val CAPTURE_FIXTURE_READY: String = "CAPTURE_FIXTURE_READY"
internal const val SHARED_TITLE: String = "Spectre same title"
internal const val COVER_TITLE: String = "Spectre cover"

/**
 * Two windows with one title, told apart by colour, and a blue window that covers the red one.
 *
 * Runs in its own process, because an app session is opened on a process.
 */
fun main() {
    SwingUtilities.invokeAndWait {
        show(SHARED_TITLE, Color.RED, x = 100, y = 100, width = 300, height = 200)
        show(SHARED_TITLE, Color.GREEN, x = 500, y = 100, width = 300, height = 200)
        show(COVER_TITLE, Color.BLUE, x = 60, y = 60, width = 380, height = 280)
    }
    println(CAPTURE_FIXTURE_READY)
    Thread.sleep(Long.MAX_VALUE)
}

private fun show(title: String, color: Color, x: Int, y: Int, width: Int, height: Int) {
    val panel =
        object : JPanel() {
            override fun paintComponent(graphics: Graphics) {
                graphics.color = color
                graphics.fillRect(0, 0, this.width, this.height)
            }
        }
    panel.preferredSize = Dimension(width, height)
    JFrame(title).apply {
        contentPane = panel
        pack()
        setLocation(x, y)
        isVisible = true
        toFront()
    }
}
