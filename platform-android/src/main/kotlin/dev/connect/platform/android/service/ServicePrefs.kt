package dev.connect.platform.android.service

import android.content.Context
import androidx.core.content.edit

/** The few switches the service itself needs before the daemon (and its config) is up. */
class ServicePrefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("connect.service", Context.MODE_PRIVATE)
    var startOnBoot: Boolean
        get() = p.getBoolean("startOnBoot", true)
        set(v) = p.edit { putBoolean("startOnBoot", v) }
    /** "Pause" in the notification: not discoverable, no sessions, no locks — survives a restart. */
    var paused: Boolean
        get() = p.getBoolean("paused", false)
        set(v) = p.edit { putBoolean("paused", v) }
    /** The user turned CONNECT off entirely (Settings → Stop): neither boot nor the watchdog brings it back. */
    var enabled: Boolean
        get() = p.getBoolean("enabled", true)
        set(v) = p.edit { putBoolean("enabled", v) }
    var oemGuideDone: Boolean
        get() = p.getBoolean("oemGuideDone", false)
        set(v) = p.edit { putBoolean("oemGuideDone", v) }
    var oemChecked: Set<Int>
        get() = p.getStringSet("oemChecked", emptySet())!!.mapNotNull { it.toIntOrNull() }.toSet()
        set(v) = p.edit { putStringSet("oemChecked", v.map { it.toString() }.toSet()) }
}
