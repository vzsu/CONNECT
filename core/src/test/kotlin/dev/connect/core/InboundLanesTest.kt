package dev.connect.core

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.transport.InboundLanes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InboundLanesTest {
    private fun env(type: String) = Envelope(id = Ulid.next(), from = "aaaaaaaaaaaaaaaa", type = type, cap = "session.pair", cls = StreamClass.CONTROL)

    // clock-sync.md: t2/t4 are "on receive". The node may reach a message much later (a busy lane at session start
    // on a 4-core Windows laptop: 30–240 ms), so the lane remembers when clock messages arrived.
    @Test fun `clock messages carry their arrival time, once`() {
        val lanes = InboundLanes()
        val before = System.nanoTime()
        val probe = env("clock.probe"); val reply = env("clock.reply"); val other = env("file.offer")
        lanes.offer("p", probe, mayBlock = false); lanes.offer("p", reply, mayBlock = false); lanes.offer("p", other, mayBlock = false)
        val after = System.nanoTime()

        val t = assertNotNull(lanes.takeArrivalNanos(probe.id))
        assertTrue(t in before..after)
        assertNotNull(lanes.takeArrivalNanos(reply.id))
        assertNull(lanes.takeArrivalNanos(probe.id), "taken once")
        assertNull(lanes.takeArrivalNanos(other.id), "only clock messages are stamped")
    }

    @Test fun `stamps cannot pile up if nobody takes them`() {
        val lanes = InboundLanes()
        val ids = (0 until 5_000).map { env("clock.reply").also { e -> lanes.offer("p", e, mayBlock = false) }.id }
        assertEquals(null, lanes.takeArrivalNanos(ids.first()), "old stamps were dropped")
        assertNotNull(lanes.takeArrivalNanos(ids.last()))
    }
}
