package dev.connect.ui.desktop.control

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import dev.connect.api.client.ConnectClient
import dev.connect.api.client.InputPipe
import dev.connect.ui.desktop.app.Body
import dev.connect.ui.desktop.app.Card
import dev.connect.ui.desktop.app.Label
import dev.connect.ui.desktop.app.Title
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

private const val HEIGHT_RATIO = 0.6f
private const val RETRY_MILLIS = 1_000L

private fun offNotice(name: String) = "$name isn't applying input: turn on CONNECT control there (Controls → Allow control of this phone)."

private const val STATUS_POLL_MILLIS = 1_000L

private suspend fun InputPipe.pump(events: Channel<PadEvent>) {
    for (e in events) {
        when (e) {
            is PadEvent.Move -> move(e.dx, e.dy)
            is PadEvent.Scroll -> scroll(e.dx, e.dy)
            is PadEvent.Button -> button(e.button, e.down)
            is PadEvent.Key -> key(e.hid, e.down)
            is PadEvent.Text -> text(e.text)
        }
    }
}

/** What [deviceId] last said about applying this PC's input (`input` plugin stats); null = no word yet. */
private suspend fun ConnectClient.inputPeerReady(deviceId: String): Boolean? {
    val stats = pluginCommand("input", "stats") as? JsonObject
    return ((stats?.get("peers") as? JsonObject)?.get(deviceId) as? JsonPrimitive)?.booleanOrNull
}

/**
 * app-shell.md "Controls → from the PC": this PC's own mouse and keyboard drive a paired device. Click the pad to
 * capture (the cursor disappears and every motion goes to the device), Ctrl+Esc or switching away releases.
 * One WebSocket to the local daemon for the whole session; the daemon does the latest-wins routing.
 */
@Composable
fun ControlPadWindow(deviceId: String, deviceName: String, onClose: () -> Unit) {
    val state = rememberWindowState(
        size = DpSize(ConnectTokens.Size.contentMax, ConnectTokens.Size.contentMax * HEIGHT_RATIO),
        position = WindowPosition(Alignment.Center),
    )
    val events = remember { Channel<PadEvent>(Channel.UNLIMITED) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(deviceId) {
        withContext(Dispatchers.IO) {
            // Reconnects until the window closes: a daemon restart or a dropped peer never leaves a dead pad.
            while (true) {
                val failed = runCatching {
                    ConnectClient.fromHome(ConnectClient.defaultHome()).use { c -> c.input(deviceId) { problem = null; pump(events) } }
                }.exceptionOrNull()
                problem = "Reconnecting… ${failed?.message ?: ""}".trim()
                delay(RETRY_MILLIS)
            }
        }
    }
    var targetReady by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(deviceId) {
        withContext(Dispatchers.IO) {
            while (true) {
                targetReady = runCatching { ConnectClient.fromHome(ConnectClient.defaultHome()).use { it.inputPeerReady(deviceId) } }.getOrNull()
                delay(STATUS_POLL_MILLIS)
            }
        }
    }
    Window(onCloseRequest = onClose, state = state, title = "Drive $deviceName", undecorated = true) {
        var captured by remember { mutableStateOf(false) }
        val capture = remember { PointerCapture(window, { events.trySend(it) }) { captured = false } }
        DisposableEffect(capture) {
            val focus = object : WindowAdapter() { override fun windowDeactivated(e: WindowEvent) = capture.stop() }
            window.addWindowListener(focus)
            onDispose { window.removeWindowListener(focus); capture.stop(); events.close() }
        }
        ConnectTheme {
            Column(Modifier.fillMaxSize().background(ConnectTheme.palette.ink)) {
                WindowDraggableArea(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(ConnectTokens.Space.s), verticalAlignment = Alignment.CenterVertically) {
                        Label("Driving $deviceName", Modifier.weight(1f))
                        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Close", onClick = onClose).padding(ConnectTokens.Space.xs)) {
                            DotGlyph(Glyphs.CROSS, contentDescription = "Close")
                        }
                    }
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().padding(ConnectTokens.Space.m)
                        .clickable(role = Role.Button, onClickLabel = "Capture mouse and keyboard") { if (!captured) { capture.start(); captured = true } },
                    contentAlignment = Alignment.Center,
                ) {
                    PadCard(
                        deviceName,
                        captured,
                        problem ?: offNotice(deviceName).takeIf { targetReady == false },
                    )
                }
            }
        }
    }
}

@Composable
private fun PadCard(deviceName: String, captured: Boolean, problem: String?) {
    Card(alert = problem != null) {
        Column(verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            DotGlyph(Glyphs.CURSOR, dotSize = ConnectTokens.Size.glyphDotLarge)
            Title(if (captured) "Your mouse and keyboard are on $deviceName" else "Click here to drive $deviceName")
            Body(
                if (captured) {
                    "Ctrl+Esc gives them back. Right-click is Back on a phone, Esc too; the Windows key is Home."
                } else {
                    "The cursor disappears from this PC while you drive. A phone needs CONNECT control turned on."
                },
                secondary = true,
            )
            problem?.let { Body(it, alert = true) }
        }
    }
}
