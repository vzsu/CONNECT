package dev.connect.ui.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FormatTest {
    @Test fun bytes() {
        assertEquals("512 B", Format.bytes(512))
        assertEquals("1.5 KB", Format.bytes(1536))
        assertEquals("41.2 MB", Format.bytes(43_200_000))
        assertEquals("120 GB", Format.bytes(120L * 1024 * 1024 * 1024))
    }

    @Test fun micros() {
        assertEquals("—", Format.micros(0))
        assertEquals("180 µs", Format.micros(180))
        assertEquals("2.4 ms", Format.micros(2_400))
        assertEquals("150 ms", Format.micros(150_000))
    }

    @Test fun sas() {
        assertEquals("482 913", Format.sas("482913"))
        assertEquals("abc", Format.sas("abc"))
    }

    @Test fun addresses() {
        assertEquals("192.168.1.20:47700", Format.address("192.168.1.20"))
        assertEquals("192.168.1.20:5000", Format.address(" 192.168.1.20:5000 "))
        assertEquals("laptop.local:47700", Format.address("laptop.local"))
        assertEquals("[fe80::1]:47700", Format.address("fe80::1"))
        assertEquals("[fe80::1]:9", Format.address("[fe80::1]:9"))
        assertNull(Format.address("192.168.1.20:99999"))
        assertNull(Format.address("my laptop"))
        assertNull(Format.address(""))
    }

    @Test fun percent() {
        assertEquals(0f, Format.percent(10, 0))
        assertEquals(0.5f, Format.percent(50, 100))
        assertEquals(1f, Format.percent(200, 100))
    }
}
