package dev.connect.ui.desktop.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.NodeInfo
import dev.connect.api.model.SettingsUpdate
import dev.connect.api.model.SettingsView
import dev.connect.ui.desktop.island.api
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import javax.swing.JFileChooser

private const val HEIGHT_RATIO = 1.25f
private const val NOTICE_MILLIS = 6_000L

/** Daemon calls from the window: each one reports a failure, or [done] on success, in the notice line. */
internal class Actions(private val scope: CoroutineScope, private val report: (String) -> Unit) {
    fun run(failure: String, done: String? = null, block: suspend (ConnectClient) -> Unit) =
        scope.api(failure, report) { block(it); done?.let(report) }
}

/**
 * The CONNECT window: devices, pairing, capabilities and this PC's settings. Opened from the Island's gear; closing it
 * leaves the Island and the daemon running.
 */
@Composable
fun SettingsWindow(onClose: () -> Unit) {
    val state = rememberWindowState(
        size = DpSize(ConnectTokens.Size.contentMax, ConnectTokens.Size.contentMax * HEIGHT_RATIO),
        position = WindowPosition(Alignment.Center),
    )
    Window(onCloseRequest = onClose, state = state, title = "CONNECT") {
        LaunchedEffect(Unit) { window.toFront(); window.requestFocus() }
        ConnectTheme { SettingsContent() }
    }
}

@Composable
private fun SettingsContent() {
    val data by rememberAppData()
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) { if (notice != null) { delay(NOTICE_MILLIS); notice = null } }
    val actions = Actions(rememberCoroutineScope()) { notice = it }
    Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = ConnectTokens.Size.contentMax).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.l),
            verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
        ) {
            val snapshot = data.state
            Header(snapshot?.node, data.down.takeIf { snapshot == null })
            notice?.let { Body(it, alert = it.contains("FAILED") || it.contains("COULDN'T")) }
            if (snapshot == null) {
                Card(alert = true) { Body("The daemon isn't running. Start connectd; this window reconnects by itself.") }
                return@Column
            }
            snapshot.pairings.forEach { PendingPairing(it, actions) }
            DevicesSection(snapshot, actions)
            data.settings?.let { SettingsSections(snapshot.node, it, actions) }
            AboutSection(snapshot.node)
        }
    }
}

@Composable
private fun Header(node: NodeInfo?, down: String?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
        DotGlyph(Glyphs.LAPTOP, dotSize = ConnectTokens.Size.glyphDotLarge)
        Column {
            Title(node?.name ?: "CONNECT")
            Label(if (node == null) "Daemon unreachable · ${down ?: "starting"}" else "CONNECT · ${if (node.admin) "admin" else "member"} · ${node.version}")
        }
    }
}

@Composable
private fun SettingsSections(node: NodeInfo, s: SettingsView, actions: Actions) {
    if (s.restartNeeded) {
        Card(alert = true) { Body("Saved to config.toml. Restart connectd to use the new name, folder and discovery settings.") }
    }
    Section("This PC") {
        Card {
            var name by remember(s.name) { mutableStateOf(s.name) }
            Body("Name other devices see", secondary = true)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                TextInput(name, { name = it }, "Device name", Modifier.weight(1f))
                ActionPill(
                    "Save",
                    { actions.run("COULDN'T SAVE NAME", "Name saved") { it.updateSettings(SettingsUpdate(name = name)) } },
                    enabled = name.isNotBlank() && name != s.name,
                )
            }
            ToggleRow(
                "Fleet admin",
                node.admin,
                { on -> actions.run("COULDN'T CHANGE ROLE") { it.setRole(on) } },
                detail = "The admin device issues capability grants for every device you own.",
            )
        }
    }
    Section("Received files") {
        Card {
            ToggleRow(
                "Accept files automatically",
                s.autoAccept,
                { on -> actions.run("COULDN'T SAVE") { it.updateSettings(SettingsUpdate(autoAccept = on)) } },
                detail = "Off: this PC asks before every incoming transfer.",
            )
            KeyValue("Folder", s.destination.ifEmpty { "Downloads\\CONNECT (default)" })
            Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                val save = { d: String -> actions.run("COULDN'T SAVE FOLDER") { it.updateSettings(SettingsUpdate(destination = d)) }; Unit }
                ActionPill("Choose folder", { chooseFolder()?.let(save) }, glyph = Glyphs.FILE)
                if (s.destination.isNotEmpty()) ActionPill("Use default", { save("") })
            }
        }
    }
    Section("Network") {
        Card {
            ToggleRow(
                "Find devices automatically (mDNS)",
                s.mdns,
                { on -> actions.run("COULDN'T SAVE") { it.updateSettings(SettingsUpdate(mdns = on)) } },
                detail = "Off: devices are reached only by address.",
            )
            KeyValue("Listening on", "port ${node.listenPort}", mono = true)
            KeyValue("Local API", "127.0.0.1:${node.apiPort}", mono = true)
        }
    }
}

@Composable
private fun AboutSection(node: NodeInfo) {
    Section("About") {
        Card {
            KeyValue("Device id", node.id, mono = true)
            KeyValue("Keys", node.keyStore)
            KeyValue("Privilege", node.privilege)
            KeyValue("Version", node.version, mono = true)
        }
    }
}

/** A Swing folder picker; this runs on the UI (event dispatch) thread, where Swing dialogs belong. */
private fun chooseFolder(): String? {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        dialogTitle = "Folder for received files"
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.absolutePath else null
}
