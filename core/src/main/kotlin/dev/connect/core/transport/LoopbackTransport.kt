package dev.connect.core.transport

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.FrameDecoder
import dev.connect.core.envelope.Framing
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.transport.qos.BulkPacer
import dev.connect.core.transport.qos.LinkIo
import dev.connect.core.transport.qos.PeerScheduler
import dev.connect.core.transport.qos.RttTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.DelayQueue
import java.util.concurrent.Delayed
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Impairment profile for one direction of a simulated link (message-envelope.md "The in-memory test transport",
 * 09-testing/network-chaos.md).
 *
 * - Loss applies to REALTIME (unreliable) traffic only. Reliable classes model a retransmission as one extra RTT.
 * - Reorder applies to REALTIME and BULK. A reordered datagram arrives late and out of order. BULK is a TCP-style byte
 *   stream: the stack reassembles it, so a reordered segment shows up as head-of-line delay for everything behind it,
 *   never as bytes out of order. CONTROL is never reordered.
 * - [bandwidthBps] models serialization delay through a single shared FIFO — this is what makes bufferbloat
 *   observable. [socketBufferBytes] is how much unpaced bulk may pile into that queue (the kernel buffer).
 */
data class LinkProfile(
    val meanLatencyMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val lossRate: Double = 0.0,
    val reorderRate: Double = 0.0,
    val bandwidthBps: Long? = null,
    val socketBufferBytes: Int = 2 * 1024 * 1024,
    val datagrams: Boolean = true,
)

/**
 * 09-testing/network-chaos.md "Named profiles — use these rather than ad-hoc numbers", in [LinkProfile] terms.
 * Not modelled: `duplicateRate` (the transport has no path that duplicates a reliable frame).
 */
object LinkProfiles {
    val PERFECT = LinkProfile()
    val GOOD_WIFI = LinkProfile(meanLatencyMs = 5.0, jitterMs = 2.0, lossRate = 0.001, bandwidthBps = 300_000_000)
    val TYPICAL_WIFI = LinkProfile(meanLatencyMs = 15.0, jitterMs = 8.0, lossRate = 0.01, bandwidthBps = 100_000_000)
    val BAD_WIFI = LinkProfile(meanLatencyMs = 45.0, jitterMs = 35.0, lossRate = 0.05, reorderRate = 0.02, bandwidthBps = 20_000_000)
    val CONGESTED = LinkProfile(meanLatencyMs = 80.0, jitterMs = 60.0, lossRate = 0.08, bandwidthBps = 5_000_000)
    /** ASYMMETRIC is two directions: pass [ASYMMETRIC_UP] for the device's uplink and [ASYMMETRIC_DOWN] for the reverse. */
    val ASYMMETRIC_UP = LinkProfile(meanLatencyMs = 15.0, jitterMs = 8.0, lossRate = 0.01, bandwidthBps = 1_000_000)
    val ASYMMETRIC_DOWN = LinkProfile(meanLatencyMs = 15.0, jitterMs = 8.0, lossRate = 0.01, bandwidthBps = 100_000_000)
}

/**
 * An in-process network of nodes. `join()` gives each node a [LoopbackTransport]; `connect()` links two of them.
 * Lets two (or ten) full daemons run in one JVM with no sockets — every plugin test uses this.
 */
class LoopbackNetwork(private val seed: Long = 42) {
    private val nodes = ConcurrentHashMap<NodeId, LoopbackTransport>()
    private val links = ConcurrentHashMap<Pair<NodeId, NodeId>, SimLink>()
    internal val random = Random(seed)

    // The simulated link's latency is made of timed waits; a 15.6 ms OS tick would replace every profile with its own.
    init { dev.connect.core.time.TimerResolution.request() }

    fun join(id: NodeId): LoopbackTransport = LoopbackTransport(id, this).also { nodes[id] = it }

    fun connect(a: NodeId, b: NodeId, ab: LinkProfile = LinkProfile(), ba: LinkProfile = ab) {
        val ta = nodes.getValue(a); val tb = nodes.getValue(b)
        val l1 = SimLink(ab, tb, a, Random(random.nextLong()))
        val l2 = SimLink(ba, ta, b, Random(random.nextLong()))
        links[a to b] = l1; links[b to a] = l2
        ta.linkUp(b, l1); tb.linkUp(a, l2)
    }

    /** Hard cut — models Wi-Fi dropping. Pending packets are lost. */
    fun cut(a: NodeId, b: NodeId) {
        links.remove(a to b)?.close(); links.remove(b to a)?.close()
        nodes[a]?.linkDown(b); nodes[b]?.linkDown(a)
    }

    fun setProfile(a: NodeId, b: NodeId, profile: LinkProfile) { links[a to b]?.profile = profile }

    fun shutdown() { links.values.forEach { it.close() }; nodes.values.forEach { it.close() } }
}

/** One direction of a simulated link: a FIFO with serialization delay + propagation delay, on its own thread. */
internal class SimLink(
    @Volatile var profile: LinkProfile,
    private val dest: LoopbackTransport,
    private val from: NodeId,
    private val rnd: Random,
) {
    private class Pkt(val at: Long, val seqNo: Long, val deliver: () -> Unit) : Delayed {
        override fun getDelay(unit: TimeUnit) = unit.convert(at - System.nanoTime(), TimeUnit.NANOSECONDS)
        override fun compareTo(other: Delayed): Int {
            val o = other as Pkt
            return if (at != o.at) at.compareTo(o.at) else seqNo.compareTo(o.seqNo)
        }
    }

    private val queue = DelayQueue<Pkt>()
    private val seq = AtomicLong()
    private var linkFreeAt = System.nanoTime()
    private var lastControlAt = 0L
    private var lastBulkAt = 0L
    private var lastRealtimeAt = 0L
    private val lock = Object()
    @Volatile private var open = true
    private val bulkDecoder = FrameDecoder()
    private val controlDecoder = FrameDecoder()

    private val thread = Thread({
        while (open) {
            val p = try { queue.poll(50, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
            if (open) p.deliver()
        }
    }, "simlink-$from").apply { isDaemon = true; start() }

    private fun latencyNanos(): Long {
        val p = profile
        val j = if (p.jitterMs > 0) (rnd.nextDouble() * 2 - 1) * p.jitterMs else 0.0
        return ((p.meanLatencyMs + j).coerceAtLeast(0.0) * 1_000_000).toLong()
    }

    /** Queue backlog in bytes at the bottleneck. */
    fun backlogBytes(): Long {
        val bw = profile.bandwidthBps ?: return 0
        synchronized(lock) {
            val q = (linkFreeAt - System.nanoTime()).coerceAtLeast(0)
            return q * bw / 8 / 1_000_000_000L
        }
    }

    private fun schedule(size: Int, cls: StreamClass, deliver: () -> Unit) {
        if (!open) return
        val p = profile
        synchronized(lock) {
            val now = System.nanoTime()
            var departs = now
            p.bandwidthBps?.let { bw ->
                val start = maxOf(now, linkFreeAt)
                linkFreeAt = start + size * 8L * 1_000_000_000L / bw
                departs = linkFreeAt
            }
            // Jitter is queueing variation at a FIFO bottleneck: it spreads arrivals but keeps their order. Only
            // [LinkProfile.reorderRate] overtakes — a held-back datagram, or head-of-line delay on the bulk stream.
            var at = departs + latencyNanos()
            val reordered = cls != StreamClass.CONTROL && p.reorderRate > 0 && rnd.nextDouble() < p.reorderRate
            if (reordered) at += (p.meanLatencyMs * 1_000_000 + 2_000_000).toLong()
            when (cls) {
                StreamClass.CONTROL -> { at = maxOf(at, lastControlAt + 1); lastControlAt = at }
                StreamClass.BULK -> { at = maxOf(at, lastBulkAt + 1); lastBulkAt = at }
                StreamClass.REALTIME -> if (!reordered) { at = maxOf(at, lastRealtimeAt + 1); lastRealtimeAt = at }
            }
            queue.add(Pkt(at, seq.incrementAndGet(), deliver))
        }
    }

    fun datagram(frame: ByteArray): Boolean {
        val p = profile
        if (!p.datagrams) return false
        if (p.lossRate > 0 && rnd.nextDouble() < p.lossRate) return true // lost on the air
        schedule(frame.size + 28, StreamClass.REALTIME) { dest.receiveFrame(from, frame) }
        return true
    }

    fun control(frame: ByteArray) {
        schedule(frame.size + 40, StreamClass.CONTROL) {
            synchronized(controlDecoder) {
                controlDecoder.push(frame)
                while (true) { dest.receiveFrame(from, controlDecoder.next() ?: break) }
            }
        }
    }

    /** Blocks (like a full kernel socket buffer) while the bottleneck backlog exceeds the socket buffer. */
    suspend fun bulk(bytes: ByteArray, off: Int, len: Int) {
        while (open && backlogBytes() > profile.socketBufferBytes) delay(1)
        val copy = bytes.copyOfRange(off, off + len)
        schedule(len + 40, StreamClass.BULK) {
            synchronized(bulkDecoder) {
                bulkDecoder.push(copy)
                while (true) { dest.receiveFrame(from, bulkDecoder.next() ?: break) }
            }
        }
    }

    fun close() { open = false; queue.clear(); thread.interrupt() }
}

/**
 * Transport over [LoopbackNetwork]. Uses the same [PeerScheduler] (slots, writers, pacer) as the socket transport,
 * so the QoS tests exercise the production scheduler.
 */
class LoopbackTransport internal constructor(
    override val selfId: NodeId,
    private val network: LoopbackNetwork,
) : Transport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val peers = ConcurrentHashMap<NodeId, Peer>()
    private val lanes = InboundLanes(bulkCapacity = kotlinx.coroutines.channels.Channel.UNLIMITED)
    override val incoming: Flow<Pair<NodeId, Envelope>> = lanes.priorityFlow
    override val incomingBulk: Flow<Pair<NodeId, Envelope>> = lanes.bulkFlow
    override fun arrivalNanos(envId: String): Long? = lanes.takeArrivalNanos(envId)
    private val _links = MutableStateFlow<Set<NodeId>>(emptySet())
    override val links: StateFlow<Set<NodeId>> = _links

    /** Probe interval while bulk is active vs idle (latency feedback for the pacer). */
    var probeIntervalActiveMs = 10L
    var probeIntervalIdleMs = 1000L
    /** For the QoS headline test: disable to measure unpaced throughput/latency. */
    var pacingEnabled = true
        set(v) { field = v; peers.values.forEach { it.scheduler.pacer.enabled = v } }

    private val generations = AtomicLong()

    private inner class Peer(val id: NodeId, val link: SimLink) {
        val gen = generations.incrementAndGet()
        val rtt = RttTracker()
        val bytesIn = AtomicLong()
        val scheduler = PeerScheduler(object : LinkIo {
            override fun sendDatagram(frame: ByteArray) = link.datagram(frame)
            override suspend fun writeControl(frame: ByteArray) = link.control(Framing.prefix(frame))
            override suspend fun writeBulk(bytes: ByteArray, off: Int, len: Int) = link.bulk(bytes, off, len)
        }, BulkPacer().also { it.enabled = pacingEnabled }, scope)
        val prober = scope.launch {
            var n = 0L
            while (isActive) {
                val now = System.nanoTime() / 1000
                val probe = Envelope(id = "p${n++}", from = selfId, to = id, type = PROBE, cap = "", cls = StreamClass.REALTIME,
                    seq = n, ts = now)
                scheduler.sendRealtime(PROBE, Wire.encode(probe))
                // Idle cadence, but wake as soon as bulk starts: the pacer needs samples from the first slice.
                val start = System.nanoTime()
                do delay(probeIntervalActiveMs)
                while (!scheduler.bulkActive && System.nanoTime() - start < probeIntervalIdleMs * 1_000_000)
            }
        }
    }

    internal fun linkUp(peer: NodeId, link: SimLink) {
        peers.remove(peer)?.let { it.scheduler.close(); it.prober.cancel() }
        peers[peer] = Peer(peer, link)
        _links.value = _links.value + peer
    }

    internal fun linkDown(peer: NodeId) {
        peers.remove(peer)?.let { it.scheduler.close(); it.prober.cancel() }
        _links.value = _links.value - peer
    }

    internal fun receiveFrame(from: NodeId, frame: ByteArray) {
        val p = peers[from] ?: return
        p.bytesIn.addAndGet(frame.size.toLong())
        val env = try { Wire.decode(frame) } catch (_: Exception) { return }
        when (env.type) {
            PROBE -> { // echo at transport level; never reaches plugins
                p.scheduler.sendRealtime(ECHO, Wire.encode(env.copy(type = ECHO, from = selfId, to = from)))
                return
            }
            ECHO -> {
                val now = System.nanoTime() / 1000
                val rtt = now - env.ts
                p.rtt.add(now, rtt)
                p.scheduler.pacer.onLatencySample(rtt, p.rtt.baseline, sentAtMicros = env.ts)
                return
            }
        }
        lanes.offer(from, env, mayBlock = false)
    }

    override suspend fun send(peer: NodeId, env: Envelope) {
        val p = peers[peer] ?: throw PeerUnavailable(peer)
        val bytes = Wire.encode(env)
        when (env.cls) {
            StreamClass.REALTIME -> p.scheduler.sendRealtime(env.type, bytes)
            StreamClass.CONTROL -> p.scheduler.sendControl(bytes)
            StreamClass.BULK -> p.scheduler.sendBulk(Framing.prefix(bytes))
        }
    }

    override fun stats() = TransportStats(peers.mapValues { (_, p) ->
        PeerLinkStats(
            rttMicros = p.rtt.last, baselineRttMicros = p.rtt.baseline,
            realtimeSent = p.scheduler.realtimeSent.get(), realtimeOverwritten = p.scheduler.realtimeOverwritten,
            controlSent = p.scheduler.controlSent.get(), bulkBytesSent = p.scheduler.bulkBytesSent.get(),
            bytesReceived = p.bytesIn.get(), datagramsAvailable = p.link.profile.datagrams,
            pacerRateBps = p.scheduler.pacer.rateBps, pacerHeadroom = p.scheduler.pacer.headroomFraction,
            path = "loopback",
        )
    })

    override fun pacer(peer: NodeId): BulkPacer? = peers[peer]?.scheduler?.pacer

    override fun linkGeneration(peer: NodeId): Long = peers[peer]?.gen ?: 0L

    override suspend fun disconnect(peer: NodeId, reason: String) = network.cut(selfId, peer)

    internal fun close() {
        peers.values.forEach { it.scheduler.close(); it.prober.cancel() }
        scope.cancel()
    }

    companion object {
        const val PROBE = "session.rtprobe"
        const val ECHO = "session.rtecho"
    }
}

class PeerUnavailable(peer: NodeId) : Exception("peer $peer is not connected")
