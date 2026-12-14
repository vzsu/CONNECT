package dev.connect.ui.desktop.control

import java.awt.AWTEvent
import java.awt.Cursor
import java.awt.Point
import java.awt.Robot
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage

/** What the capture produces, in order. Motion is relative, in px. */
internal sealed interface PadEvent {
    data class Move(val dx: Float, val dy: Float) : PadEvent
    data class Scroll(val dx: Float, val dy: Float) : PadEvent
    data class Button(val button: Int, val down: Boolean) : PadEvent
    data class Key(val hid: Int, val down: Boolean) : PadEvent
    data class Text(val text: String) : PadEvent
}

/**
 * Pointer lock for a plain AWT window: while captured the cursor is hidden and pinned to the window's centre with
 * [Robot]; every move is reported as its offset from the centre, so the pointer never hits a screen edge. One
 * process-wide AWT listener sees mouse and keys wherever Compose routes them. Ctrl+Esc, or the window losing
 * focus, releases.
 */
internal class PointerCapture(private val window: Window, private val emit: (PadEvent) -> Unit, private val onRelease: () -> Unit) {
    private val robot = Robot()
    private val blank = Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(), "none")
    private val swallowed = HashSet<Int>()
    private val sentDown = HashSet<Int>()
    private var center = Point()
    var active = false
        private set

    private val listener = AWTEventListener { e ->
        if (!active) return@AWTEventListener
        when (e) {
            is MouseWheelEvent -> emit(PadEvent.Scroll(0f, e.preciseWheelRotation.toFloat()))
            is MouseEvent -> mouse(e)
            is KeyEvent -> key(e)
        }
    }

    fun start() {
        if (active) return
        val b = window.bounds
        center = Point(b.x + b.width / 2, b.y + b.height / 2)
        window.cursor = blank
        robot.mouseMove(center.x, center.y)
        active = true
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, MASK)
    }

    fun stop() {
        if (!active) return
        active = false
        Toolkit.getDefaultToolkit().removeAWTEventListener(listener)
        window.cursor = Cursor.getDefaultCursor()
        sentDown.toList().forEach { emit(PadEvent.Key(it, false)) } // nothing stays held on the target
        sentDown.clear()
        swallowed.clear()
        onRelease()
    }

    private fun mouse(e: MouseEvent) {
        when (e.id) {
            MouseEvent.MOUSE_MOVED, MouseEvent.MOUSE_DRAGGED -> {
                val dx = e.xOnScreen - center.x
                val dy = e.yOnScreen - center.y
                if (dx != 0 || dy != 0) { emit(PadEvent.Move(dx.toFloat(), dy.toFloat())); robot.mouseMove(center.x, center.y) }
            }
            MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED -> button(e)?.let { emit(PadEvent.Button(it, e.id == MouseEvent.MOUSE_PRESSED)) }
        }
        e.consume()
    }

    private fun button(e: MouseEvent): Int? = when (e.button) {
        MouseEvent.BUTTON1 -> LEFT
        MouseEvent.BUTTON3 -> RIGHT
        MouseEvent.BUTTON2 -> MIDDLE
        else -> null
    }

    private fun key(e: KeyEvent) {
        e.consume()
        if (e.id == KeyEvent.KEY_PRESSED && e.keyCode == KeyEvent.VK_ESCAPE && e.isControlDown) { stop(); return }
        when (e.id) {
            KeyEvent.KEY_TYPED -> if (e.keyChar >= ' ' && e.keyChar != '\u007f' && (e.modifiersEx and CHORD) == 0) emit(PadEvent.Text(e.keyChar.toString()))
            KeyEvent.KEY_PRESSED -> if (PcKeys.typesText(e)) swallowed += e.keyCode else press(e.keyCode, true)
            KeyEvent.KEY_RELEASED -> if (!swallowed.remove(e.keyCode)) press(e.keyCode, false)
        }
    }

    private fun press(vk: Int, down: Boolean) {
        val hid = PcKeys.hid(vk) ?: return
        if (down) sentDown += hid else sentDown -= hid
        emit(PadEvent.Key(hid, down))
    }

    private companion object {
        const val LEFT = 0
        const val RIGHT = 1
        const val MIDDLE = 2
        const val MASK = AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK or AWTEvent.KEY_EVENT_MASK
        const val CHORD = InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.META_DOWN_MASK
    }
}
