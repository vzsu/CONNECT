package dev.connect.app

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import dev.connect.platform.android.service.ConnectService
import dev.connect.platform.android.service.ServicePrefs
import dev.connect.ui.android.ConnectApp

/**
 * The launcher activity. Starts the service (unless the user turned CONNECT off in Settings — then the UI offers
 * Start) and shows the screens, which reach the daemon only through the loopback API.
 */
class MainActivity : ComponentActivity() {
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val actions = AndroidPlatformActions(this)
        if (ServicePrefs(this).enabled) ConnectService.start(this, "app")
        askForNotificationsOnce()
        val home = ConnectService.home(applicationContext).toPath()
        setContent { ConnectApp(home = { home }, platform = actions) }
    }

    /**
     * Android 13+: the service notification and the pairing/incoming-file alerts need POST_NOTIFICATIONS. Asked once,
     * on first launch; refusing it is respected (the service still runs, its notification is just hidden).
     */
    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        val p = getSharedPreferences("connect.app", Context.MODE_PRIVATE)
        if (p.getBoolean("askedNotifications", false)) return
        p.edit { putBoolean("askedNotifications", true) }
        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
