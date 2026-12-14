package dev.connect.ui.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ControlsTest {
    @Test
    fun `motion folds into one accumulator and drains once`() {
        val acc = InputAccumulator()
        acc.move(1f, 2f); acc.move(0.5f, -1f); acc.scroll(0f, 0.25f)
        assertEquals(Drained(1.5f, 1f, 0f, 0.25f), acc.drain())
        val empty = acc.drain()
        assertFalse(empty.moved || empty.scrolled, "a drained frame sends nothing")
    }

    @Test
    fun `typing diff sends new text and backspaces for deletions`() {
        assertEquals(0 to "lo", typedDiff("hel", "hello"))
        assertEquals(2 to "", typedDiff("hello", "hel"))
        assertEquals(3 to "cat", typedDiff("dog", "cat"))
    }
}
