package dev.connect.plugins.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InputGateTest {
    @Test
    fun `a late datagram never moves the pointer backwards`() {
        val g = InputGate()
        assertTrue(g.freshMove("a", 5))
        assertFalse(g.freshMove("a", 4), "older than the last applied")
        assertFalse(g.freshMove("a", 5), "duplicate")
        assertTrue(g.freshMove("a", 6))
        assertTrue(g.freshMove("b", 1), "peers are independent")
        assertEquals(2, g.dropped)
    }

    @Test
    fun `a restarted source resyncs instead of being ignored forever`() {
        val g = InputGate()
        assertTrue(g.freshMove("a", 5_000_000))
        assertTrue(g.freshMove("a", 1))
    }

    @Test
    fun `whatever a peer holds is returned when it goes`() {
        val g = InputGate()
        g.track("a", 0xE0, true); g.track("a", 0x04, true); g.track("a", 0x04, false)
        assertEquals(setOf(0xE0), g.forget("a"))
        assertEquals(emptySet(), g.forget("a"))
    }
}
