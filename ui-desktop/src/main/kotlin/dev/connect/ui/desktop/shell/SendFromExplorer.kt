package dev.connect.ui.desktop.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.connect.api.client.ConnectClient
import dev.connect.ui.desktop.app.Body
import dev.connect.ui.desktop.app.Label
import dev.connect.ui.desktop.app.Title
import dev.connect.ui.desktop.app.rememberAppData
import dev.connect.ui.desktop.island.chip
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.system.exitProcess

private const val SETTLE_MILLIS = 700L
private const val DONE_MILLIS = 1_200L
private const val PICKER_RATIO = 1.1f

private fun spool(target: String) = SendSpool(Path.of(System.getProperty("java.io.tmpdir"), "connect-send"), target)

/** `--send-to <id> <file>`: no window when it works — the Island shows the progress. A failure opens the picker. */
fun sendTo(id: String, file: String) {
    val s = spool(id).apply { add(file) }
    if (!s.lead()) exitProcess(0)
    val files = s.drain(SETTLE_MILLIS)
    val failed = runBlocking(Dispatchers.IO) {
        runCatching { ConnectClient.fromHome(ConnectClient.defaultHome()).use { c -> files.forEach { c.send(it, id) } } }.exceptionOrNull()
    }
    if (failed == null) exitProcess(0)
    picker(files, "Couldn't send: ${failed.message ?: failed::class.simpleName}")
}

/** `--send <file>`: the "Choose device…" entry. One picker for the whole selection. */
fun sendChoose(file: String) {
    val s = spool("choose").apply { add(file) }
    if (!s.lead()) exitProcess(0)
    picker(s.drain(SETTLE_MILLIS), null)
}

private fun picker(initial: List<String>, problem: String?) = application {
    val state = rememberWindowState(
        size = DpSize(ConnectTokens.Size.contentMax, ConnectTokens.Size.contentMax * PICKER_RATIO),
        position = WindowPosition(Alignment.Center),
    )
    Window(onCloseRequest = ::exitApplication, state = state, title = "Send with CONNECT", undecorated = true, alwaysOnTop = true) {
        LaunchedEffect(Unit) { window.toFront(); window.requestFocus() }
        ConnectTheme {
            val data by rememberAppData()
            var notice by remember { mutableStateOf(problem) }
            val scope = rememberCoroutineScope()
            val files = remember { initial.toMutableList() }
            Column(
                Modifier.fillMaxSize().background(ConnectTheme.palette.ink).verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.l),
                verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
            ) {
                Label("Send with CONNECT")
                Title(if (files.size == 1) Path.of(files[0]).fileName.toString() else "${files.size} files")
                notice?.let { Body(it, alert = true) }
                val devices = data.state?.devices.orEmpty().filter { it.paired }
                if (data.state == null) Body("Waiting for the CONNECT daemon…", secondary = true)
                if (data.state != null && devices.isEmpty()) Body("No paired devices. Pair one from the CONNECT window first.", secondary = true)
                devices.forEach { d ->
                    DeviceChip(
                        d.chip(),
                        Modifier.clickable(role = Role.Button, onClickLabel = "Send to ${d.name}") {
                            scope.launch {
                                files += spool("choose").drain(0) // anything that arrived after the picker opened
                                val r = withContext(Dispatchers.IO) {
                                    runCatching { ConnectClient.fromHome(ConnectClient.defaultHome()).use { c -> files.forEach { c.send(it, d.id) } } }
                                }
                                notice = r.exceptionOrNull()?.let { "Couldn't send: ${it.message}" }
                                if (r.isSuccess) { notice = null; delay(DONE_MILLIS); exitApplication() }
                            }
                        },
                        expanded = true,
                    )
                }
                ActionPill("Cancel", ::exitApplication, compact = true)
            }
        }
    }
}
