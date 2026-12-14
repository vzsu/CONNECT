package dev.connect.platform.android.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.connect.core.envelope.Platform
import dev.connect.core.plugin.Event
import dev.connect.daemon.Daemon
import dev.connect.daemon.DaemonOptions
import dev.connect.platform.android.AndroidLogger
import dev.connect.platform.android.crypto.KeystoreSecretStore
import dev.connect.platform.android.discovery.NsdDiscovery
import dev.connect.platform.android.fleet.AndroidFleetProbe
import dev.connect.platform.android.input.AccessibilityInjector
import dev.connect.platform.android.media.AndroidMediaSource
import dev.connect.platform.android.storage.AndroidDbFactory
import dev.connect.platform.android.storage.AndroidDestination
import dev.connect.platform.android.storage.AndroidSources
import dev.connect.platform.android.storage.DestinationStore
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.files.TransferState
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.input.InputPlugin
import dev.connect.plugins.media.MediaPlugin
import dev.connect.plugins.ping.PingPlugin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The one foreground service (foreground-service.md "One service, not six"). It hosts the very same [Daemon] the
 * desktop runs — node, plugins, local API on loopback — plus the Android-only pieces: NsdManager discovery with its
 * MulticastLock, the Wi-Fi and wake locks, the Keystore secret store, SAF storage, the fleet probe.
 *
 * Always-on type: `connectedDevice`. `dataSync` is added only while a transfer runs and `mediaProjection` only while
 * mirroring (Android 15 limits `dataSync` to 6 h a day and forbids starting it from BOOT_COMPLETED).
 */
class ConnectService : LifecycleService() {
    private val log = AndroidLogger()
    private lateinit var prefs: ServicePrefs
    private lateinit var notifications: ConnectNotifications
    private lateinit var locks: Locks
    private lateinit var probe: AndroidFleetProbe
    private lateinit var destinations: DestinationStore

    private val daemonLock = Mutex()
    @Volatile private var daemon: Daemon? = null
    private var daemonJobs = mutableListOf<Job>()
    private var dataSyncActive = false
    private var status = ConnectNotifications.Status(starting = true)
    private var lastNotified = 0L

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = ServicePrefs(this)
        notifications = ConnectNotifications(this)
        enterForeground(dataSync = false)
        locks = Locks(this, log) { _locks.value = it }
        destinations = DestinationStore(this)
        probe = AndroidFleetProbe(this, appVersion()).also { it.start() }
        lifecycleScope.launch { probe.ringing.collect { r -> status = status.copy(ringing = r); notifyStatus(force = true) } }
        Watchdog.schedule(this)
        if (prefs.paused) setStatus(ConnectNotifications.Status(paused = true)) else startDaemon()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Re-assert foreground on every start: startForegroundService() demands it within seconds.
        enterForeground(dataSyncActive)
        when (intent?.action) {
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_STOP -> stopEverything()
            ACTION_STOP_RING -> probe.stopRing()
            ACTION_SEND -> send(intent)
            else -> Unit // ACTION_START, boot, watchdog, or a sticky restart (null intent)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        _state.value = State.STOPPED
        runCatching { probe.stop() }
        // Bounded: the system allows a service a few seconds here, and a clean "bye" to peers is nice, not essential.
        runBlocking(Dispatchers.IO) { withTimeoutOrNull(STOP_TIMEOUT_MS) { stopDaemon() } }
        locks.releaseAll()
        super.onDestroy()
    }

    /** Android 15: the `dataSync` budget ran out. Drop the type and keep running as `connectedDevice`. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        log.warn("dataSync time limit reached — continuing as connectedDevice")
        enterForeground(dataSync = false)
    }

    // --- Daemon lifecycle ---------------------------------------------------------------------------------------

    private fun startDaemon() {
        _state.value = State.STARTING
        setStatus(ConnectNotifications.Status(starting = true))
        lifecycleScope.launch(Dispatchers.IO) {
            daemonLock.withLock {
                if (daemon != null) return@withLock
                val home = home(this@ConnectService).toPath()
                val d = try {
                    Daemon(
                        DaemonOptions(
                            home = home,
                            platform = Platform.ANDROID,
                            secretStore = KeystoreSecretStore(File(home.toFile(), "keys")),
                            dbFactory = AndroidDbFactory(this@ConnectService),
                            appVersion = appVersion(),
                            log = log,
                            displayNameDefault = deviceName(),
                            plugins = {
                                listOf(
                                    FilesPlugin(
                                        destinationOverride = { AndroidDestination(this@ConnectService, destinations) },
                                        sources = AndroidSources(this@ConnectService),
                                    ),
                                    PingPlugin(),
                                    FleetPlugin(probe),
                                    // Target side through the Accessibility route; a no-op until the owner turns it on.
                                    InputPlugin(injector = AccessibilityInjector()),
                                    MediaPlugin(AndroidMediaSource(this@ConnectService)),
                                )
                            },
                            discovery = { NsdDiscovery(this@ConnectService, it) },
                            onShutdownRequest = { ContextCompat.startForegroundService(this@ConnectService, intent(this@ConnectService, ACTION_STOP)) },
                        ),
                    ).also { it.start() }
                } catch (e: Throwable) {
                    log.error("daemon failed to start", e)
                    _state.value = State.FAILED
                    setStatus(ConnectNotifications.Status(error = "Couldn't start: ${e.message ?: e.javaClass.simpleName}"))
                    return@withLock
                }
                daemon = d
                _state.value = State.RUNNING
                log.info("daemon ready: ${d.node.selfId} — API on 127.0.0.1:${d.api.port}, key store ${d.options.secretStore.mechanism}")
                daemonJobs += lifecycleScope.launch(Dispatchers.Default) { d.node.events.events.collect(::onEvent) }
                // Progress events are frequent; the notification and the locks follow them at ≤1 Hz, plus a slow
                // heartbeat so a transfer that ends without an event still releases the wake lock.
                daemonJobs += lifecycleScope.launch(Dispatchers.Default) {
                    while (isActive) { refresh(); delay(if (dataSyncActive) 1_000 else 15_000) }
                }
            }
        }
    }

    private suspend fun stopDaemon() = daemonLock.withLock {
        daemonJobs.forEach { it.cancel() }; daemonJobs.clear()
        val d = daemon ?: return@withLock
        daemon = null
        runCatching { d.stop() }.onFailure { log.warn("daemon stop: ${it.message}") }
    }

    private fun pause() {
        prefs.paused = true
        lifecycleScope.launch(Dispatchers.IO) {
            stopDaemon()
            locks.releaseAll()
            withContext(Dispatchers.Main) { enterForeground(dataSync = false) }
            _state.value = State.PAUSED
            setStatus(ConnectNotifications.Status(paused = true))
        }
    }

    private fun resume() {
        if (!prefs.paused && daemon != null) return
        prefs.paused = false
        startDaemon()
    }

    private fun stopEverything() {
        prefs.enabled = false
        Watchdog.cancel(this)
        lifecycleScope.launch(Dispatchers.IO) {
            stopDaemon()
            withContext(Dispatchers.Main) {
                ServiceCompat.stopForeground(this@ConnectService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    // --- Sending (share sheet and in-app picker) ----------------------------------------------------------------

    /**
     * URIs arrive as ClipData with FLAG_GRANT_READ_URI_PERMISSION: a grant delivered to a *started service* lasts
     * while the service runs, unlike an activity's grant, which ends with the activity — so a long transfer started
     * from the share sheet keeps its read access after the share screen closes.
     */
    private fun send(intent: Intent) {
        val to = intent.getStringExtra(EXTRA_TO) ?: return
        val uris = buildList { intent.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let(::add) } }
        lifecycleScope.launch(Dispatchers.IO) {
            val files = waitForFiles() ?: run {
                log.warn("send: daemon not running")
                notifications.request("send", "Couldn't send", "CONNECT isn't running — open the app and try again.")
                return@launch
            }
            // Same rule as the API's device references: a node id, an id prefix, or an unambiguous name.
            val peer = daemon?.node?.peers?.resolve(to)?.singleOrNull()?.nodeId ?: run {
                log.warn("send: no single paired device matches '$to'")
                notifications.request("send", "Couldn't send", "No paired device matches “$to”.")
                return@launch
            }
            uris.forEach { uri ->
                runCatching { files.send(uri.toString(), peer) }.onFailure {
                    log.warn("send $uri → $peer failed: ${it.message}")
                    notifications.request("send-$uri", "Couldn't send a file", it.message ?: "Unknown error")
                }
            }
            refresh()
        }
    }

    private suspend fun waitForFiles(): FilesPlugin? {
        repeat(40) {
            (daemon?.node?.host?.plugin(FilesPlugin.ID) as? FilesPlugin)?.let { return it }
            if (prefs.paused) return null
            delay(250)
        }
        return null
    }

    // --- Events → notification, alerts, locks -------------------------------------------------------------------

    private suspend fun onEvent(e: Event) {
        val data = e.data as? JsonObject
        fun str(k: String) = (data?.get(k) as? JsonPrimitive)?.content
        when {
            e.topic == "pairing.request" || (e.topic == "pairing.started" && str("initiator") == "false") ->
                notifications.request(
                    "pair-${str("id")}", "Pair with ${str("name") ?: "a device"}?",
                    "Code ${str("sas") ?: ""} — check it matches the other screen, then confirm in CONNECT.",
                )
            e.topic == "pairing.complete" || e.topic == "pairing.failed" -> notifications.clearRequest("pair-${str("id")}")
            e.topic == "cap.prompt" ->
                notifications.request(
                    "prompt-${str("id")}", "${str("name") ?: "A device"} asks for ${str("cap") ?: "access"}", "Open CONNECT to allow or deny.",
                )
            e.topic.startsWith("files.") && e.topic.endsWith(".offer") ->
                notifications.request("offer-${str("promptId")}", "Incoming file", "Open CONNECT to accept it.")
        }
        if (e.topic.startsWith("session.") || e.topic.startsWith("files.") || e.topic.startsWith("device.")) refresh()
    }

    private suspend fun refresh() {
        val d = daemon ?: return
        val node = d.node
        val connected = node.peers.all().filter { node.isConnected(it.nodeId) }.map { it.displayName }
        val transfers = (node.host.plugin(FilesPlugin.ID) as? FilesPlugin)?.transfers().orEmpty()
        val active = transfers.filter { it.state == TransferState.ACTIVE || it.state == TransferState.OFFERED }
        val plan = LockPolicy.plan(connected.size, active.size, paused = prefs.paused)
        locks.apply(plan)
        if (plan.dataSyncType != dataSyncActive) withContext(Dispatchers.Main) { enterForeground(plan.dataSyncType) }
        val label = when {
            active.isEmpty() -> null
            active.size == 1 -> "${if (active[0].direction.name == "OUT") "Sending" else "Receiving"} ${active[0].name}"
            else -> "${active.size} transfers"
        }
        val pct = active.takeIf { it.isNotEmpty() }?.let { a ->
            val total = a.sumOf { it.size }.coerceAtLeast(1)
            (a.sumOf { it.bytes } * 100 / total).toInt()
        }
        status = status.copy(connected = connected, paused = false, starting = false, error = null, transferLabel = label, transferPercent = pct)
        notifyStatus()
    }

    private fun setStatus(s: ConnectNotifications.Status) {
        status = s.copy(ringing = status.ringing)
        notifyStatus(force = true)
    }

    private fun notifyStatus(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotified < 1_000) return
        lastNotified = now
        notifications.update(status)
    }

    private fun enterForeground(dataSync: Boolean) {
        var type = 0
        if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (dataSync) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            ServiceCompat.startForeground(this, ConnectNotifications.ID_STATUS, notifications.status(status), type)
            if (dataSync != dataSyncActive) log.info("foreground types: connectedDevice${if (dataSync) "|dataSync" else ""}")
            dataSyncActive = dataSync
        } catch (e: Exception) {
            // e.g. dataSync refused (time limit) — stay foreground as connectedDevice only.
            log.warn("startForeground(${if (dataSync) "with dataSync" else "connectedDevice"}) failed: ${e.message}")
            if (dataSync) enterForeground(false)
        }
    }

    private fun appVersion(): String = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "0.1.0"

    private fun deviceName(): String =
        runCatching { Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    enum class State { STOPPED, STARTING, RUNNING, PAUSED, FAILED }

    companion object {
        const val ACTION_START = "dev.connect.action.START"
        const val ACTION_PAUSE = "dev.connect.action.PAUSE"
        const val ACTION_RESUME = "dev.connect.action.RESUME"
        const val ACTION_STOP = "dev.connect.action.STOP"
        const val ACTION_STOP_RING = "dev.connect.action.STOP_RING"
        const val ACTION_SEND = "dev.connect.action.SEND"
        const val EXTRA_TO = "to"
        private const val STOP_TIMEOUT_MS = 3_000L

        @Volatile var isRunning = false
            private set

        private val _state = MutableStateFlow(State.STOPPED)
        /** For the app shell (not the API-driven UI): is the service up, paused, failed? */
        val state: StateFlow<State> = _state

        private val _locks = MutableStateFlow(HeldLocks())
        /** The Wi-Fi and wake locks currently held — diagnostics; follows LockPolicy as peers and transfers change. */
        val locks: StateFlow<HeldLocks> = _locks

        /** The daemon's home: config.toml, api.token, api.port, keys/. The UI reads the API token from here. */
        fun home(context: Context): File = File(context.filesDir, "connect")

        fun intent(context: Context, action: String) = Intent(context, ConnectService::class.java).setAction(action)

        /** Start (or poke) the service. Safe from the background where Android allows it; logs where it does not. */
        fun start(context: Context, reason: String = "app") {
            ServicePrefs(context).enabled = true
            try {
                ContextCompat.startForegroundService(context, intent(context, ACTION_START))
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) {
                    AndroidLogger().warn("can't start from the background ($reason) — battery optimisation is on; the app will start it when opened")
                } else {
                    AndroidLogger().error("service start failed ($reason)", e)
                }
            }
        }

        fun pause(context: Context) = ContextCompat.startForegroundService(context, intent(context, ACTION_PAUSE))
        fun resume(context: Context) = ContextCompat.startForegroundService(context, intent(context, ACTION_RESUME))
        fun stop(context: Context) { if (isRunning) context.startService(intent(context, ACTION_STOP)) else ServicePrefs(context).enabled = false }

        /** Hand files to the service with their read grants (see [send]). Call from a foreground activity. */
        fun send(context: Context, uris: List<Uri>, to: String) {
            if (uris.isEmpty()) return
            val clip = ClipData.newRawUri("files", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            val i = intent(context, ACTION_SEND).putExtra(EXTRA_TO, to).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = clip
            ContextCompat.startForegroundService(context, i)
        }
    }
}
