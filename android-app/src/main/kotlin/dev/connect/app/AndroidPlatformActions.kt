package dev.connect.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.lifecycleScope
import dev.connect.platform.android.AndroidLogger
import dev.connect.platform.android.media.MediaListenerService
import dev.connect.platform.android.service.ConnectService
import dev.connect.platform.android.service.OemBatteryGuide
import dev.connect.platform.android.service.ServicePrefs
import dev.connect.platform.android.storage.DestinationStore
import dev.connect.ui.android.BatteryInfo
import dev.connect.ui.android.DestinationInfo
import dev.connect.ui.android.PlatformActions
import dev.connect.ui.android.ServiceStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [PlatformActions] for one activity: the system pickers, the service lifecycle and the battery settings. Must be
 * constructed in `onCreate` (activity-result launchers have to be registered before the activity is started).
 */
class AndroidPlatformActions(private val activity: ComponentActivity) : PlatformActions {
    private val app: Context = activity.applicationContext
    private val prefs = ServicePrefs(app)
    private val store = DestinationStore(app)
    private val scope = activity.lifecycleScope
    private val log = AndroidLogger()

    /** The device the open file picker is choosing for; survives process death while the picker is up. */
    private var pendingSendTo: String? = null

    override val service: StateFlow<ServiceStatus> =
        ConnectService.state.map(::status).stateIn(scope, SharingStarted.Eagerly, status(ConnectService.state.value))

    private val _destination = MutableStateFlow(DestinationInfo(description = "", chosen = store.tree != null))
    override val destination: StateFlow<DestinationInfo> = _destination

    private val _battery = MutableStateFlow(BatteryInfo(ignoringOptimizations = true, startOnBoot = prefs.startOnBoot))
    override val battery: StateFlow<BatteryInfo> = _battery

    /** "Remove animations" / animator scale 0 is Android's reduced-motion switch. */
    override val reducedMotion: Boolean =
        runCatching { Settings.Global.getFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)

    private val pickFiles = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val to = pendingSendTo
        pendingSendTo = null
        if (to == null || uris.isEmpty()) return@registerForActivityResult
        // A persisted read grant lets an interrupted transfer resume after a restart. The system caps persisted
        // grants per app and drops the least recently used, so these never pile up.
        uris.forEach { runCatching { app.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        ConnectService.send(activity, uris, to)
    }

    private val pickTree = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            // The probe writes, reads back and renames a scratch file: IO, and possibly a slow provider.
            val result = withContext(Dispatchers.IO) { runCatching { store.select(uri) } }
            result.onFailure { log.warn("destination pick failed: ${it.message}") }
            refreshDestination(justPicked = result.getOrNull()?.warning)
        }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) { Bundle().apply { putString(KEY_PENDING, pendingSendTo) } }
        pendingSendTo = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.getString(KEY_PENDING)
        scope.launch { store.needsRepick.collect { r -> _destination.update { it.copy(needsRepick = r) } } }
        refresh()
    }

    override fun startService() = ConnectService.start(activity, "user")
    override fun pauseService() { ConnectService.pause(activity) }
    override fun resumeService() { ConnectService.resume(activity) }
    override fun stopService() = ConnectService.stop(activity)

    override fun pickFilesAndSend(deviceId: String) {
        pendingSendTo = deviceId
        launch { pickFiles.launch(arrayOf("*/*")) }
    }

    override fun pickDestination() { launch { pickTree.launch(store.tree) } }

    override fun requestBatteryExemption() {
        if (!launch { activity.startActivity(OemBatteryGuide.batteryExemptionIntent(app)) }) {
            launch { activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    override fun openNotificationAccess() {
        if (!launch { activity.startActivity(MediaListenerService.settingsIntent(app)) }) {
            launch { activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
    }

    override fun controlReady() = dev.connect.platform.android.input.ControlService.current != null

    override fun openControlSettings() {
        launch { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    override fun openOemSettings() {
        val vendor = OemBatteryGuide.forDevice(app)?.intent
        if (vendor == null || !launch { activity.startActivity(vendor) }) {
            launch { activity.startActivity(OemBatteryGuide.appDetailsIntent(app)) }
        }
    }

    override fun setOemStepDone(index: Int, done: Boolean) {
        val checked = if (done) prefs.oemChecked + index else prefs.oemChecked - index
        prefs.oemChecked = checked
        val steps = _battery.value.oemSteps.size
        prefs.oemGuideDone = steps > 0 && checked.containsAll((0 until steps).toSet())
        _battery.update { it.copy(oemStepsDone = checked) }
    }

    override fun setStartOnBoot(on: Boolean) {
        prefs.startOnBoot = on
        _battery.update { it.copy(startOnBoot = on) }
    }

    override suspend fun thumbnail(location: String, px: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        Thumbnails.load(app, location, px)?.asImageBitmap()
    }

    override suspend fun image(location: String, px: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        Thumbnails.full(app, location, px)?.asImageBitmap()
    }

    override fun open(location: String) {
        val uri = if (location.startsWith("content:") || location.startsWith("file:")) Uri.parse(location) else Thumbnails.shareable(app, location)
        val type = app.contentResolver.getType(uri) ?: android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(location.substringAfterLast('.', "").lowercase()) ?: "*/*"
        runCatching {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }.onFailure { log.warn("open $location: ${it.message}") }
    }

    override fun refresh() {
        scope.launch {
            refreshDestination()
            val b = withContext(Dispatchers.IO) {
                val guide = OemBatteryGuide.forDevice(app)
                BatteryInfo(
                    ignoringOptimizations = OemBatteryGuide.isIgnoringBatteryOptimizations(app),
                    oemBrand = guide?.brand,
                    oemSteps = guide?.steps.orEmpty(),
                    oemStepsDone = prefs.oemChecked,
                    oemDeepLink = guide?.intent != null,
                    startOnBoot = prefs.startOnBoot,
                )
            }
            _battery.value = b
        }
    }

    private suspend fun refreshDestination(justPicked: String? = null) {
        val info = withContext(Dispatchers.IO) {
            val tree: Uri? = store.tree
            DestinationInfo(
                description = runCatching { store.description() }.getOrDefault(tree?.toString() ?: ""),
                chosen = tree != null,
                needsRepick = store.needsRepick.value,
                warning = justPicked ?: tree?.let { store.capabilities.warning },
            )
        }
        _destination.value = info
    }

    /** Runs [block]; false when no activity handles the intent (vendor settings pages come and go). */
    private fun launch(block: () -> Unit): Boolean = try {
        block(); true
    } catch (e: ActivityNotFoundException) {
        log.warn("no activity for intent: ${e.message}"); false
    } catch (e: SecurityException) {
        log.warn("intent refused: ${e.message}"); false
    }

    private fun status(s: ConnectService.State) = when (s) {
        ConnectService.State.STOPPED -> ServiceStatus.STOPPED
        ConnectService.State.STARTING -> ServiceStatus.STARTING
        ConnectService.State.RUNNING -> ServiceStatus.RUNNING
        ConnectService.State.PAUSED -> ServiceStatus.PAUSED
        ConnectService.State.FAILED -> ServiceStatus.FAILED
    }

    private companion object {
        const val STATE_KEY = "dev.connect.app.actions"
        const val KEY_PENDING = "pendingSendTo"
    }
}
