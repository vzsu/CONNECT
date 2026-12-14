package dev.connect.plugins.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaBookTest {
    private val base = MediaState("s1", "spotify", "Spotify", "Song", "Artist", "Album", positionMs = 10_000, durationMs = 200_000,
        playing = true, positionUpdatedAt = 1_000_000_000)
    private fun upd(vararg s: MediaState, current: String? = s.firstOrNull()?.sessionId) = MediaUpdate(s.toList(), current)

    /** [base] as the OS would report it again [ms] later with the playhead [jumpMs] off where it should be. */
    private fun later(ms: Long, jumpMs: Long = 0) =
        base.copy(positionMs = base.positionMs + ms + jumpMs, positionUpdatedAt = base.positionUpdatedAt + ms * 1_000)

    @Test fun `a playhead that moved as predicted is not news`() {
        val now = base.positionUpdatedAt + 5_000_000
        assertFalse(MediaBook.material(upd(base), upd(later(5_000)), now))
        assertFalse(MediaBook.material(upd(base), upd(later(5_000, jumpMs = 800)), now))
    }

    @Test fun `a seek, a pause, a new track or new controls are news`() {
        val now = base.positionUpdatedAt + 5_000_000
        assertTrue(MediaBook.material(upd(base), upd(later(5_000, jumpMs = 1_200)), now))
        assertTrue(MediaBook.material(upd(base), upd(later(5_000, jumpMs = 30_000)), now))
        assertTrue(MediaBook.material(upd(base), upd(later(5_000).copy(playing = false)), now))
        assertTrue(MediaBook.material(upd(base), upd(later(5_000).copy(title = "Next song")), now))
        assertTrue(MediaBook.material(upd(base), upd(later(5_000).copy(canNext = true)), now))
        assertTrue(MediaBook.material(upd(base), upd(base, base.copy(sessionId = "s2")), now))
        assertTrue(MediaBook.material(upd(base, base.copy(sessionId = "s2")), upd(base, base.copy(sessionId = "s2"), current = "s2"), now))
        assertTrue(MediaBook.material(null, upd(base), now))
    }

    @Test fun `current is the most recently active playing session, else the most recently active one`() {
        val book = MediaBook("pc")
        val a = base.copy(sessionId = "a", playing = false)
        val b = base.copy(sessionId = "b", playing = false)
        book.put("pc", "", listOf(a, b), nowMs = 100) { 0 }
        book.put("pc", "", listOf(a.copy(playing = true), b), nowMs = 200) { 0 } // a starts: active at 200
        book.put("phone", "Pixel", listOf(b.copy(sessionId = "c", playing = true)), nowMs = 300) { 0 } // c starts later
        assertEquals("c", book.ranked().first().state.sessionId)
        book.put("phone", "Pixel", listOf(b.copy(sessionId = "c", playing = false)), nowMs = 400) { 0 } // c pauses: a still plays
        assertEquals("a", book.ranked().first().state.sessionId)
        assertEquals("a", book.localUpdate().current)
        book.put("pc", "", listOf(a.copy(playing = false), b), nowMs = 500) { 0 } // everything paused: most recent wins
        assertEquals("a", book.ranked().first().state.sessionId)
    }

    @Test fun `the same state again keeps its activity time, a track change renews it`() {
        val book = MediaBook("pc")
        book.put("pc", "", listOf(base), nowMs = 100) { 0 }
        book.put("pc", "", listOf(later(5_000)), nowMs = 900) { 0 }
        assertEquals(100, book.ranked().single().lastActiveMs)
        book.put("pc", "", listOf(later(6_000).copy(title = "Next song")), nowMs = 1_000) { 0 }
        assertEquals(1_000, book.ranked().single().lastActiveMs)
    }
}
