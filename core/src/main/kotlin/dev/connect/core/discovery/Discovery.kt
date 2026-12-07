package dev.connect.core.discovery

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.time.WallClock
import dev.connect.core.transport.PeerAddress
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** Where a peer address came from — the rungs of 03-transport/discovery-ladder.md that v1 ships. */
enum class Rung { MDNS, CACHED, USB, MANUAL }

@Serializable
data class DiscoveredPeer(
    val nodeId: NodeId,
    val displayName: String,
    val platform: Platform,
    val address: PeerAddress,
    val features: String = "",
    val via: Rung = Rung.MDNS,
    val seenAtMs: Long = WallClock.nowMs(),
)

/**
 * What we announce. **Never anything secret** — the TXT record is broadcast in cleartext to the whole LAN.
 * The node id is a public-key fingerprint, public by design.
 */
data class Announcement(
    val nodeId: NodeId,
    val displayName: String,
    val platform: Platform,
    val port: Int,
    val features: String,
) {
    /** TXT record per the spec: v, id, n, p, port, f. */
    fun txt(): Map<String, String> = mapOf(
        "v" to "1",
        "id" to nodeId.take(16),
        "n" to java.net.URLEncoder.encode(displayName, "UTF-8"),
        "p" to platform.name.lowercase(),
        "port" to port.toString(),
        "f" to features,
    )

    companion object {
        const val SERVICE_TYPE = "_connect-node._udp.local."
        const val SERVICE_TYPE_ANDROID = "_connect-node._udp"

        fun parseTxt(txt: Map<String, String>, host: String): DiscoveredPeer? {
            val id = txt["id"] ?: return null
            val port = txt["port"]?.toIntOrNull() ?: return null
            val platform = when (txt["p"]) { "android" -> Platform.ANDROID; "linux" -> Platform.LINUX; "macos" -> Platform.MACOS; else -> Platform.WINDOWS }
            val name = runCatching { java.net.URLDecoder.decode(txt["n"] ?: id, "UTF-8") }.getOrDefault(id)
            return DiscoveredPeer(id, name, platform, PeerAddress(host, port), txt["f"] ?: "", Rung.MDNS)
        }
    }
}

/** Platform implementations: jmdns on the desktop, NsdManager + MulticastLock on Android. */
interface Discovery {
    val peers: StateFlow<Map<NodeId, DiscoveredPeer>>
    suspend fun start(announcement: Announcement)
    suspend fun stop()
    /** Re-announce on network change. */
    fun reannounce()
}

/** A discovery that finds nothing (tests, or mDNS disabled). Manual entry still works. */
class NoDiscovery : Discovery {
    override val peers = kotlinx.coroutines.flow.MutableStateFlow<Map<NodeId, DiscoveredPeer>>(emptyMap())
    override suspend fun start(announcement: Announcement) {}
    override suspend fun stop() {}
    override fun reannounce() {}
}

enum class LinkDiagnosis(val message: String) {
    OK("Connected."),
    NOT_FOUND("Not found on this network. Check both devices are on the same Wi-Fi, or enter the address manually."),
    AP_ISOLATION_LIKELY(
        "Found the device on this network, but your router is blocking devices from talking to each other " +
            "(AP isolation). Turn off 'AP isolation' or 'client isolation' in your router settings, or connect both " +
            "devices to a hotspot.",
    ),
    FIREWALL_OR_PORT_BLOCKED(
        "The device answers, but the CONNECT port is blocked. On Windows, allow CONNECT through the firewall for " +
            "private networks; check that nothing else uses the port.",
    ),
}

/**
 * discovery-ladder.md "The AP-isolation detector". The diagnosis must name a cause the user can act on.
 * [reachable] is an ICMP/TCP-echo style reachability test of the host; [handshake] attempts the real connection.
 */
suspend fun diagnoseLink(
    resolvedByMdns: Boolean,
    reachable: suspend () -> Boolean,
    handshake: suspend () -> Boolean,
): LinkDiagnosis = when {
    !resolvedByMdns -> LinkDiagnosis.NOT_FOUND
    !reachable() -> LinkDiagnosis.AP_ISOLATION_LIKELY
    !handshake() -> LinkDiagnosis.FIREWALL_OR_PORT_BLOCKED
    else -> LinkDiagnosis.OK
}

/** Reconnect backoff: 1 s → 2 s → 4 s … capped at 30 s, plus 0–500 ms jitter on the first attempt. */
class Backoff(private val random: kotlin.random.Random = kotlin.random.Random.Default) {
    private var attempt = 0
    fun next(): Long {
        val base = if (attempt == 0) 0L else minOf(30_000L, 1000L shl (attempt - 1).coerceAtMost(5))
        val jitter = if (attempt == 0) random.nextLong(0, 501) else random.nextLong(0, 250)
        attempt++
        return base + jitter
    }
    fun reset() { attempt = 0 }
}
