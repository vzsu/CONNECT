package dev.connect.platform.android.fleet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.connect.plugins.fleet.FleetProbe
import dev.connect.plugins.fleet.FleetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Fleet state from the platform — battery, thermal, storage, Wi-Fi signal, screen — pushed on change (the fleet
 * plugin throttles what goes on the wire). Ring is find-my-device: the alarm stream at full volume (audible on silent),
 * the torch blinking, until stopped or [durationMs] passes.
 */
class AndroidFleetProbe(private val context: Context, appVersion: String) : FleetProbe {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val camera = app.getSystemService(CameraManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(FleetState(appVersion = appVersion))
    override val state: StateFlow<FleetState> = _state
    private val _ringing = MutableStateFlow(false)
    /** The service shows a "Stop ringing" action while this is true. */
    val ringing: StateFlow<Boolean> = _ringing

    private var ringJob: Job? = null
    private var ringtone: Ringtone? = null
    private var restoreVolume: Int? = null
    private var thermalListener: Any? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_BATTERY_CHANGED -> battery(i)
                Intent.ACTION_SCREEN_ON -> _state.update { it.copy(screenOn = true) }
                Intent.ACTION_SCREEN_OFF -> _state.update { it.copy(screenOn = false) }
            }
            refreshSlow()
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)?.let(::battery)
        _state.update { it.copy(screenOn = power.isInteractive) }
        if (Build.VERSION.SDK_INT >= 29) {
            val l = PowerManager.OnThermalStatusChangedListener { s -> _state.update { it.copy(thermalStatus = thermalName(s)) } }
            power.addThermalStatusListener(l)
            thermalListener = l
        }
        refreshSlow()
        // Storage and signal have no change broadcast worth listening to; sample them gently.
        scope.launch { while (isActive) { delay(SLOW_SAMPLE_MS); refreshSlow() } }
    }

    fun stop() {
        runCatching { app.unregisterReceiver(receiver) }
        if (Build.VERSION.SDK_INT >= 29) (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let { power.removeThermalStatusListener(it) }
        stopRing()
        scope.cancel()
    }

    private fun battery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        _state.update {
            it.copy(
                batteryPct = if (level >= 0) level * 100 / scale else it.batteryPct,
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
                batteryTempC = if (temp != Int.MIN_VALUE) temp / 10f else it.batteryTempC,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun refreshSlow() {
        val fs = runCatching { StatFs(app.filesDir.path) }.getOrNull()
        val rssi = runCatching { wifi?.connectionInfo?.rssi?.takeIf { it > -127 && it < 0 } }.getOrNull()
        _state.update {
            it.copy(
                storageFreeBytes = fs?.availableBytes ?: it.storageFreeBytes,
                storageTotalBytes = fs?.totalBytes ?: it.storageTotalBytes,
                wifiRssiDbm = rssi,
                uptimeMs = SystemClock.elapsedRealtime(),
            )
        }
    }

    override fun ring(durationMs: Long) {
        stopRing()
        _ringing.value = true
        ringJob = scope.launch {
            startSound()
            val torch = torchId()
            var on = false
            val until = SystemClock.elapsedRealtime() + durationMs
            try {
                while (isActive && SystemClock.elapsedRealtime() < until) {
                    on = !on
                    torch?.let { id -> runCatching { camera.setTorchMode(id, on) } }
                    delay(TORCH_BLINK_MS)
                }
            } finally {
                torch?.let { id -> runCatching { camera.setTorchMode(id, false) } }
                stopSound()
                _ringing.value = false
            }
        }
    }

    override fun stopRing() {
        ringJob?.cancel(); ringJob = null
        stopSound()
        _ringing.value = false
    }

    private fun startSound() {
        val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: return
        // Alarm stream at max, restored afterwards: find-my-device must be heard on a phone set to silent.
        runCatching {
            restoreVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        }
        ringtone = RingtoneManager.getRingtone(app, uri)?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
    }

    private fun stopSound() {
        ringtone?.stop(); ringtone = null
        restoreVolume?.let { v -> runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, v, 0) } }
        restoreVolume = null
    }

    private fun torchId(): String? = runCatching {
        camera.cameraIdList.firstOrNull { id ->
            val c = camera.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }.getOrNull()

    private fun thermalName(s: Int) = when (s) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown"
    }

    private companion object {
        const val SLOW_SAMPLE_MS = 60_000L
        const val TORCH_BLINK_MS = 500L
    }
}
