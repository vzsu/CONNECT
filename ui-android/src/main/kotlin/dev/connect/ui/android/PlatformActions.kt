package dev.connect.ui.android

import kotlinx.coroutines.flow.StateFlow

/**
 * What the screens need from the app shell that is not part of the daemon's API: the service lifecycle, the system
 * pickers, battery settings. Implemented by :android-app (which may use :platform-android); ui-android itself never
 * reaches past the local API.
 */
interface PlatformActions {
    val service: StateFlow<ServiceStatus>
    val destination: StateFlow<DestinationInfo>
    val battery: StateFlow<BatteryInfo>
    val reducedMotion: Boolean

    fun startService()
    fun pauseService()
    fun resumeService()
    fun stopService()

    /** System document picker, then hand the files to the service with their read grants. */
    fun pickFilesAndSend(deviceId: String)
    /** ACTION_OPEN_DOCUMENT_TREE; the result updates [destination]. */
    fun pickDestination()
    fun requestBatteryExemption()
    fun openOemSettings()
    fun setOemStepDone(index: Int, done: Boolean)
    fun setStartOnBoot(on: Boolean)
    /** Android's notification-access screen for CONNECT's listener — needed to see what's playing on this phone. */
    fun openNotificationAccess() {}
    /** Re-read battery and destination state (call on resume — the user may have changed settings). */
    fun refresh()

    /** Files (app-shell.md): a square thumbnail of a transfer's [location], or null. Called off the UI thread. */
    suspend fun thumbnail(location: String, px: Int): androidx.compose.ui.graphics.ImageBitmap? = null

    /** Open a received or sent file in the app the system picks. */
    fun open(location: String) {}

    /** A photo for the viewer: about [px] on its long side, aspect kept. Defaults to the tile decoder. */
    suspend fun image(location: String, px: Int): androidx.compose.ui.graphics.ImageBitmap? = thumbnail(location, px)

    /** True while this phone's CONNECT control (Accessibility) service is on: paired devices can then drive it. */
    fun controlReady(): Boolean = false

    /** Opens the system screen where the owner turns CONNECT control on. */
    fun openControlSettings() {}
}

enum class ServiceStatus { STOPPED, STARTING, RUNNING, PAUSED, FAILED }

data class DestinationInfo(
    val description: String,
    val chosen: Boolean,
    val needsRepick: Boolean = false,
    val warning: String? = null,
)

data class BatteryInfo(
    val ignoringOptimizations: Boolean,
    val oemBrand: String? = null,
    val oemSteps: List<String> = emptyList(),
    val oemStepsDone: Set<Int> = emptySet(),
    val oemDeepLink: Boolean = false,
    val startOnBoot: Boolean = true,
)
