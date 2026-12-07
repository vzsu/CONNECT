package dev.connect.core.transport.qos

import dev.connect.core.transport.TransportConfig

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Depth-1 coalescing slot for one REALTIME type (quic-streams-qos.md).
 * **Overwrite, never append.** This is the single most important line in the latency story.
 */
class RealtimeSlot<T : Any> {
    private val pending = AtomicReference<T?>(null)
    private val overwrites = AtomicLong()

    fun offer(item: T) {
        if (pending.getAndSet(item) != null) overwrites.incrementAndGet()
    }

    fun take(): T? = pending.getAndSet(null)
    fun isPending(): Boolean = pending.get() != null
    val overwritten: Long get() = overwrites.get()
}

/** One [RealtimeSlot] per realtime message type. Types are few; lookups never allocate after first use. */
class RealtimeSlotSet<T : Any> {
    private val slots = java.util.concurrent.ConcurrentHashMap<String, RealtimeSlot<T>>()
    fun slot(type: String): RealtimeSlot<T> = slots[type] ?: slots.computeIfAbsent(type) { RealtimeSlot() }
    inline fun drain(block: (T) -> Unit) {
        for (s in all()) s.take()?.let(block)
    }
    fun all(): Collection<RealtimeSlot<T>> = slots.values
    fun hasPending(): Boolean { for (s in slots.values) if (s.isPending()) return true; return false }
    val overwritten: Long get() = slots.values.sumOf { it.overwritten }
}

/**
 * The bulk pacer — quic-streams-qos.md "The key mechanism".
 *
 * The control variable is **realtime latency**, not throughput (LEDBAT, RFC 6817, applied above the transport).
 * - allowance = bandwidthEstimate × (1 − headroom)
 * - realtime RTT inflation > 1.5× baseline → back off (headroom ↑, estimate ↓)
 * - inflation < 1.1× and bulk is backlogged → probe upward
 *
 * Thread-safe; [acquire] is called from the bulk writer, [onLatencySample] from the probe receiver.
 */
class BulkPacer(
    initialBps: Long = 10_000_000L,
    private val maxBps: Long = 2_000_000_000L,
    private val minBps: Long = 256_000L,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    @Volatile var bandwidthEstimate: Long = initialBps; private set
    @Volatile var headroomFraction: Double = 0.20; private set
    @Volatile var enabled: Boolean = true

    private val lock = Object()
    private var tokens = 0.0
    private var lastRefill = nanoTime()
    @Volatile private var backloggedSinceSample = false

    /** Effective pacing rate in bits/s. */
    val rateBps: Long get() = (bandwidthEstimate * (1 - headroomFraction)).toLong()

    /**
     * Bytes per bulk write: ~2 ms of the current rate, between 4 KB and the spec's 64 KB slice. On a fast link this is
     * the full 64 KB; on a slow one a fixed 64 KB slice would itself be a 10+ ms queue spike in front of every cursor
     * datagram, and the pacer would chase its own tail down to the floor.
     */
    fun sliceBytes(): Int =
        if (!enabled) TransportConfig.BULK_SLICE
        else (rateBps / 8.0 * 0.002).toInt().coerceIn(4 * 1024, TransportConfig.BULK_SLICE)

    /** The spec's formula, exposed for tests. */
    fun allowanceBytes(elapsedMicros: Long): Long = (rateBps / 8.0 * elapsedMicros / 1_000_000.0).toLong()

    /**
     * Blocks the calling (bulk) coroutine/thread until [bytes] may be sent. Returns nanos waited.
     * Burst is capped at ~2 ms of rate (min one slice) so a long idle period can't produce a bufferbloat burst.
     */
    suspend fun acquire(bytes: Int): Long {
        if (!enabled) return 0
        var waited = 0L
        while (true) {
            val waitNanos: Long
            synchronized(lock) {
                refill(bytes)
                if (tokens >= bytes) { tokens -= bytes; return waited }
                backloggedSinceSample = true
                val deficit = bytes - tokens
                waitNanos = max(200_000L, (deficit * 8 / rateBps.coerceAtLeast(1) * 1e9).toLong())
            }
            val ms = waitNanos / 1_000_000
            if (ms >= 1) kotlinx.coroutines.delay(min(ms, 20)) else kotlinx.coroutines.yield()
            waited += waitNanos
        }
    }

    private fun refill(requested: Int) {
        val now = nanoTime()
        val dt = (now - lastRefill).coerceAtLeast(0)
        lastRefill = now
        // Never cap below the request in hand: the rate (and so the slice size) may have dropped since it was cut.
        val burstCap = maxOf(requested.toDouble(), sliceBytes().toDouble(), rateBps / 8.0 * 0.002)
        tokens = min(burstCap, tokens + rateBps / 8.0 * dt / 1e9)
    }

    /**
     * Called on every realtime RTT sample. This is the feedback loop.
     *
     * Two coupled rules:
     *  1. **The spec's headroom rule** (quic-streams-qos.md): filtered RTT inflation > 1.5x baseline → headroom x1.5
     *     (≤ 0.80); < 1.1x → headroom x0.95 (≥ 0.10). Hardened with an absolute floor: inflation only counts as
     *     congestion when it is also [HEADROOM_QUEUE_MICROS] of real queueing — on a sub-millisecond link (USB,
     *     loopback, a quiet LAN) ratio alone would read scheduler jitter as congestion.
     *  2. **The bandwidth estimate** is steered LEDBAT-style (RFC 6817): proportionally toward a small target queueing
     *     delay, `max(3 ms, 0.35 x baseline)`. Growing only while bulk is backlogged; shrinking in proportion to how far
     *     over target the queue is. This keeps the standing queue — and so cursor latency — near the target while bulk
     *     still fills the link.
     *
     * Samples are min-filtered over the last few probes (LEDBAT's current-delay filter): a standing queue raises every
     * sample, radio jitter only some.
     *
     * **Jitter is not queueing.** The baseline is the minimum over 30 s, so on a jittery radio the recent minimum sits
     * above it by an amount set by the jitter alone (±8 ms Wi-Fi jitter ≈ 10 ms with a 3-sample filter). Read as
     * queueing, that drove the estimate to its floor on every jittery link — a typical home Wi-Fi moved files at
     * 256 kbit/s (found by ChaosTest FLAKY_WIFI / BRIEF_DROP / SLOW_LINK). So the pacer tracks interarrival jitter the
     * RFC 3550 way (mean |RTTᵢ − RTTᵢ₋₁|, which a standing queue barely moves) and, once it matters, widens the
     * current-delay filter to [NOISY_WINDOW] samples and lifts the target to [JITTER_ALLOWANCE]× jitter. On a clean
     * link nothing changes.
     */
    fun onLatencySample(rttMicros: Long, baselineMicros: Long) {
        if (baselineMicros <= 0) return
        synchronized(lock) {
            if (lastRaw >= 0) jitterMicros += (kotlin.math.abs(rttMicros - lastRaw) - jitterMicros) / 16.0
            lastRaw = rttMicros
            val baseTarget = max(TARGET_QUEUE_MICROS, (baselineMicros * 0.35).toLong())
            val noise = (jitterMicros * JITTER_ALLOWANCE).toLong()
            val window = if (noise > baseTarget) NOISY_WINDOW else QUIET_WINDOW

            recent[recentIdx++ % recent.size] = rttMicros
            val filled = minOf(recentIdx, window)
            var filtered = Long.MAX_VALUE
            for (k in 1..filled) filtered = minOf(filtered, recent[(recentIdx - k).mod(recent.size)])
            val inflation = filtered.toDouble() / baselineMicros
            val queueing = (filtered - baselineMicros).coerceAtLeast(0)

            val target = max(baseTarget, noise)
            val now = nanoTime()
            // Headroom moves at most once per [HEADROOM_SPACING_NANOS] so a 10 ms probe cadence can't compound it.
            if (now - lastHeadroomMove >= HEADROOM_SPACING_NANOS) {
                when {
                    inflation > 1.5 && queueing > max(HEADROOM_QUEUE_MICROS, noise) -> {
                        headroomFraction = (headroomFraction * 1.5).coerceAtMost(0.80); lastHeadroomMove = now
                    }
                    inflation < 1.1 || queueing < target -> {
                        headroomFraction = (headroomFraction * 0.95).coerceAtLeast(0.10); lastHeadroomMove = now
                    }
                }
            }

            val offTarget = ((target - queueing).toDouble() / target).coerceIn(-4.0, 1.0)
            if (offTarget >= 0) {
                // Give back headroom first; only then probe for more bandwidth.
                if (backloggedSinceSample && headroomFraction <= 0.10 + 1e-9) {
                    bandwidthEstimate = min(maxBps, (bandwidthEstimate * (1 + GAIN_UP * offTarget)).toLong())
                }
            } else {
                bandwidthEstimate = max(minBps, (bandwidthEstimate * (1 + GAIN_DOWN * offTarget)).toLong())
                if (offTarget < -1) tokens = 0.0
            }
            backloggedSinceSample = false
        }
    }

    /** RFC 3550 interarrival jitter of the probe RTTs, µs. */
    @Volatile var jitterMicros: Double = 0.0; private set
    private var lastRaw = -1L
    private val recent = LongArray(NOISY_WINDOW)
    private var recentIdx = 0
    private var lastHeadroomMove = Long.MIN_VALUE / 2

    companion object {
        const val TARGET_QUEUE_MICROS = 3_000L
        const val HEADROOM_QUEUE_MICROS = 6_000L
        const val CLEAR_QUEUE_MICROS = 1_000L
        const val GAIN_UP = 0.04
        const val GAIN_DOWN = 0.06
        const val HEADROOM_SPACING_NANOS = 25_000_000L
        const val QUIET_WINDOW = 3
        const val NOISY_WINDOW = 10
        const val JITTER_ALLOWANCE = 1.5
    }
}

/**
 * Baseline RTT = minimum over a sliding window (clock-sync.md: queueing only ever adds delay, so the minimum is
 * the truth). Window keeps the baseline honest after a path change.
 */
class RttTracker(private val windowMicros: Long = 30_000_000L) {
    private val samples = ArrayDeque<LongArray>() // [atMicros, rtt]
    @Volatile var last: Long = 0; private set
    @Volatile var baseline: Long = 0; private set

    @Synchronized
    fun add(nowMicros: Long, rttMicros: Long) {
        last = rttMicros
        while (samples.isNotEmpty() && nowMicros - samples.first()[0] > windowMicros) samples.removeFirst()
        while (samples.isNotEmpty() && samples.last()[1] >= rttMicros) samples.removeLast() // monotonic min-queue
        samples.addLast(longArrayOf(nowMicros, rttMicros))
        baseline = samples.first()[1]
    }
}
