package dev.connect.platform.android.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import dev.connect.core.discovery.Announcement
import dev.connect.core.discovery.DiscoveredPeer
import dev.connect.core.discovery.Discovery
import dev.connect.core.envelope.NodeId
import dev.connect.core.plugin.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Rung 1 of the discovery ladder on Android: `NsdManager` DNS-SD, `_connect-node._udp`, the same TXT record the
 * desktop's jmdns announces (discovery-ladder.md), so either side finds the other.
 *
 * **The MulticastLock is held for exactly as long as discovery runs.** Without it Wi-Fi drivers filter multicast
 * while the screen is off and devices silently stop seeing each other (discovery-ladder.md "Rules").
 */
class NsdDiscovery(private val context: Context, private val log: Logger) : Discovery {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _peers = MutableStateFlow<Map<NodeId, DiscoveredPeer>>(emptyMap())
    override val peers: StateFlow<Map<NodeId, DiscoveredPeer>> = _peers

    @Volatile private var announcement: Announcement? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var browsing: NsdManager.DiscoveryListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var reannounceJob: Job? = null
    /** Service instance name → node id, so `onServiceLost` (which carries only the name) can remove the peer. */
    private val byName = ConcurrentHashMap<String, NodeId>()
    /** API 34+: live per-service callbacks (they follow address changes), keyed by instance name. */
    private val infoCallbacks = ConcurrentHashMap<String, Any>()
    private val callbackExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "nsd-callbacks").apply { isDaemon = true } }

    private val resolver = ResolveQueue<NsdServiceInfo>(scope, key = { it.serviceName }, resolve = ::resolveLegacy)

    override suspend fun start(announcement: Announcement) {
        this.announcement = announcement
        acquireMulticastLock()
        resolver.start()
        register(announcement)
        browse()
        watchNetwork()
    }

    override suspend fun stop() {
        unwatchNetwork()
        stopBrowsing()
        unregister()
        resolver.stop()
        releaseMulticastLock()
        _peers.value = emptyMap()
        byName.clear()
    }

    /** Network changed (new Wi-Fi, DHCP renew): re-register so the record carries the new address, and re-browse. */
    override fun reannounce() {
        val a = announcement ?: return
        reannounceJob?.cancel()
        reannounceJob = scope.launch {
            delay(REANNOUNCE_DEBOUNCE_MS) // a network change arrives as a burst of callbacks
            log.info("mDNS: network changed — re-announcing")
            stopBrowsing(); unregister()
            _peers.value = emptyMap(); byName.clear()
            register(a); browse()
        }
    }

    fun close() { scope.cancel(); callbackExecutor.shutdownNow() }

    // --- MulticastLock ----------------------------------------------------------------------------------------

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        multicastLock = wifi?.createMulticastLock("connect-mdns")?.apply { setReferenceCounted(false); acquire() }
        log.info("lock: MulticastLock acquired")
    }

    private fun releaseMulticastLock() {
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
        log.info("lock: MulticastLock released")
    }

    // --- Announce -----------------------------------------------------------------------------------------------

    private fun register(a: Announcement) {
        val info = NsdServiceInfo().apply {
            serviceName = "CONNECT-${a.nodeId}"
            serviceType = Announcement.SERVICE_TYPE_ANDROID
            port = a.port
            a.txt().forEach { (k, v) -> setAttribute(k, v) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = log.info("mDNS: announcing as ${info.serviceName} on port ${a.port}")
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) =
                log.warn("mDNS: registration failed ($errorCode) — manual address entry still works")
            override fun onServiceUnregistered(info: NsdServiceInfo) = log.debug("mDNS: unregistered")
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = log.debug("mDNS: unregistration failed ($errorCode)")
        }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener); registration = listener }
            .onFailure { log.warn("mDNS: registerService threw: ${it.message}") }
    }

    private fun unregister() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    // --- Browse -------------------------------------------------------------------------------------------------

    private fun browse() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = log.info("mDNS: browsing $serviceType")
            override fun onDiscoveryStopped(serviceType: String) = log.debug("mDNS: browsing stopped")
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                log.warn("mDNS: discovery failed to start ($errorCode); retrying in 30 s")
                browsing = null
                scope.launch { delay(RETRY_BROWSE_MS); if (browsing == null && announcement != null) browse() }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = log.debug("mDNS: stop failed ($errorCode)")

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceName.startsWith("CONNECT-")) return
                if (info.serviceName.removePrefix("CONNECT-").startsWith(announcement?.nodeId ?: "\u0000")) return // ourselves
                if (Build.VERSION.SDK_INT >= 34) follow(info) else scope.launch { resolver.submit(info) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val name = info.serviceName
                scope.launch { resolver.cancel(name) }
                if (Build.VERSION.SDK_INT >= 34) unfollow(name)
                byName.remove(name)?.let { id ->
                    _peers.update { it - id }
                    log.info("mDNS: lost $name")
                }
            }
        }
        runCatching {
            nsd.discoverServices(Announcement.SERVICE_TYPE_ANDROID, NsdManager.PROTOCOL_DNS_SD, listener)
            browsing = listener
        }.onFailure { log.warn("mDNS: discoverServices threw: ${it.message}") }
    }

    private fun stopBrowsing() {
        browsing?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        browsing = null
        if (Build.VERSION.SDK_INT >= 34) infoCallbacks.keys.toList().forEach(::unfollow)
    }

    // --- Resolve ------------------------------------------------------------------------------------------------

    /** Android 8–13: one resolve at a time, through [ResolveQueue]. */
    @Suppress("DEPRECATION")
    private suspend fun resolveLegacy(info: NsdServiceInfo): ResolveQueue.Outcome = suspendCancellableCoroutine { cont ->
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                if (cont.isActive) cont.resume(
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) ResolveQueue.Outcome.BUSY else ResolveQueue.Outcome.FAILED,
                )
            }
            override fun onServiceResolved(resolved: NsdServiceInfo) {
                accept(resolved, resolved.host?.let { listOf(it) } ?: emptyList())
                if (cont.isActive) cont.resume(ResolveQueue.Outcome.RESOLVED)
            }
        }
        runCatching { nsd.resolveService(info, listener) }.onFailure { if (cont.isActive) cont.resume(ResolveQueue.Outcome.FAILED) }
    }

    /** Android 14+: a service-info callback per instance; it also reports address changes, no queue needed. */
    @SuppressLint("NewApi")
    private fun follow(info: NsdServiceInfo) {
        if (infoCallbacks.containsKey(info.serviceName)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                infoCallbacks.remove(info.serviceName)
                log.debug("mDNS: info callback failed ($errorCode) for ${info.serviceName}")
            }
            override fun onServiceUpdated(updated: NsdServiceInfo) = accept(updated, updated.hostAddresses)
            override fun onServiceLost() { byName.remove(info.serviceName)?.let { id -> _peers.update { it - id } } }
            override fun onServiceInfoCallbackUnregistered() {}
        }
        infoCallbacks[info.serviceName] = cb
        runCatching { nsd.registerServiceInfoCallback(info, callbackExecutor, cb) }
            .onFailure { infoCallbacks.remove(info.serviceName); log.debug("mDNS: registerServiceInfoCallback threw: ${it.message}") }
    }

    @SuppressLint("NewApi")
    private fun unfollow(name: String) {
        (infoCallbacks.remove(name) as? NsdManager.ServiceInfoCallback)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
    }

    private fun accept(info: NsdServiceInfo, addresses: List<InetAddress>) {
        val txt = NsdTxt.decode(info.attributes)
        val host = NsdTxt.pickAddress(addresses) ?: return
        val peer = Announcement.parseTxt(txt, host) ?: return
        if (peer.nodeId == announcement?.nodeId) return
        byName[info.serviceName] = peer.nodeId
        _peers.update { it + (peer.nodeId to peer) }
        log.info("mDNS: ${peer.displayName} (${peer.nodeId}) at ${peer.address}")
    }

    // --- Network changes ----------------------------------------------------------------------------------------

    private fun watchNetwork() {
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var lastAddresses: List<String>? = null
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val now = lp.linkAddresses.map { it.address.hostAddress ?: "" }.sorted()
                if (lastAddresses != null && lastAddresses != now) reannounce()
                lastAddresses = now
            }
            override fun onAvailable(network: Network) { if (lastAddresses != null) reannounce() }
        }
        runCatching {
            val req = android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
            connectivity.registerNetworkCallback(req, cb)
            networkCallback = cb
        }.onFailure { log.debug("mDNS: no network callback: ${it.message}") }
    }

    private fun unwatchNetwork() {
        networkCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    companion object {
        const val REANNOUNCE_DEBOUNCE_MS = 1_500L
        const val RETRY_BROWSE_MS = 30_000L
    }
}

/** TXT and address handling, kept free of Android types beyond `InetAddress` so it is unit-tested on the JVM. */
object NsdTxt {
    fun decode(attributes: Map<String, ByteArray?>): Map<String, String> =
        attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }

    /** IPv4 first: an IPv6 link-local address needs a scope id the transport cannot carry through a PeerAddress. */
    fun pickAddress(addresses: List<InetAddress>): String? {
        val usable = addresses.filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }
        return (usable.firstOrNull { it is Inet4Address } ?: usable.firstOrNull { !it.isLinkLocalAddress })?.hostAddress
    }
}
