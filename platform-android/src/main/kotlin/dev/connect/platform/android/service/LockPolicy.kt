package dev.connect.platform.android.service

/**
 * foreground-service.md "The locks — all three are required", as a pure function so it is tested on the JVM:
 *
 * - MulticastLock: held by discovery for as long as discovery runs (see NsdDiscovery) — not decided here.
 * - Wi-Fi LOW_LATENCY lock: only while at least one peer is connected. It is the main battery cost (NFR-8), and it is
 *   what makes the latency targets reachable at all, so it follows the session, not the app.
 * - Partial wake lock: only while bytes are moving or input is being injected; released immediately after.
 * - The `dataSync` foreground-service type is added only while a transfer runs (Android 15 caps `dataSync` at 6 h a
 *   day; the always-on part of the service is `connectedDevice`).
 */
data class LockPlan(val wifiLowLatency: Boolean, val wakeLock: Boolean, val dataSyncType: Boolean)

object LockPolicy {
    fun plan(connectedPeers: Int, activeTransfers: Int, injecting: Boolean = false, paused: Boolean = false): LockPlan {
        if (paused) return LockPlan(wifiLowLatency = false, wakeLock = false, dataSyncType = false)
        val moving = activeTransfers > 0
        return LockPlan(wifiLowLatency = connectedPeers > 0, wakeLock = moving || injecting, dataSyncType = moving)
    }
}
