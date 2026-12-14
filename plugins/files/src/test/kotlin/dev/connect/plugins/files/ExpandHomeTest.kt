package dev.connect.plugins.files

import kotlin.test.Test
import kotlin.test.assertEquals

class ExpandHomeTest {
    private val home = "C:\\Users\\Someone"

    @Test fun `leading tilde expands`() {
        assertEquals(home, expandHome("~", home))
        assertEquals("$home/Downloads", expandHome("~/Downloads", home))
        assertEquals("$home\\Downloads", expandHome("~\\Downloads", home))
    }

    // Found on real Windows: java.io.tmpdir is the 8.3 short path C:\Users\CHAITA~1\AppData\Local\Temp, and the old
    // replaceFirst("~", home) turned it into "C:/Users/CHAITAC:\Users\...1/...", so every received file failed.
    @Test fun `tilde inside a Windows short name is left alone`() {
        val shortName = "C:/Users/CHAITA~1/AppData/Local/Temp/pc-recv1"
        assertEquals(shortName, expandHome(shortName, home))
        assertEquals("/srv/a~b", expandHome("/srv/a~b", home))
        assertEquals("~user/x", expandHome("~user/x", home))
    }
}
