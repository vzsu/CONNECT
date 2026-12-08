package dev.connect.platform.android.input

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * app-shell.md "Controls → a phone": the Accessibility route. Once the owner turns it on (Settings → Accessibility →
 * CONNECT), a paired device's mouse and keyboard drive this phone: an on-screen cursor, taps and drags as gestures,
 * Back/Home/Recents as global actions, text into the focused field. It reads no screen content and listens to no
 * events — it only acts when a paired, capability-checked device sends input. Shizuku can replace it later for
 * pixel-exact pointer events.
 */
class ControlService : AccessibilityService() {
    internal var cursor: CursorOverlay? = null
        private set

    override fun onServiceConnected() {
        cursor = CursorOverlay(this)
        current = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        current = null
        cursor?.remove()
        cursor = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object {
        /** The running service, or null while the owner has it off. */
        @Volatile var current: ControlService? = null
            private set
    }
}
