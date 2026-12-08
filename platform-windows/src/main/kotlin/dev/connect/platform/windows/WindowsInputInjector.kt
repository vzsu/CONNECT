package dev.connect.platform.windows

import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import dev.connect.core.input.ConnectKey
import dev.connect.core.input.InputInjector
import dev.connect.core.input.InputInjectorProvider

class WindowsInputInjectorProvider : InputInjectorProvider {
    override fun available() = System.getProperty("os.name").startsWith("Windows")
    override fun create(): InputInjector = WindowsInputInjector()
}

/**
 * SendInput (input-edge-crossing.md "Windows (target)"). Unelevated by design: input to elevated windows, UAC and the
 * lock screen is dropped by Windows (UIPI) — documented in daemon-and-shell.md, not worked around.
 * Moves keep their sub-pixel remainder, so slow, fine finger motion is not rounded away.
 */
class WindowsInputInjector : InputInjector {
    private val one = WinUser.INPUT().toArray(1).map { it as WinUser.INPUT }.toTypedArray()
    private val size = one[0].size()
    private var restX = 0f
    private var restY = 0f
    private var wheelRestY = 0f
    private var wheelRestX = 0f

    override fun move(dx: Float, dy: Float) {
        val fx = dx + restX
        val fy = dy + restY
        val ix = fx.toInt()
        val iy = fy.toInt()
        restX = fx - ix
        restY = fy - iy
        if (ix != 0 || iy != 0) mouse(MOUSEEVENTF_MOVE, ix, iy, 0)
    }

    override fun button(button: Int, down: Boolean) {
        val flag = when (button) {
            InputInjector.RIGHT -> if (down) RIGHTDOWN else RIGHTUP
            InputInjector.MIDDLE -> if (down) MIDDLEDOWN else MIDDLEUP
            else -> if (down) LEFTDOWN else LEFTUP
        }
        mouse(flag, 0, 0, 0)
    }

    override fun scroll(dx: Float, dy: Float) {
        // dy > 0 = content down = wheel toward the user = negative WHEEL_DELTA.
        val y = -dy * WHEEL_DELTA + wheelRestY
        val x = dx * WHEEL_DELTA + wheelRestX
        val iy = y.toInt()
        val ix = x.toInt()
        wheelRestY = y - iy
        wheelRestX = x - ix
        if (iy != 0) mouse(WHEEL, 0, 0, iy)
        if (ix != 0) mouse(HWHEEL, 0, 0, ix)
    }

    override fun key(code: Int, down: Boolean) {
        val vk = vkOf(code) ?: return
        keyboard(vk, 0, if (down) 0 else KEYEVENTF_KEYUP)
    }

    override fun text(s: String) {
        s.forEach { c ->
            if (c == '\n') { key(ConnectKey.ENTER, true); key(ConnectKey.ENTER, false); return@forEach }
            keyboard(0, c.code, KEYEVENTF_UNICODE)
            keyboard(0, c.code, KEYEVENTF_UNICODE or KEYEVENTF_KEYUP)
        }
    }

    private fun mouse(flags: Int, dx: Int, dy: Int, data: Int) {
        val i = one[0]
        i.type = WinDef.DWORD(WinUser.INPUT.INPUT_MOUSE.toLong())
        i.input.setType("mi")
        i.input.mi.dx = WinDef.LONG(dx.toLong())
        i.input.mi.dy = WinDef.LONG(dy.toLong())
        i.input.mi.mouseData = WinDef.DWORD(data.toLong() and MASK32)
        i.input.mi.dwFlags = WinDef.DWORD(flags.toLong())
        i.input.mi.time = WinDef.DWORD(0)
        i.input.mi.dwExtraInfo = BaseTSD.ULONG_PTR(0)
        User32.INSTANCE.SendInput(WinDef.DWORD(1), one, size)
    }

    private fun keyboard(vk: Int, scan: Int, flags: Int) {
        val i = one[0]
        i.type = WinDef.DWORD(WinUser.INPUT.INPUT_KEYBOARD.toLong())
        i.input.setType("ki")
        i.input.ki.wVk = WinDef.WORD(vk.toLong())
        i.input.ki.wScan = WinDef.WORD(scan.toLong())
        i.input.ki.dwFlags = WinDef.DWORD(flags.toLong())
        i.input.ki.time = WinDef.DWORD(0)
        i.input.ki.dwExtraInfo = BaseTSD.ULONG_PTR(0)
        User32.INSTANCE.SendInput(WinDef.DWORD(1), one, size)
    }

    companion object {
        private const val MOUSEEVENTF_MOVE = 0x0001
        private const val LEFTDOWN = 0x0002
        private const val LEFTUP = 0x0004
        private const val RIGHTDOWN = 0x0008
        private const val RIGHTUP = 0x0010
        private const val MIDDLEDOWN = 0x0020
        private const val MIDDLEUP = 0x0040
        private const val WHEEL = 0x0800
        private const val HWHEEL = 0x1000
        private const val WHEEL_DELTA = 120f
        private const val KEYEVENTF_KEYUP = 0x0002
        private const val KEYEVENTF_UNICODE = 0x0004
        private const val MASK32 = 0xFFFF_FFFFL

        private val special = mapOf(
            ConnectKey.ENTER to 0x0D, ConnectKey.ESCAPE to 0x1B, ConnectKey.BACKSPACE to 0x08, ConnectKey.TAB to 0x09,
            ConnectKey.SPACE to 0x20, ConnectKey.DELETE to 0x2E, ConnectKey.RIGHT to 0x27, ConnectKey.LEFT to 0x25,
            ConnectKey.DOWN to 0x28, ConnectKey.UP to 0x26, ConnectKey.HOME to 0x24, ConnectKey.END to 0x23,
            ConnectKey.PAGE_UP to 0x21, ConnectKey.PAGE_DOWN to 0x22, ConnectKey.LEFT_CTRL to 0xA2,
            ConnectKey.LEFT_SHIFT to 0xA0, ConnectKey.LEFT_ALT to 0xA4, ConnectKey.LEFT_META to 0x5B,
        )
        private const val LETTERS = 26
        private const val FKEYS = 12
        private const val VK_A = 0x41
        private const val VK_F1 = 0x70

        /** HID usage → Windows virtual key; the one table this platform owns (N tables, not N²). */
        fun vkOf(code: Int): Int? = special[code] ?: when (code) {
            in ConnectKey.A until ConnectKey.A + LETTERS -> VK_A + (code - ConnectKey.A)
            in ConnectKey.F1 until ConnectKey.F1 + FKEYS -> VK_F1 + (code - ConnectKey.F1)
            else -> null
        }
    }
}
