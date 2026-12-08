package dev.connect.ui.desktop.shell

import dev.connect.api.model.DeviceView
import kotlin.test.Test
import kotlin.test.assertEquals

class ShellMenuTest {
    @Test
    fun `a command line with quotes survives the trip to reg_exe`() {
        assertEquals("plain", ShellMenu.winArg("plain"))
        assertEquals("\"\"", ShellMenu.winArg(""))
        val q = "\""
        val bq = "\\\""
        val cmd = "${q}C:\\a b\\x.exe$q --send $q%1$q"
        assertEquals("$q${bq}C:\\a b\\x.exe$bq --send $bq%1$bq$q", ShellMenu.winArg(cmd))
    }

    @Test
    fun `connected devices come first, then by name, two at most`() {
        fun d(id: String, name: String, connected: Boolean, paired: Boolean = true) =
            DeviceView(id = id, name = name, platform = "android", paired = paired, connected = connected, discovered = true)
        val picked = ShellMenu.pick(listOf(d("a", "Zed", false), d("b", "Pixel", true), d("c", "Alpha", false), d("x", "Nope", true, paired = false)))
        assertEquals(listOf("b" to "Pixel", "c" to "Alpha"), picked)
    }
}
