package dev.connect.daemon.desktop

import dev.connect.core.discovery.Announcement
import dev.connect.core.discovery.DiscoveredPeer
import dev.connect.core.discovery.Discovery
import dev.connect.core.envelope.NodeId
import dev.connect.core.plugin.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Rung 1 of the discovery ladder on the desktop: mDNS/DNS-SD via jmdns, `_connect-node._udp.local.` with the TXT
 * record from discovery-ladder.md. One responder per LAN interface — a laptop on Wi-Fi and Ethernet is findable on both.
 */
class JmdnsDiscovery(private val log: Logger) : Discovery {
    private val _peers = MutableStateFlow<Map<NodeId, DiscoveredPeer>>(emptyMap())
    override val peers: StateFlow<Map<NodeId, DiscoveredPeer>> = _peers

    private val responders = mutableListOf<JmDNS>()
    private var announcement: Announcement? = null

    private val listener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            // Ask for the TXT + address; serviceResolved delivers it.
            event.dns.requestServiceInfo(event.type, event.name, 3000)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            val id = event.info?.getPropertyString("id") ?: return
            _peers.update { it - id }
        }

        override fun serviceResolved(event: ServiceEvent) {
            val info = event.info ?: return
            val txt = info.propertyNames.toList().associateWith { info.getPropertyString(it) ?: "" }
            val host = (info.inet4Addresses.firstOrNull() ?: info.inetAddresses.firstOrNull())?.hostAddress ?: return
            val peer = Announcement.parseTxt(txt, host) ?: return
            if (peer.nodeId == announcement?.nodeId) return
            _peers.update { it + (peer.nodeId to peer) }
            log.debug("mDNS: ${peer.displayName} (${peer.nodeId}) at ${peer.address}")
        }
    }

    override suspend fun start(announcement: Announcement) = withContext(Dispatchers.IO) {
        this@JmdnsDiscovery.announcement = announcement
        for (addr in lanAddresses()) {
            runCatching {
                val dns = JmDNS.create(addr, "connect-" + announcement.nodeId.take(8).lowercase())
                dns.registerService(serviceInfo(announcement))
                dns.addServiceListener(Announcement.SERVICE_TYPE, listener)
                responders += dns
                log.info("mDNS announcing on ${addr.hostAddress}")
            }.onFailure { log.warn("mDNS on ${addr.hostAddress} failed: ${it.message}") }
        }
        if (responders.isEmpty()) log.warn("mDNS: no LAN interface found — manual address entry still works")
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        responders.forEach { runCatching { it.unregisterAllServices(); it.close() } }
        responders.clear()
    }

    /** Network changed: rebuild responders on whatever interfaces exist now. */
    override fun reannounce() {
        val a = announcement ?: return
        Thread {
            kotlinx.coroutines.runBlocking { stop(); _peers.value = emptyMap(); start(a) }
        }.apply { isDaemon = true; name = "mdns-reannounce" }.start()
    }

    private fun serviceInfo(a: Announcement): ServiceInfo =
        ServiceInfo.create(Announcement.SERVICE_TYPE, "CONNECT-${a.nodeId}", a.port, 0, 0, a.txt())

    companion object {
        /** Site-local IPv4 addresses on up, non-loopback, non-virtual interfaces. */
        fun lanAddresses(): List<InetAddress> = NetworkInterface.networkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual && it.supportsMulticast() }.getOrDefault(false) }
            .filterNot { n -> listOf("docker", "veth", "br-", "vmnet", "vboxnet", "virbr").any { n.name.startsWith(it) } }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress.not()) && !it.isLoopbackAddress }
            .distinct()
    }
}
