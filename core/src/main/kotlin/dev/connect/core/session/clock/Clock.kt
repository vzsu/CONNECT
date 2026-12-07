package dev.connect.core.session.clock

import dev.connect.core.time.WallClock
import dev.connect.core.envelope.NodeId
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/** 03-transport/clock-sync.md "The API". */
interface SyncedClock {
    /** Monotonic local micros (epoch-aligned once at start, never jumps). Use for durations and for `ts`. */
    fun nowMicros(): Long
    /** This instant expressed in `peer`'s clock. */
    fun nowInPeerFrame(peer: NodeId): Long
    /** A peer's timestamp converted to local. Use for staleness checks. */
    fun toLocal(peer: NodeId, peerTs: Long): Long
    /** Worst-case residual error in micros. Report it with every measurement. */
    fun errorMicros(peer: NodeId): Long
    fun isSynced(peer: NodeId): Boolean
}

@Serializable
data class ClockProbe(val t1: Long)

@Serializable
data class ClockReply(val t1: Long, val t2: Long, val t3: Long)

/** One four-timestamp exchange. */
data class ClockSample(val offset: Long, val roundTrip: Long, val atMicros: Long, val lowConfidence: Boolean)

@Serializable
data class ClockStatus(
    val peer: String,
    val synced: Boolean,
    val offsetMicros: Long,
    val errorMicros: Long,
    val lastSyncMicros: Long,
    val sampleCount: Int,
    val stale: Boolean,
)

/**
 * Local clock + per-peer offsets. `offset` is what we add to our clock to express a time in the peer's frame.
 *
 * Sample selection: the sample with the **smallest round trip** wins (queueing only ever adds delay, so the
 * minimum-RTT sample is where path symmetry holds best). Never averaged.
 */
class ClockService(
    private val monotonicNanos: () -> Long = System::nanoTime,
    wallMillisAtStart: Long = WallClock.nowMs(),
) : SyncedClock {
    private val startNanos = monotonicNanos()
    private val epochMicrosAtStart = wallMillisAtStart * 1000

    private class PeerClock {
        val samples = ArrayDeque<ClockSample>()
        @Volatile var offset = 0L
        @Volatile var error = Long.MAX_VALUE
        @Volatile var synced = false
        @Volatile var lastSync = 0L
    }

    private val peers = ConcurrentHashMap<NodeId, PeerClock>()

    override fun nowMicros(): Long = epochMicrosAtStart + (monotonicNanos() - startNanos) / 1000

    override fun nowInPeerFrame(peer: NodeId): Long = nowMicros() + (peers[peer]?.offset ?: 0)

    override fun toLocal(peer: NodeId, peerTs: Long): Long = peerTs - (peers[peer]?.offset ?: 0)

    override fun errorMicros(peer: NodeId): Long = peers[peer]?.error ?: Long.MAX_VALUE

    override fun isSynced(peer: NodeId): Boolean = peers[peer]?.synced == true

    /** Sync lost for > 5 minutes → still usable, but flagged stale. */
    fun isStale(peer: NodeId): Boolean {
        val p = peers[peer] ?: return true
        return nowMicros() - p.lastSync > STALE_AFTER_US
    }

    /** B side: answer a probe. t2 = receive time, t3 = send time. */
    fun reply(probe: ClockProbe, receivedAtMicros: Long): ClockReply = ClockReply(probe.t1, receivedAtMicros, nowMicros())

    /** A side: fold in one completed exchange. */
    fun addSample(peer: NodeId, reply: ClockReply, t4: Long, lowConfidence: Boolean = false): ClockSample {
        val roundTrip = (t4 - reply.t1) - (reply.t3 - reply.t2)
        val offset = ((reply.t2 - reply.t1) + (reply.t3 - t4)) / 2
        val sample = ClockSample(offset, roundTrip.coerceAtLeast(0), t4, lowConfidence)
        val p = peers.getOrPut(peer) { PeerClock() }
        synchronized(p) {
            p.samples.addLast(sample)
            while (p.samples.size > MAX_SAMPLES) p.samples.removeFirst()
            recompute(p)
        }
        return sample
    }

    private fun recompute(p: PeerClock) {
        // Low-confidence samples (taken under bulk load) are only used if nothing better exists.
        val best = p.samples.filter { !it.lowConfidence }.minByOrNull { it.roundTrip }
            ?: p.samples.minByOrNull { it.roundTrip } ?: return
        p.offset = best.offset
        p.error = best.roundTrip / 2 + 1
        p.synced = true
        p.lastSync = nowMicros()
    }

    /** Network change / wake: previous samples describe a path that no longer exists. */
    fun invalidate(peer: NodeId) {
        peers[peer]?.let { synchronized(it) { it.samples.clear() } }
    }

    fun forget(peer: NodeId) { peers.remove(peer) }

    fun status(peer: NodeId): ClockStatus {
        val p = peers[peer]
        return ClockStatus(
            peer = peer, synced = p?.synced == true, offsetMicros = p?.offset ?: 0,
            errorMicros = p?.error?.takeIf { it != Long.MAX_VALUE } ?: -1,
            lastSyncMicros = p?.lastSync ?: 0, sampleCount = p?.samples?.size ?: 0, stale = isStale(peer),
        )
    }

    companion object {
        const val MAX_SAMPLES = 32
        const val STALE_AFTER_US = 5 * 60 * 1_000_000L
        const val INITIAL_SAMPLES = 8
        const val PERIODIC_SAMPLES = 4
        const val PERIOD_MS = 60_000L
        const val SAMPLE_SPACING_MS = 50L
    }
}
