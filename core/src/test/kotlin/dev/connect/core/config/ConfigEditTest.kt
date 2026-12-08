package dev.connect.core.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigEditTest {
    private val base = Config.defaultText("Desk", admin = true)

    @Test
    fun `changes a value and keeps the comment after it`() {
        val out = ConfigEdit.set(base, "plugins.files", "auto_accept", false)
        assertTrue(out.lines().any { it.startsWith("auto_accept = false") && it.contains("# FR-5.4") })
        assertEquals(false, Config.parse(out).plugin("files").bool("auto_accept", true))
        assertEquals(base.lines().size, out.lines().size)
    }

    @Test
    fun `strings are escaped and parse back to the same value`() {
        val path = """C:\Users\me\Downloads\"odd" name"""
        val out = ConfigEdit.set(ConfigEdit.set(base, "plugins.files", "destination", path), "node", "display_name", "Desk 2")
        val c = Config.parse(out)
        assertEquals(path, c.plugin("files").string("destination", ""))
        assertEquals("Desk 2", c.node.string("display_name", ""))
    }

    @Test
    fun `only the named table is touched`() {
        val text = "[a]\nx = 1\n[b]\nx = 2\n"
        assertEquals("[a]\nx = 1\n[b]\nx = 3\n", ConfigEdit.set(text, "b", "x", 3))
    }

    @Test
    fun `a missing key or table is added`() {
        assertEquals("[a]\ny = true\nx = 1\n", ConfigEdit.set("[a]\nx = 1\n", "a", "y", true))
        val out = ConfigEdit.set("[a]\nx = 1", "discovery", "mdns", false)
        assertEquals(false, Config.parse(out).section("discovery").bool("mdns", true))
    }
}
