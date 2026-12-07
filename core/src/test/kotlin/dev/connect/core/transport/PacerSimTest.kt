package dev.connect.core.transport

import dev.connect.core.transport.qos.BulkPacer
import dev.connect.core.transport.qos.RttTracker
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The bulk pacer's controller on its own, against a fluid model of one bottleneck: a FIFO drained at the link rate,
 * fed at the pacer's rate, probed every 10 ms. Simulated time, so a minute of link runs in milliseconds and every
 * number is repeatable. This is where a controller bug shows up as a number instead of a stalled transfer.
 */
class PacerSimTest {
    data class Result(val utilisation: Double, val meanQueueMs: Double, val p95QueueMs: Double, val finalRateBps: Long)

    private fun simulate(p: LinkProfile, seconds: Int = 60, seed: Int = 1, lossRate: Double = p.lossRate, reorderRate: Double = p.reorderRate): Result {
        val cap = p.bandwidthBps!!.toDouble()
        val rnd = Random(seed)
        var nowNs = 0L
        val pacer = BulkPacer(nanoTime = { nowNs })
        val rtt = RttTracker()
        var queueBits = 0.0
        val stepNs = 10_000_000L
        var sentBits = 0.0
        val queueMs = ArrayList<Double>()
        repeat(seconds * 100) { i ->
            nowNs += stepNs
            // The sender is always backlogged (a big file), and sends at the paced rate.
            val inBits = pacer.rateBps * 0.010
            val outBits = cap * 0.010
            val served = minOf(queueBits + inBits, outBits)
            queueBits = (queueBits + inBits - outBits).coerceAtLeast(0.0)
            if (i > 1000) sentBits += served // skip the first 10 s of ramp
            val qMs = queueBits / cap * 1000
            if (i > 1000) queueMs += qMs
            pacer.noteBacklogged()
            if (rnd.nextDouble() < lossRate) return@repeat // probe datagram lost
            fun oneWay() = (p.meanLatencyMs + (rnd.nextDouble() * 2 - 1) * p.jitterMs).coerceAtLeast(0.0)
            // A reordered probe is held back (LoopbackTransport: mean latency + 2 ms) — noise the controller must ride out.
            val held = if (rnd.nextDouble() < reorderRate) p.meanLatencyMs + 2 else 0.0
            val sampleUs = ((oneWay() + oneWay() + qMs + held) * 1000).toLong()
            rtt.add(nowNs / 1000, sampleUs)
            pacer.onLatencySample(sampleUs, rtt.baseline, sentAtMicros = nowNs / 1000)
        }
        val sorted = queueMs.sorted()
        return Result(sentBits / (cap * (seconds - 10)), queueMs.average(), sorted[(sorted.size * 0.95).toInt()], pacer.rateBps)
    }

    private fun check(name: String, p: LinkProfile, minUtil: Double, maxP95QueueMs: Double) {
        val r = simulate(p)
        println(
            "PACER $name: utilisation ${"%.0f".format(r.utilisation * 100)}%, queue mean ${"%.1f".format(r.meanQueueMs)} ms " +
                "p95 ${"%.1f".format(r.p95QueueMs)} ms, rate ${r.finalRateBps / 1_000_000} Mbit/s",
        )
        assertTrue(r.utilisation >= minUtil, "$name: utilisation ${r.utilisation}")
        assertTrue(r.p95QueueMs <= maxP95QueueMs, "$name: p95 standing queue ${r.p95QueueMs} ms")
    }

    // Thresholds are measured (60 s, seed 1) with margin. The standing queue a jittery path tolerates is about one
    // jitter's worth: below that, a delay-based controller cannot tell its own queue from the radio's noise.

    // A clean LAN: the pacer must keep the queue at a few ms and still use most of the link.
    @Test fun `quiet link - full use, tiny queue`() =
        check("PERFECT-ish", LinkProfile(meanLatencyMs = 1.0, jitterMs = 0.2, bandwidthBps = 100_000_000), 0.75, 10.0)

    @Test fun `good wifi`() = check("GOOD_WIFI", LinkProfiles.GOOD_WIFI.copy(bandwidthBps = 100_000_000), 0.55, 10.0)

    // Jitter is not queueing: these used to drive the estimate to the 256 kbit/s floor.
    @Test fun `typical wifi - jitter does not collapse the rate`() = check("TYPICAL_WIFI", LinkProfiles.TYPICAL_WIFI, 0.6, 20.0)

    @Test fun `bad wifi - still moves data`() = check("BAD_WIFI", LinkProfiles.BAD_WIFI, 0.6, 70.0)

    @Test fun `congested - still moves data`() = check("CONGESTED", LinkProfiles.CONGESTED, 0.6, 120.0)

    @Test fun `reorder - held-back probes are noise, not a queue`() =
        check("REORDER", LinkProfile(meanLatencyMs = 5.0, jitterMs = 2.0, reorderRate = 0.10, bandwidthBps = 200_000_000), 0.6, 15.0)

    @Test fun `slow link 1 Mbit`() = check("1 Mbit CONGESTED", LinkProfiles.CONGESTED.copy(bandwidthBps = 1_000_000), 0.6, 120.0)
}
