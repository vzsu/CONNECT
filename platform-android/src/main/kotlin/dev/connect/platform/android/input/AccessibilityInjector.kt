package dev.connect.platform.android.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import dev.connect.core.input.ConnectKey
import dev.connect.core.input.InputInjector

/**
 * [InputInjector] over [ControlService]. A no-op while the service is off, so the input plugin can always hold one.
 *
 * Mapping (app-shell.md "Controls → a phone"): left button down…up is a tap, or a drag if the pointer moved while
 * held; right click is Back; the wheel is a short swipe under the pointer; Esc = Back, Win/Home = Home, Tab+Alt =
 * Recents; typed text and Backspace edit the focused field; Enter is the IME action.
 */
class AccessibilityInjector : InputInjector {
    private var downAt: Pair<Float, Float>? = null
    private var downTime = 0L
    private var alt = false

    private val svc get() = ControlService.current

    override val ready: Boolean get() = ControlService.current != null

    /** PC mice report device-independent px; a phone screen is ~2–3× denser, so scale up to feel the same. */
    private fun gain(s: ControlService) = (s.resources.displayMetrics.density / PC_DENSITY).coerceAtLeast(1f)

    override fun move(dx: Float, dy: Float) {
        val s = svc ?: return
        val g = gain(s)
        s.cursor?.moveBy(dx * g, dy * g)
    }

    override fun button(button: Int, down: Boolean) {
        val s = svc ?: return
        when {
            button == InputInjector.RIGHT && down -> s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            button == InputInjector.LEFT -> s.cursor?.let { c -> if (down) press(c.x, c.y) else release(s, c.x, c.y) }
        }
    }

    private fun press(x: Float, y: Float) {
        downAt = x to y
        downTime = System.nanoTime()
    }

    private fun release(s: ControlService, x: Float, y: Float) {
        val from = downAt ?: return
        downAt = null
        val held = ((System.nanoTime() - downTime) / NANOS_PER_MILLI).coerceIn(TAP_MILLIS, MAX_DRAG_MILLIS)
        stroke(s, Stroke(from.first, from.second, x, y), held)
    }

    override fun scroll(dx: Float, dy: Float) {
        val s = svc ?: return
        val c = s.cursor ?: return
        val step = SCROLL_DP * s.resources.displayMetrics.density
        // Content down (positive dy) means the finger travels up.
        stroke(s, Stroke(c.x, c.y, c.x - dx * step, c.y - dy * step), SCROLL_MILLIS)
    }

    override fun key(code: Int, down: Boolean) {
        val s = svc ?: return
        if (code == ConnectKey.LEFT_ALT) alt = down
        if (down) press(s, code)
    }

    private fun press(s: ControlService, code: Int) {
        when (code) {
            ConnectKey.ESCAPE -> s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            ConnectKey.LEFT_META, ConnectKey.HOME -> s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            ConnectKey.TAB -> if (alt) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            ConnectKey.BACKSPACE -> FocusedField.edit(s) { it.dropLast(1) }
            ConnectKey.ENTER -> FocusedField.enter(s)
            ConnectKey.SPACE -> FocusedField.edit(s) { "$it " }
        }
    }

    override fun text(s: String) {
        val svc = svc ?: return
        FocusedField.edit(svc) { it + s }
    }

    private data class Stroke(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    private fun stroke(s: ControlService, k: Stroke, millis: Long) {
        val m = s.resources.displayMetrics
        val path = Path().apply {
            moveTo(k.x0.coerceIn(0f, m.widthPixels - 1f), k.y0.coerceIn(0f, m.heightPixels - 1f))
            lineTo(k.x1.coerceIn(0f, m.widthPixels - 1f), k.y1.coerceIn(0f, m.heightPixels - 1f))
        }
        s.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, millis)).build(), null, null)
    }

    private companion object {
        const val PC_DENSITY = 1.25f
        const val TAP_MILLIS = 40L
        const val MAX_DRAG_MILLIS = 1_500L
        const val SCROLL_MILLIS = 120L
        const val SCROLL_DP = 60f
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** The focused input field, edited through the accessibility tree. */
internal object FocusedField {
    /** Rewrites the focused editable field: no key events exist without root or Shizuku, so text is set, not typed. */
    fun edit(s: ControlService, change: (String) -> String) {
        val node = s.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        if (!node.isEditable) return
        // A field showing only its hint reports the hint as text; treat it as empty.
        val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, change(current)) }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun enter(s: ControlService) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val node = s.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }
}
