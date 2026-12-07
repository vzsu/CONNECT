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
    initialBps: Long = INITIAL_BPS,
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

    /** What [acquire] records when bulk had to wait — for driving the controller from a simulation. */
    internal fun noteBacklogged() { backloggedSinceSample = true }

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
        try {
            while (true) {
                val waitNanos: Long
                synchronized(lock) {
                    refill(bytes)
                    if (tokens >= bytes) { tokens -= bytes; return waited }
                    backloggedSinceSample = true
                    waiting = true
                    val deficit = bytes - tokens
                    waitNanos = max(200_000L, (deficit * 8 / rateBps.coerceAtLeast(1) * 1e9).toLong())
                }
                val ms = waitNanos / 1_000_000
                if (ms >= 1) kotlinx.coroutines.delay(min(ms, 20)) else kotlinx.coroutines.yield()
                waited += waitNanos
            }
        } finally {
            waiting = false
        }
    }

    /** True while a bulk write is parked in [acquire]: a sample that lands mid-wait still counts as backlogged. */
    @Volatile private var waiting = false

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
     * above it by an amount set by the jitter alone. Read as queueing, that drove the estimate to its floor on every
     * jittery link (found by ChaosTest FLAKY_WIFI / BRIEF_DROP / SLOW_LINK). Three defences:
     *  - The pacer measures the path's roughness — RFC 3550's jitter estimator on *second* differences of the RTT —
     *    and, once it matters, widens the filter to [NOISY_WINDOW] samples, steers on a smoothed queue and lifts the
     *    target to [JITTER_ALLOWANCE]× roughness. Second differences, because our own queue ramps steadily while the
     *    controller hunts: that moves first differences, and steering on them let the controller excite its own
     *    allowance (a 50 ms standing queue on a quiet link). A steady ramp has no second difference.
     *  - Idle probes go out ~1 s apart and active ones 10 ms apart; a min over the former spans seconds and is a
     *    different statistic. The filter restarts when the send cadence breaks, so the two never mix.
     *  - **A queue that does not drain while we send at the floor is not ours.** Correlated radio delay (stalls that
     *    last tens of ms, or a FIFO in front of the probes) can hold the filtered RTT well above its 30 s minimum with
     *    nothing of ours queued. After [REBASE_AFTER_NANOS] at the floor with a stationary queue over target, that excess moves into
     *    the baseline ([noiseFloorMicros]); it decays over [NOISE_FLOOR_DECAY_NANOS] so the pacer keeps re-testing.
     *    Like LEDBAT++'s periodic slowdown, this also accepts another flow's standing queue as path delay.
     */
    fun onLatencySample(rttMicros: Long, baselineMicros: Long, sentAtMicros: Long = nanoTime() / 1000) {
        if (baselineMicros <= 0) return
        synchronized(lock) {
            if (lastRaw >= 0) jitterMicros += (kotlin.math.abs(rttMicros - lastRaw) - jitterMicros) / 16.0
            if (lastRaw >= 0 && prevRaw >= 0) roughMicros += (kotlin.math.abs(rttMicros - 2 * lastRaw + prevRaw) / SQRT3 - roughMicros) / 16.0
            prevRaw = lastRaw
            lastRaw = rttMicros
            val now = nanoTime()
            if (lastSampleNanos > Long.MIN_VALUE / 2) noiseFloorMicros *= kotlin.math.exp(-(now - lastSampleNanos).toDouble() / NOISE_FLOOR_DECAY_NANOS)
            lastSampleNanos = now
            val baseTarget = max(TARGET_QUEUE_MICROS, (baselineMicros * 0.35).toLong())
            val backlogged = backloggedSinceSample || waiting
            // Judged by when probes were *sent*: replies stuck behind a deep queue arrive bunched, and that is
            // exactly when the filter must keep running.
            val sinceLastProbe = (sentAtMicros - lastSentAt).coerceIn(0, SAMPLE_GAP_MICROS)
            if (sentAtMicros - lastSentAt > SAMPLE_GAP_MICROS) { recentIdx = 0; slowStart = true }
            lastSentAt = max(lastSentAt, sentAtMicros)
            val noise = (roughMicros * JITTER_ALLOWANCE).toLong()
            val noisy = noise > baseTarget
            val window = if (noisy) NOISY_WINDOW else QUIET_WINDOW

            recent[recentIdx++ % recent.size] = rttMicros
            val filled = minOf(recentIdx, window)
            var filtered = Long.MAX_VALUE
            for (k in 1..filled) filtered = minOf(filtered, recent[(recentIdx - k).mod(recent.size)])
            // Compare like with like: the baseline is the minimum of the *filtered* series, so the min-of-N's own
            // offset above the raw minimum (pure jitter) cancels out instead of reading as a standing queue.
            if (recentIdx >= window) filteredBase.add(now / 1000, filtered)
            val base = maxOf(baselineMicros, filteredBase.baseline) + noiseFloorMicros.toLong()
            val rawQueueing = (filtered - base).coerceAtLeast(0)
            // On a noisy path one sample says little: steer on a smoothed queue so noise can't ratchet the rate down.
            // On a quiet path, react to every sample.
            smoothedQueue += (rawQueueing - smoothedQueue) / 8.0
            val queueing = if (noisy) smoothedQueue.toLong() else rawQueueing
            val inflation = (base + queueing).toDouble() / base

            val target = max(baseTarget, noise)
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

            // A smoothed signal lags the queue it describes; full-size multiplicative steps on a lagged signal overshoot
            // and then crash the rate (a limit cycle). Noisy paths step smaller and never more than one GAIN_DOWN down.
            val offTarget = ((target - queueing).toDouble() / target).coerceIn(if (noisy) NOISY_MAX_DOWN else -4.0, 1.0)
            // Slow start: on a quiet path, climb fast from the low initial rate until the first sign of our own queue.
            // A noisy path's smoothed signal lags too much for that — it climbs at its normal pace.
            if (backlogged && queueing > target) slowStart = false
            val starting = slowStart && !noisy
            if (offTarget >= 0) {
                // Give back headroom first; only then probe for more bandwidth.
                if (backlogged && (headroomFraction <= 0.10 + 1e-9 || starting)) {
                    // Grow per round trip, not per probe: feedback takes a round trip to arrive, so on a 250 ms path
                    // probe-paced growth reached 4x the link before the first sign of queue came back.
                    val rttScale = (RTT_REF_MICROS.toDouble() / base).coerceAtMost(1.0)
                    val up = when {
                        noisy -> GAIN_UP * rttScale * NOISY_UP_SCALE
                        // Slow start at most doubles per round trip, as TCP's does: exiting it takes a round trip.
                        starting -> minOf(GAIN_UP * SLOW_START_BOOST, LN2 * sinceLastProbe / base)
                        else -> GAIN_UP * rttScale
                    }
                    bandwidthEstimate = min(maxBps, (bandwidthEstimate * (1 + up * offTarget)).toLong())
                }
            } else {
                val down = GAIN_DOWN * (if (noisy) NOISY_DOWN_SCALE else 1.0)
                bandwidthEstimate = max(minBps, (bandwidthEstimate * (1 + down * offTarget)).toLong())
                if (offTarget < -1) tokens = 0.0
            }

            // The non-responsive-queue rule (see above), judged over a [REBASE_AFTER_NANOS] hold at the floor:
            //  - over target for most of it — at the floor a noisy queue hovers around the target, so "every sample"
            //    would never hold;
            //  - stationary: the two half-holds' mean queues within [MAX_DRAIN_FRACTION] of the time between them.
            //    Our own queue, once we drop to the floor, drains at nearly the link rate (falling ~1 s per second),
            //    and right after a burst it is still rising as the delayed samples catch up. Only a queue that holds
            //    still is someone else's.
            if (backlogged && rateBps <= minBps) {
                if (holdStart == Long.MIN_VALUE) { holdStart = now; holdN = 0; holdOver = 0; holdSum = doubleArrayOf(0.0, 0.0); holdCount = intArrayOf(0, 0) }
                val half = if (now - holdStart < REBASE_AFTER_NANOS / 2) 0 else 1
                holdSum[half] += queueing.toDouble(); holdCount[half]++
                holdN++; if (queueing > target) holdOver++
                if (now - holdStart >= REBASE_AFTER_NANOS) {
                    if (holdCount[0] > 0 && holdCount[1] > 0 && holdOver * 2 >= holdN) {
                        val first = holdSum[0] / holdCount[0]; val second = holdSum[1] / holdCount[1]
                        if (kotlin.math.abs(second - first) < REBASE_AFTER_NANOS / 2 / 1000 * MAX_DRAIN_FRACTION) {
                            val excess = (second - target / 2).coerceIn(0.0, (MAX_NOISE_FLOOR_MICROS - noiseFloorMicros).coerceAtLeast(0.0))
                            noiseFloorMicros += excess
                            smoothedQueue = (smoothedQueue - excess).coerceAtLeast(0.0)
                        }
                    }
                    holdStart = Long.MIN_VALUE
                }
            } else holdStart = Long.MIN_VALUE
            backloggedSinceSample = false
        }
    }

    /** RFC 3550 interarrival jitter of the probe RTTs, µs (reported; the controller steers on [roughMicros]). */
    @Volatile var jitterMicros: Double = 0.0; private set
    /** Second-difference jitter of the probe RTTs, µs — what the controller steers on. */
    @Volatile var roughMicros: Double = 0.0; private set
    /** Delay above the 30 s minimum that proved not to be ours (see [onLatencySample]), µs; decays. */
    @Volatile var noiseFloorMicros: Double = 0.0; private set
    private var lastSentAt = Long.MIN_VALUE / 2
    private var lastSampleNanos = Long.MIN_VALUE / 2
    private var holdStart = Long.MIN_VALUE
    private var holdN = 0
    private var holdOver = 0
    private var holdSum = doubleArrayOf(0.0, 0.0)
    private var holdCount = intArrayOf(0, 0)
    private var slowStart = true
    private var lastRaw = -1L
    private var prevRaw = -1L
    private val filteredBase = RttTracker()
    private var smoothedQueue = 0.0
    private val recent = LongArray(NOISY_WINDOW)
    private var recentIdx = 0
    private var lastHeadroomMove = Long.MIN_VALUE / 2

    companion object {
        /**
         * Start low and climb (slow start): the first feedback arrives a round trip after the first bytes, and on a
         * 1 Mbit/s link a 10 Mbit/s start had buried every probe behind 5 s of queue before the first one returned.
         * On a quiet LAN the climb is ~50x per second, so a fast link is reached in about a second.
         */
        const val INITIAL_BPS = 1_000_000L
        const val TARGET_QUEUE_MICROS = 3_000L
        const val HEADROOM_QUEUE_MICROS = 6_000L
        const val CLEAR_QUEUE_MICROS = 1_000L
        const val GAIN_UP = 0.04
        const val GAIN_DOWN = 0.06
        const val HEADROOM_SPACING_NANOS = 25_000_000L
        const val QUIET_WINDOW = 3
        const val NOISY_WINDOW = 10
        const val JITTER_ALLOWANCE = 1.5
        const val NOISY_UP_SCALE = 0.25
        const val NOISY_DOWN_SCALE = 0.25
        const val NOISY_MAX_DOWN = -1.0
        const val SAMPLE_GAP_MICROS = 200_000L
        const val REBASE_AFTER_NANOS = 1_000_000_000L
        const val SLOW_START_BOOST = 4.0
        /** Up to this base RTT the estimate may grow at full [GAIN_UP] per probe; beyond, proportionally less. */
        const val RTT_REF_MICROS = 100_000L
        /** Moved less than this fraction of the elapsed time → the queue is stationary, so not ours. */
        const val MAX_DRAIN_FRACTION = 0.2
        const val MAX_NOISE_FLOOR_MICROS = 150_000.0
        const val NOISE_FLOOR_DECAY_NANOS = 30_000_000_000.0
        private val SQRT3 = kotlin.math.sqrt(3.0)
        private val LN2 = kotlin.math.ln(2.0)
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
