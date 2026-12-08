package dev.connect.ui.desktop.control

import java.awt.event.KeyEvent

/**
 * AWT virtual keys → the neutral USB HID usages every target maps at its own edge (input-edge-crossing.md).
 * The UI may not depend on core, so the numbers are repeated here, as the phone's keyboard screen repeats them.
 */
internal object PcKeys {
    private const val HID_A = 0x04
    private const val HID_1 = 0x1E
    private const val HID_0 = 0x27
    private const val HID_F1 = 0x3A

    private val fixed = mapOf(
        KeyEvent.VK_ENTER to 0x28, KeyEvent.VK_ESCAPE to 0x29, KeyEvent.VK_BACK_SPACE to 0x2A, KeyEvent.VK_TAB to 0x2B,
        KeyEvent.VK_SPACE to 0x2C, KeyEvent.VK_DELETE to 0x4C, KeyEvent.VK_RIGHT to 0x4F, KeyEvent.VK_LEFT to 0x50,
        KeyEvent.VK_DOWN to 0x51, KeyEvent.VK_UP to 0x52, KeyEvent.VK_HOME to 0x4A, KeyEvent.VK_END to 0x4D,
        KeyEvent.VK_PAGE_UP to 0x4B, KeyEvent.VK_PAGE_DOWN to 0x4E, KeyEvent.VK_CONTROL to 0xE0, KeyEvent.VK_SHIFT to 0xE1,
        KeyEvent.VK_ALT to 0xE2, KeyEvent.VK_WINDOWS to 0xE3, KeyEvent.VK_META to 0xE3,
    )

    fun hid(vk: Int): Int? = fixed[vk] ?: when (vk) {
        in KeyEvent.VK_A..KeyEvent.VK_Z -> HID_A + (vk - KeyEvent.VK_A)
        in KeyEvent.VK_1..KeyEvent.VK_9 -> HID_1 + (vk - KeyEvent.VK_1)
        KeyEvent.VK_0 -> HID_0
        in KeyEvent.VK_F1..KeyEvent.VK_F12 -> HID_F1 + (vk - KeyEvent.VK_F1)
        else -> null
    }

    /** A key that produces a character on its own: sent as text (layout-correct), not as a key code. */
    fun typesText(e: KeyEvent): Boolean {
        val c = e.keyChar
        val chord = e.isControlDown || e.isAltDown || e.isMetaDown
        return !chord && c != KeyEvent.CHAR_UNDEFINED && c >= ' ' && c != '\u007f' && e.keyCode !in fixed
    }
}
