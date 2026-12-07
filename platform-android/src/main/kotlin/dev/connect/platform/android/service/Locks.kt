package dev.connect.platform.android.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import dev.connect.core.plugin.Logger

/** What the service actually holds right now (diagnostics, and what the tests assert). */
data class HeldLocks(val wifiLowLatency: Boolean = false, val wakeLock: Boolean = false)

/** Applies a [LockPlan]. Every acquire and release is logged — the acceptance criterion is "verified by log inspection". */
class Locks(context: Context, private val log: Logger, private val onChange: (HeldLocks) -> Unit = {}) {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Synchronized
    fun apply(plan: LockPlan) {
        if (plan.wifiLowLatency && wifiLock?.isHeld != true) {
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wifi?.createWifiLock(mode, "connect-wifi")?.apply { setReferenceCounted(false); acquire() }
            log.info("lock: WifiLock ${if (Build.VERSION.SDK_INT >= 29) "LOW_LATENCY" else "HIGH_PERF"} acquired")
        } else if (!plan.wifiLowLatency && wifiLock?.isHeld == true) {
            wifiLock?.release(); wifiLock = null
            log.info("lock: WifiLock released")
        }
        if (plan.wakeLock && wakeLock?.isHeld != true) {
            // Bounded even while held: a bug that forgets to release must not drain a battery overnight.
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "connect:transfer").apply { setReferenceCounted(false); acquire(MAX_WAKE_MS) }
            log.info("lock: partial WakeLock acquired")
        } else if (!plan.wakeLock && wakeLock?.isHeld == true) {
            wakeLock?.release(); wakeLock = null
            log.info("lock: partial WakeLock released")
        }
        onChange(HeldLocks(wifiLock?.isHeld == true, wakeLock?.isHeld == true))
    }

    fun releaseAll() = apply(LockPlan(wifiLowLatency = false, wakeLock = false, dataSyncType = false))

    private companion object { const val MAX_WAKE_MS = 30 * 60 * 1000L }
}
