package dev.connect.core

import dev.connect.core.session.clock.ClockProbe
import dev.connect.core.session.clock.ClockService
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

class ClockTest {
    /** Peer clock 500 ms ahead, asymmetric jittery Wi-Fi delays: the min-RTT sample still lands within a few ms. */
    @Test fun `converges on a 500 ms skew despite jitter`() {
        var t = 0L // shared "true" time in ns
        val a = ClockService({ t }, wallMillisAtStart = 1_000_000)
        val b = ClockService({ t }, wallMillisAtStart = 1_000_500)
        val r = Random(3)
        repeat(8) {
            val probe = ClockProbe(a.nowMicros())
            t += (1 + r.nextInt(15)) * 1_000_000L // a→b 1..15 ms
            val t2 = b.nowMicros()
            t += 50_000
            val reply = b.reply(probe, t2)
            t += (1 + r.nextInt(25)) * 1_000_000L // b→a 1..25 ms
            a.addSample("b", reply, a.nowMicros())
            t += 50_000_000
        }
        assertTrue(a.isSynced("b"))
        val err = abs(a.nowInPeerFrame("b") - b.nowMicros())
        println("clock error after 8 samples: ${err} us (reported bound ${a.errorMicros("b")} us)")
        assertTrue(err < 8_000, "error $err us")
        assertTrue(err <= a.errorMicros("b") + 1, "true error within the reported bound")
        // Converting a peer timestamp back to local time inverts the offset.
        val peerTs = b.nowMicros()
        assertTrue(abs(a.toLocal("b", peerTs) - a.nowMicros()) < 8_000)
    }
}
