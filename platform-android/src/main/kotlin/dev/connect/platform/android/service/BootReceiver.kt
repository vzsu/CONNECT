package dev.connect.platform.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restart after a reboot or an app update (foreground-service.md "Restart and boot"). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = ServicePrefs(context)
        if (prefs.enabled && prefs.startOnBoot) ConnectService.start(context, reason = intent.action ?: "boot")
        Watchdog.schedule(context)
    }
}
