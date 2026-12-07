package dev.connect.ui.android

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import java.nio.file.Path

/** One item handed to CONNECT by the system share sheet, as the share screen lists it. */
data class SharedItem(val name: String, val size: Long?)

/**
 * "Send to…" — what the Android share sheet opens. Lists connected paired devices from the local API; tapping one
 * hands the items to the service (the app shell does that in [onSend], because the read grants travel with the
 * Intent, not through the API). Paired devices that are not connected are listed but cannot be picked.
 */
@Composable
fun ShareScreen(
    home: () -> Path,
    items: List<SharedItem>,
    platform: PlatformActions,
    onSend: (deviceId: String) -> Unit,
    onCancel: () -> Unit,
) {
    ConnectTheme(dark = isSystemInDarkTheme(), reducedMotion = platform.reducedMotion) {
        val scope = rememberCoroutineScope()
        val controller = remember { ConnectController(home, scope) }
        DisposableEffect(controller) { controller.start(); onDispose { controller.stop() } }
        val link by controller.link.collectAsStateWithLifecycle()
        val state by controller.state.collectAsStateWithLifecycle()
        val service by platform.service.collectAsStateWithLifecycle()
        val space = ConnectTokens.Space

        Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = ConnectTokens.Size.contentMax).fillMaxWidth().verticalScroll(rememberScrollState()).padding(space.m),
                verticalArrangement = Arrangement.spacedBy(space.m),
            ) {
                BackRow("Send to", onCancel)
                Card {
                    items.take(MAX_LISTED).forEach { item ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(space.s)) {
                            DotGlyph(Glyphs.FILE)
                            Body(item.name, Modifier.weight(1f))
                            item.size?.let { Mono(Format.bytes(it)) }
                        }
                    }
                    if (items.size > MAX_LISTED) Label("+${items.size - MAX_LISTED} more")
                    if (items.isEmpty()) Body("Nothing to send — CONNECT can send files only.", secondary = true)
                }

                val snapshot = state
                if (link != Link.Up || snapshot == null) {
                    Box(Modifier.fillMaxWidth()) { DaemonDown(link, service, platform) }
                } else {
                    val paired = snapshot.devices.filter { it.paired }
                    val connected = paired.filter { it.connected }
                    Section("Connected") {
                        if (connected.isEmpty()) {
                            Body("No paired device is connected. Open CONNECT on the other device and keep it on this network.", secondary = true)
                        }
                        connected.forEach { d ->
                            DeviceChip(chipModel(d), Modifier.fillMaxWidth(), expanded = true, onClick = { if (items.isNotEmpty()) onSend(d.id) })
                        }
                    }
                    val offline = paired - connected.toSet()
                    if (offline.isNotEmpty()) {
                        Section("Not connected") {
                            offline.forEach { d -> DeviceChip(chipModel(d), Modifier.fillMaxWidth(), expanded = true) }
                        }
                    }
                }
            }
        }
    }
}

private const val MAX_LISTED = 4
