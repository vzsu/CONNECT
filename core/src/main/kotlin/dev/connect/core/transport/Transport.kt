package dev.connect.core.transport

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.transport.qos.BulkPacer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * How bytes move (02-architecture/overview.md, TRANSPORT layer). No plugin or session code may reference a concrete
 * transport library — only this interface (ADR-001).
 */
interface Transport {
    val selfId: NodeId

    /** Route by `env.cls`: REALTIME → datagram slot, CONTROL → ordered stream, BULK → paced stream. */
    suspend fun send(peer: NodeId, env: Envelope)

    /** REALTIME and CONTROL frames, in arrival order. */
    val incoming: Flow<Pair<NodeId, Envelope>>

    /**
     * BULK frames, in arrival order — consumed separately so bulk handling never delays [incoming]. A transport that
     * does not split its lanes delivers bulk on [incoming] and leaves this empty.
     */
    val incomingBulk: Flow<Pair<NodeId, Envelope>> get() = kotlinx.coroutines.flow.emptyFlow()

    /** System.nanoTime() at which clock-sync message [envId] arrived (clock-sync.md: stamp on receive), if known. */
    fun arrivalNanos(envId: String): Long? = null

    /** Peers with an authenticated link right now. */
    val links: StateFlow<Set<NodeId>>

    fun stats(): TransportStats

    /** The bulk pacer for a peer, exposed for the HUD and for tests. */
    fun pacer(peer: NodeId): BulkPacer?

    /** Graceful close: the peer can tell this apart from a timeout. */
    suspend fun disconnect(peer: NodeId, reason: String)

    /**
     * Identity of the current link to [peer]; changes whenever the link is replaced (reconnect, simultaneous-open
     * tie-break), even when [links] never visibly drops the peer. 0 when there is no link.
     */
    fun linkGeneration(peer: NodeId): Long = if (peer in links.value) 1L else 0L
}

@Serializable
data class TransportStats(
    val peers: Map<String, PeerLinkStats> = emptyMap(),
)

@Serializable
data class PeerLinkStats(
    val rttMicros: Long = 0,
    val baselineRttMicros: Long = 0,
    val realtimeSent: Long = 0,
    val realtimeOverwritten: Long = 0,
    val controlSent: Long = 0,
    val bulkBytesSent: Long = 0,
    val bytesReceived: Long = 0,
    val datagramsAvailable: Boolean = true,
    val pacerRateBps: Long = 0,
    val pacerHeadroom: Double = 0.0,
    val path: String = "",
)

/** Tunables from quic-streams-qos.md "Flow control and buffer sizing". */
object TransportConfig {
    const val MAX_DATAGRAM = 1400
    const val BULK_SLICE = 64 * 1024
    const val CONTROL_CAPACITY = 256
    const val CONTROL_SOFT_LIMIT = 64 * 1024
    const val DISK_READ = 256 * 1024
    const val KEEPALIVE_MS = 15_000L
    const val DEAD_AFTER_MS = 45_000L

    /** Throw on an oversized realtime envelope instead of dropping it (debug builds). */
    val debug: Boolean = System.getProperty("connect.debug") == "true"
}
