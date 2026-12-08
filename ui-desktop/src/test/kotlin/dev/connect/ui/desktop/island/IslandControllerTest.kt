package dev.connect.ui.desktop.island

import dev.connect.ui.tokens.IslandState
import kotlin.test.Test
import kotlin.test.assertEquals

class IslandControllerTest {
    private val c = IslandController(collapseAfterMillis = 1_000)

    @Test
    fun `starts as the stub and opens on hover`() {
        assertEquals(IslandState.STUB, c.state(busy = false, nowMillis = 10_000))
        c.hover(true, 10_000)
        assertEquals(IslandState.IDLE, c.state(busy = false, nowMillis = 10_000))
    }

    @Test
    fun `collapses back to the stub only after the timeout`() {
        c.hover(true, 0); c.hover(false, 5_000)
        assertEquals(IslandState.IDLE, c.state(busy = false, nowMillis = 5_900))
        assertEquals(IslandState.STUB, c.state(busy = false, nowMillis = 6_000))
    }

    @Test
    fun `a transfer makes it active, a click expands it, leaving drops back to active`() {
        c.hover(true, 0)
        assertEquals(IslandState.ACTIVE, c.state(busy = true, nowMillis = 0))
        c.click()
        assertEquals(IslandState.EXPANDED, c.state(busy = true, nowMillis = 0))
        c.hover(false, 100)
        assertEquals(IslandState.EXPANDED, c.state(busy = true, nowMillis = 500))
        assertEquals(IslandState.ACTIVE, c.state(busy = true, nowMillis = 1_100))
    }

    @Test
    fun `the up-arrow holds the stub until the cursor leaves and returns`() {
        c.hover(true, 0); c.click()
        c.collapseToStub()
        assertEquals(IslandState.STUB, c.state(busy = true, nowMillis = 10))
        c.click() // a click on the stub's area does not re-expand while pinned
        assertEquals(IslandState.STUB, c.state(busy = false, nowMillis = 20))
        c.hover(false, 30); c.hover(true, 40)
        assertEquals(IslandState.IDLE, c.state(busy = false, nowMillis = 40))
    }

    @Test
    fun `a file drag expands it, even from a pinned stub, and ending the drag lets it settle`() {
        c.hover(true, 0); c.collapseToStub()
        c.drag(true)
        assertEquals(IslandState.EXPANDED, c.state(busy = false, nowMillis = 10))
        c.drag(false)
        assertEquals(IslandState.IDLE, c.state(busy = false, nowMillis = 20))
    }

    @Test
    fun `attention holds its state over everything but a drag, then lets go`() {
        c.attention(IslandState.EXPANDED)
        assertEquals(IslandState.EXPANDED, c.state(busy = false, nowMillis = 10_000))
        c.drag(true); c.drag(false)
        c.attention(null)
        assertEquals(IslandState.STUB, c.state(busy = false, nowMillis = 10_000))
    }
}
