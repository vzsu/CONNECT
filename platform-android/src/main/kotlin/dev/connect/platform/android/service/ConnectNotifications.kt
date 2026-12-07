package dev.connect.platform.android.service

import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.connect.platform.android.R

/**
 * The one permanent notification, made useful rather than apologetic (foreground-service.md "The notification"):
 * who is connected, what is moving, Pause and Open. Low importance, silent. A second, high-importance channel carries
 * the moments that need the user now: an incoming pairing code to compare, a capability prompt.
 */
class ConnectNotifications(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    init {
        val sys = context.getSystemService(NotificationManager::class.java)
        sys.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Connection status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Which devices are connected and what is transferring"
                setShowBadge(false); enableVibration(false); setSound(null, null)
            },
        )
        sys.createNotificationChannel(
            NotificationChannel(CH_REQUESTS, "Requests", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Pairing codes to compare and permission questions from your devices"
            },
        )
    }

    data class Status(
        val connected: List<String> = emptyList(),
        val paused: Boolean = false,
        val starting: Boolean = false,
        val ringing: Boolean = false,
        val transferLabel: String? = null,
        val transferPercent: Int? = null,
        val error: String? = null,
    )

    fun status(s: Status): Notification {
        val text = when {
            s.error != null -> s.error
            s.starting -> "Starting…"
            s.paused -> "Paused — not discoverable"
            s.connected.isEmpty() -> "No devices connected · discoverable on this network"
            else -> "${s.connected.size} device${if (s.connected.size == 1) "" else "s"} connected · ${s.connected.joinToString(", ")}"
        }
        val b = NotificationCompat.Builder(context, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat_connect)
            .setContentTitle("CONNECT")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(text, s.transferLabel).joinToString("\n")))
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp())
        if (s.transferLabel != null) {
            b.setSubText(s.transferLabel)
            b.setProgress(100, s.transferPercent ?: 0, s.transferPercent == null)
        }
        if (s.ringing) b.addAction(0, "Stop ringing", service(ConnectService.ACTION_STOP_RING))
        if (s.paused) b.addAction(0, "Resume", service(ConnectService.ACTION_RESUME))
        else if (!s.starting) b.addAction(0, "Pause", service(ConnectService.ACTION_PAUSE))
        b.addAction(0, "Open", openApp())
        return b.build()
    }

    fun update(s: Status) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching { nm.notify(ID_STATUS, status(s)) }
    }

    /** Something the user must act on now — opens the app on tap. */
    fun request(key: String, title: String, text: String) {
        // Denied: the user sees the prompt next time they open CONNECT (the UI shows every pending request).
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching { nm.notify(key, ID_REQUEST, NotificationCompat.Builder(context, CH_REQUESTS)
            .setSmallIcon(R.drawable.ic_stat_connect)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()) }
    }

    fun clearRequest(key: String) = runCatching { nm.cancel(key, ID_REQUEST) }

    private fun openApp(): PendingIntent {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent()
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun service(action: String): PendingIntent = PendingIntent.getService(
        context, action.hashCode(), Intent(context, ConnectService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CH_STATUS = "connect.status"
        const val CH_REQUESTS = "connect.requests"
        const val ID_STATUS = 1
        const val ID_REQUEST = 2
    }
}
