package dev.connect.ui.desktop.shell

import dev.connect.api.model.DeviceView
import java.util.concurrent.TimeUnit

/**
 * app-shell.md "Send from Explorer": a CONNECT submenu on every file's right-click menu — the two most likely devices
 * by name, then "Choose device…". Written per user under HKCU (no admin rights, no installer), and rewritten only when
 * the device list changes. On Windows 11 classic verbs sit under "Show more options"; the compact menu needs a packaged
 * app with an IExplorerCommand handler, which is later work.
 */
object ShellMenu {
    private const val ROOT = """HKCU\Software\Classes\*\shell\CONNECT"""
    private const val SHOWN = 2
    private const val REG_TIMEOUT_S = 5L
    private var written: List<Pair<String, String>>? = null

    /** The launcher this process runs from; null in a dev run, where there is nothing stable to register. */
    val exe: String? get() = System.getProperty("jpackage.app-path")

    /** Connected devices first, then the rest of the paired ones; at most [SHOWN]. */
    fun pick(devices: List<DeviceView>): List<Pair<String, String>> = devices.filter { it.paired }
        .sortedWith(compareByDescending<DeviceView> { it.connected }.thenBy { it.name.lowercase() })
        .take(SHOWN).map { it.id to it.name }

    fun sync(devices: List<DeviceView>, home: String) {
        val launcher = exe ?: return
        val shown = pick(devices)
        if (shown == written) return
        reg("delete", ROOT, "/f")
        val base = """"$launcher" --home "$home""""
        reg("add", ROOT, "/v", "MUIVerb", "/d", "CONNECT", "/f")
        reg("add", ROOT, "/v", "Icon", "/d", launcher, "/f")
        reg("add", ROOT, "/v", "SubCommands", "/d", "", "/f")
        shown.forEachIndexed { i, (id, name) ->
            val key = """$ROOT\shell\0${i + 1}device"""
            reg("add", key, "/v", "MUIVerb", "/d", "Send to $name", "/f")
            reg("add", """$key\command""", "/ve", "/d", """$base --send-to $id "%1"""", "/f")
        }
        val choose = """$ROOT\shell\09choose"""
        reg("add", choose, "/v", "MUIVerb", "/d", "Choose device…", "/f")
        if (shown.isNotEmpty()) reg("add", choose, "/v", "CommandFlags", "/t", "REG_DWORD", "/d", "32", "/f") // separator above
        reg("add", """$choose\command""", "/ve", "/d", """$base --send "%1"""", "/f")
        written = shown
    }

    fun remove() { reg("delete", ROOT, "/f"); written = null }

    /**
     * Java passes an argument that already starts and ends with a quote to Windows untouched, so a command line with
     * embedded quotes must arrive escaped the way the C runtime parses it: wrapped in quotes, inner quotes as \".
     */
    internal fun winArg(a: String): String = if (a.isEmpty() || a.any { it == ' ' || it == '"' }) "\"" + a.replace("\"", "\\\"") + "\"" else a

    private fun reg(vararg args: String) {
        runCatching {
            ProcessBuilder(listOf("reg.exe") + args.map(::winArg)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start().waitFor(REG_TIMEOUT_S, TimeUnit.SECONDS)
        }
    }
}
