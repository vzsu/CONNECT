package dev.connect.ui.desktop.island

import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window

/**
 * The Win32 half of island-window.md: no activation (`WS_EX_NOACTIVATE`), click-through when idle
 * (`WS_EX_TRANSPARENT`, toggled), no taskbar button (`WS_EX_TOOLWINDOW`), and the fullscreen check. Every call is a
 * no-op off Windows, so the Island still runs (without these guarantees) elsewhere.
 */
internal class Win32Island(window: Window) {
    private val hwnd: WinDef.HWND? = if (isWindows) WinDef.HWND(Native.getComponentPointer(window)) else null
    private var clickThrough: Boolean? = null

    /** Once, after the window is shown. Topmost is set by the window itself and never re-asserted in a loop. */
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

    /** The extended style as the OS reports it, for the startup log (proves NOACTIVATE actually landed). */
    fun exStyle(): Int? = hwnd?.let { User32.INSTANCE.GetWindowLong(it, WinUser.GWL_EXSTYLE) }

    private interface Shell32Ext : StdCallLibrary {
        @Suppress("FunctionNaming", "ktlint:standard:function-naming") // the Win32 export, bound by name
        fun SHQueryUserNotificationState(state: IntByReference): Int
    }

    companion object {
        const val WS_EX_TRANSPARENT = 0x00000020
        const val WS_EX_TOOLWINDOW = 0x00000080
        const val WS_EX_NOACTIVATE = 0x08000000

        // QUERY_USER_NOTIFICATION_STATE: busy (fullscreen app), D3D fullscreen (games, video), presentation mode.
        private const val QUNS_BUSY = 2
        private const val QUNS_RUNNING_D3D_FULL_SCREEN = 3
        private const val QUNS_PRESENTATION_MODE = 4

        private val isWindows = System.getProperty("os.name").lowercase().contains("win")
        private val shell32: Shell32Ext? by lazy { if (isWindows) Native.load("shell32", Shell32Ext::class.java) else null }

        /** "Fullscreen app (game, video): hide entirely." */
        fun fullscreenAppRunning(): Boolean {
            val out = IntByReference()
            val ok = shell32?.SHQueryUserNotificationState(out) == 0
            return ok && out.value in setOf(QUNS_BUSY, QUNS_RUNNING_D3D_FULL_SCREEN, QUNS_PRESENTATION_MODE)
        }
    }
}
