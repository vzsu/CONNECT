package dev.connect.core

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.transport.LinkProfile
import dev.connect.core.transport.LoopbackNetwork
import dev.connect.core.transport.LoopbackTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The headline QoS test (NFR-2), on the simulated link: realtime p99 while a bulk transfer saturates the link must stay
 * within max(40 ms, 1.6x idle). The same run without pacing shows why the pacer exists (bufferbloat).
 */
class QosTest {
    private val profile = LinkProfile(meanLatencyMs = 3.0, jitterMs = 1.0, bandwidthBps = 40_000_000L, socketBufferBytes = 2 * 1024 * 1024)

    private var lastBulkBytes = 0L

    private fun p99(xs: List<Long>) = xs.sorted()[(xs.size * 0.99).toInt().coerceAtMost(xs.size - 1)]

    private fun measure(paced: Boolean, bulk: Boolean): Long = runBlocking {
        val net = LoopbackNetwork(seed = 7)
        val a = net.join("a"); val b = net.join("b")
        net.connect("a", "b", profile)
        a.pacingEnabled = paced
        val latencies = Collections.synchronizedList(mutableListOf<Long>())
        val scope = CoroutineScope(Dispatchers.Default)
        val rx = scope.launch {
            b.incoming.collect { (_, env) ->
                if (env.type == "input.motion") latencies += System.nanoTime() / 1000 - env.ts
            }
        }
        val bulkJob = if (bulk) scope.launch {
            val chunk = ByteArray(256 * 1024)
            var i = 0L
            while (isActive) a.send("b", Envelope(id = Ulid.next(), from = "a", to = "b", type = "file.chunk", cap = "file.send",
                cls = StreamClass.BULK, seq = i++, payload = chunk))
        } else null
        val trace = if (System.getProperty("connect.qos.trace") != null || System.getenv("QOS_TRACE") != null) scope.launch {
            while (isActive) {
                val st = a.stats().peers["b"]
                println(
                    "  t rate=${(st?.pacerRateBps ?: 0) / 1_000_000}Mb headroom=${"%.2f".format(st?.pacerHeadroom ?: 0.0)} " +
                        "rtt=${(st?.rttMicros ?: 0) / 1000.0}ms base=${(st?.baselineRttMicros ?: 0) / 1000.0}ms sent=${(st?.bulkBytesSent ?: 0) / 1000}KB",
                )
                delay(250)
            }
        } else null
        delay(1500) // let the pacer find the link
        latencies.clear()
        var seq = 0L
        repeat(400) { // 125 Hz cursor for 3.2 s
            a.send("b", Envelope(id = Ulid.next(), from = "a", to = "b", type = "input.motion", cap = "input.inject",
                cls = StreamClass.REALTIME, seq = seq++, ts = System.nanoTime() / 1000, payload = ByteArray(24)))
            delay(8)
        }
        delay(200)
        bulkJob?.cancelAndJoin(); rx.cancelAndJoin(); trace?.cancelAndJoin()
        val bytes = a.stats().peers["b"]?.bulkBytesSent ?: 0
        lastBulkBytes = bytes
        net.shutdown()
        val p = p99(latencies.toList())
        println("paced=$paced bulk=$bulk: realtime p99 ${p / 1000.0} ms over ${latencies.size} samples, bulk sent ${bytes / 1_000_000} MB")
        p
    }

    @Test fun `realtime p99 under a saturating transfer stays within NFR-2`() {
        val idle = measure(paced = true, bulk = false)
        val loaded = measure(paced = true, bulk = true)
        val pacedBytes = lastBulkBytes
        val unpaced = measure(paced = false, bulk = true)
        val unpacedBytes = lastBulkBytes
        println("bulk throughput with pacer = ${100 * pacedBytes / unpacedBytes.coerceAtLeast(1)}% of unpaced (spec expects 80-90%, <60% = too aggressive)")
        // NFR-2: <= 40 ms p99. The 1.6x-of-idle ratio is reported, not asserted: on this simulated link idle p99 is
        // ~5 ms, far below real Wi-Fi, so the ratio is only meaningful on the real network (09-testing/device-matrix.md).
        println(
            "idle ${idle / 1000.0} ms, paced under bulk ${loaded / 1000.0} ms (${"%.2f".format(loaded.toDouble() / idle)}x idle), " +
                "unpaced ${unpaced / 1000.0} ms",
        )
        assertTrue(loaded <= 40_000L, "paced p99 ${loaded}us exceeds the NFR-2 40 ms budget")
        assertTrue(unpaced > 3 * loaded, "pacing should clearly beat no pacing")
        assertTrue(100 * pacedBytes / unpacedBytes.coerceAtLeast(1) >= 60, "pacer too aggressive: bulk below 60% of unpaced")
    }
}
