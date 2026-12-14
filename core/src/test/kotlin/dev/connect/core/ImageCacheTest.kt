package dev.connect.core

import dev.connect.core.storage.ImageCache
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageCacheTest {
    private fun img(seed: Int, size: Int = 10_000) = Random(seed).nextBytes(size)

    @Test fun `stores by content hash and returns the same bytes`() {
        val c = ImageCache(tempDir("img"))
        val bytes = img(1)
        val h = c.put(bytes)!!
        assertEquals(ImageCache.hashOf(bytes), h)
        assertTrue(c.has(h))
        assertContentEquals(bytes, c.get(h))
        assertEquals(h, c.put(bytes.copyOf()), "same content, same key, stored once")
        assertEquals(1, Files.list(tempDirOf(c)).use { s -> s.count() })
    }

    @Test fun `bytes from a peer are kept only under the hash they really have`() {
        val c = ImageCache(tempDir("img"))
        val bytes = img(2)
        assertFalse(c.putVerified(ImageCache.hashOf(img(3)), bytes))
        assertTrue(c.putVerified(ImageCache.hashOf(bytes), bytes))
    }

    @Test fun `a hash from a peer can never name a path`() {
        val c = ImageCache(tempDir("img"))
        for (evil in listOf("../../etc/passwd", "..", "", "A".repeat(64), "g".repeat(64), "0".repeat(63), "0".repeat(64) + "/x")) {
            assertFalse(c.has(evil)); assertNull(c.get(evil)); assertFalse(c.putVerified(evil, img(4)))
        }
    }

    @Test fun `oversized images are refused and the total stays under its cap, oldest first`() {
        val c = ImageCache(tempDir("img"), maxBytes = 35_000, maxItemBytes = 12_000)
        assertNull(c.put(img(5, 12_001)))
        val a = c.put(img(6))!!; val b = c.put(img(7))!!; val d = c.put(img(8))!!
        c.get(a) // a is now more recently used than b
        val e = c.put(img(9))!!
        assertTrue(c.sizeBytes() <= 35_000)
        assertFalse(c.has(b), "least recently used goes first")
        assertTrue(c.has(a) && c.has(d) && c.has(e))
    }

    private fun tempDirOf(c: ImageCache) = c.javaClass.getDeclaredField("dir").apply { isAccessible = true }.get(c) as java.nio.file.Path
}
