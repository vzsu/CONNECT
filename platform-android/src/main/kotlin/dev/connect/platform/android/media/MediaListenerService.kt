package dev.connect.platform.android.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Exists so Android lets CONNECT see media sessions: `MediaSessionManager.getActiveSessions` only answers an app whose
 * notification listener the user has enabled (notifications-media-calls.md §2 — "grant them together"). It mirrors no
 * notifications; that is the `notif` plugin's job, later, behind its own capability.
 */
class MediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        _connected.value = true
    }

    override fun onListenerDisconnected() {
        _connected.value = false
    }

    companion object {
        private val _connected = MutableStateFlow(false)

        /** The system bound (or unbound) us: notification access was granted (or withdrawn). */
        val connected: StateFlow<Boolean> = _connected

        fun component(context: Context) = ComponentName(context, MediaListenerService::class.java)

        /** The settings screen where the user turns notification access on — this app's own row where Android has one. */
        fun settingsIntent(context: Context): Intent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(context).flattenToString())
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
    }
}
