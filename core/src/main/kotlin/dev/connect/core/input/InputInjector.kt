package dev.connect.core.input

/**
 * Turns remote input into local input on the target device (input-edge-crossing.md, app-shell.md "Controls").
 * One implementation per platform: SendInput on Windows (platform-windows), Shizuku/Accessibility on Android.
 * Calls arrive on the input plugin's single dispatcher, in order; implementations must return in well under 1 ms.
 */
interface InputInjector {
    /** Relative pointer motion in device-independent units (≈ px at 100 % scaling). */
    fun move(dx: Float, dy: Float)
    fun button(button: Int, down: Boolean)
    /** Wheel steps; positive [dy] scrolls content down (finger moves up), positive [dx] right. */
    fun scroll(dx: Float, dy: Float)
    /** [code] is a [ConnectKey] (USB HID usage). */
    fun key(code: Int, down: Boolean)
    /** Unicode text from a soft keyboard, typed as characters (no layout mapping). */
    fun text(s: String)

    /** False while the platform can't apply input (Android: CONNECT control is off). The source is told. */
    val ready: Boolean get() = true

    companion object {
        const val LEFT = 0
        const val RIGHT = 1
        const val MIDDLE = 2
    }
}

/** The neutral keycode space (input-edge-crossing.md): USB HID keyboard usage IDs. Each platform maps at its edge. */
object ConnectKey {
    const val ENTER = 0x28
    const val ESCAPE = 0x29
    const val BACKSPACE = 0x2A
    const val TAB = 0x2B
    const val SPACE = 0x2C
    const val DELETE = 0x4C
    const val RIGHT = 0x4F
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52
    const val HOME = 0x4A
    const val END = 0x4D
    const val PAGE_UP = 0x4B
    const val PAGE_DOWN = 0x4E
    const val LEFT_CTRL = 0xE0
    const val LEFT_SHIFT = 0xE1
    const val LEFT_ALT = 0xE2
    const val LEFT_META = 0xE3
    const val F1 = 0x3A // F1..F12 are consecutive
    const val A = 0x04 // A..Z are consecutive
}

/** Found with [java.util.ServiceLoader], as secret stores are, so core and the daemon never compile against a platform. */
interface InputInjectorProvider {
    fun available(): Boolean
    fun create(): InputInjector

    companion object {
        fun best(): InputInjector? =
            java.util.ServiceLoader.load(InputInjectorProvider::class.java).firstOrNull { runCatching { it.available() }.getOrDefault(false) }?.create()
    }
}
