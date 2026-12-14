package dev.connect.ui.desktop.island

import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.awt.Window

/**
 * The Win32 half of island-window.md: no activation (`WS_EX_NOACTIVATE`), click-through when idle
 * (`WS_EX_TRANSPARENT`, toggled), no taskbar button (`WS_EX_TOOLWINDOW`), and staying on top. Every call is a
 * no-op off Windows, so the Island still runs (without these guarantees) elsewhere.
 */
internal class Win32Island(window: Window) {
    private val hwnd: WinDef.HWND? = if (isWindows) WinDef.HWND(Native.getComponentPointer(window)) else null
    private var clickThrough: Boolean? = null

    /** Once, after the window is shown. */
    fun applyBaseStyle() {
        val h = hwnd ?: return
        val style = User32.INSTANCE.GetWindowLong(h, WinUser.GWL_EXSTYLE)
        User32.INSTANCE.SetWindowLong(h, WinUser.GWL_EXSTYLE, style or WS_EX_NOACTIVATE or WS_EX_TOOLWINDOW)
    }

    /** True: mouse events fall through to whatever is behind the Island. Only touches the window on a change. */
    fun setClickThrough(on: Boolean) {
        val h = hwnd ?: return
        if (clickThrough == on) return
        clickThrough = on
        val style = User32.INSTANCE.GetWindowLong(h, WinUser.GWL_EXSTYLE)
        val next = if (on) style or WS_EX_TRANSPARENT else style and WS_EX_TRANSPARENT.inv()
        User32.INSTANCE.SetWindowLong(h, WinUser.GWL_EXSTYLE, next)
    }

    /**
     * Owner decision 2026-12-08: the Island stays on top of everything, full-screen apps included. Raised only when a
     * window above it in the z-order actually overlaps it, at most once per call (≈1 s), so two topmost apps never
     * flicker over each other on an untouched screen. Returns true when it raised.
     */
    fun keepOnTop(): Boolean {
        val h = hwnd?.takeIf(::coveredAt) ?: return false
        User32.INSTANCE.SetWindowPos(h, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOACTIVATE or SWP_NOOWNERZORDER)
        return true
    }

    private fun coveredAt(h: WinDef.HWND): Boolean {
        val mine = WinDef.RECT().also { User32.INSTANCE.GetWindowRect(h, it) }
        var w = User32.INSTANCE.GetWindow(h, WinDef.DWORD(GW_HWNDPREV.toLong()))
        var steps = 0
        while (w != null && steps++ < MAX_ABOVE) {
            if (User32.INSTANCE.IsWindowVisible(w)) {
                val r = WinDef.RECT().also { User32.INSTANCE.GetWindowRect(w, it) }
                val overlaps = r.left < mine.right && r.right > mine.left && r.top < mine.bottom && r.bottom > mine.top
                if (overlaps) return true
            }
            w = User32.INSTANCE.GetWindow(w, WinDef.DWORD(GW_HWNDPREV.toLong()))
        }
        return false
    }

    /** The extended style as the OS reports it, for the startup log (proves NOACTIVATE actually landed). */
    fun exStyle(): Int? = hwnd?.let { User32.INSTANCE.GetWindowLong(it, WinUser.GWL_EXSTYLE) }

    companion object {
        const val WS_EX_TRANSPARENT = 0x00000020
        const val WS_EX_TOOLWINDOW = 0x00000080
        const val WS_EX_NOACTIVATE = 0x08000000
        private const val GW_HWNDPREV = 3
        private const val MAX_ABOVE = 64
        private const val SWP_NOSIZE = 0x0001
        private const val SWP_NOMOVE = 0x0002
        private const val SWP_NOACTIVATE = 0x0010
        private const val SWP_NOOWNERZORDER = 0x0200
        private val HWND_TOPMOST = WinDef.HWND(com.sun.jna.Pointer.createConstant(-1))

        private val isWindows = System.getProperty("os.name").lowercase().contains("win")
    }
}
