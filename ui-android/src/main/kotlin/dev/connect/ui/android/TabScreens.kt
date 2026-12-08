package dev.connect.ui.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import dev.connect.api.model.DeviceView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.AppsMatrix
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.FilesGallery
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.GridTile
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val PC_PLATFORMS = setOf("WINDOWS", "LINUX", "MACOS")
private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy")

internal fun DeviceView.isPc() = platform.uppercase() in PC_PLATFORMS

/** app-shell.md "Controls": pick a connected device first. */
@Composable
fun ControlsScreen(state: StateSnapshot, platform: PlatformActions, go: (Route) -> Unit) {
    val online = state.devices.filter { it.paired && it.connected }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        Column {
            Label("Controls")
            Title("Pick a device to drive")
        }
        if (online.isEmpty()) Card { Body("No device is connected right now. Controls work over this Wi-Fi only.", secondary = true) }
        online.forEach { d -> DeviceChip(chipModel(d), expanded = true, onClick = { go(Route.ControlDevice(d.id)) }) }
        AllowControlCard(platform)
    }
}

/** The other direction: whether paired devices may drive this phone (app-shell.md "Controls → a phone"). */
@Composable
private fun AllowControlCard(platform: PlatformActions) {
    val ready by produceState(platform.controlReady()) {
        while (true) { value = platform.controlReady(); delay(READY_POLL_MILLIS) }
    }
    Card {
        Title(if (ready) "This phone can be controlled" else "Allow control of this phone")
        Body(
            if (ready) {
                "Your paired devices can move a cursor here, tap, swipe, go Back or Home, and type into the focused field."
            } else {
                "Turn on CONNECT control in Accessibility settings so a paired PC or phone can drive this one with its mouse and keyboard."
            },
            secondary = true,
        )
        ActionPill(if (ready) "Accessibility settings" else "Turn on", onClick = platform::openControlSettings, glyph = Glyphs.CURSOR)
    }
}

private const val READY_POLL_MILLIS = 1_000L

/** Every device offers MOUSE and KEYBOARD; a phone shows a cursor (Accessibility). Its screen comes with Phase 5. */
@Composable
fun ControlDeviceScreen(id: String, state: StateSnapshot, go: (Route) -> Unit, back: () -> Unit) {
    val d = state.devices.firstOrNull { it.id == id }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        BackRow(d?.name ?: "Device", back)
        when {
            d == null || !d.connected -> Body("This device is not connected.", secondary = true)
            d.isPc() -> Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
                GridTile(Glyphs.CURSOR, "Mouse", "Trackpad", Modifier.weight(1f), onClick = { go(Route.Trackpad(id)) })
                GridTile(Glyphs.KEYBOARD, "Keys", "Keyboard", Modifier.weight(1f), onClick = { go(Route.Keys(id)) })
            }
            else -> {
                Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
                    GridTile(Glyphs.CURSOR, "Mouse", "Cursor", Modifier.weight(1f), onClick = { go(Route.Trackpad(id)) })
                    GridTile(Glyphs.KEYBOARD, "Keys", "Keyboard", Modifier.weight(1f), onClick = { go(Route.Keys(id)) })
                }
                Card {
                    Body(
                        "${d.name} shows a cursor while you drive it. Tap clicks, a held drag swipes, right-click is Back. " +
                            "It needs CONNECT control turned on there: Controls → Allow control of this phone. " +
                            "Seeing its screen from here (mirroring) is not built yet.",
                        secondary = true,
                    )
                }
            }
        }
    }
}

@Composable
fun AppsScreen() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        Column {
            Label("Apps")
            Title("What works where")
        }
        Card { AppsMatrix() }
    }
}

/** Transfer history as files, newest first (app-shell.md "Files"). */
internal fun StateSnapshot.fileTiles(): List<FileTileModel> = transfers
    .filter { it.state == "COMPLETE" }
    .sortedByDescending { it.createdAt }
    .map { t ->
        FileTileModel(
            id = t.transferId,
            name = t.name,
            date = if (t.createdAt > 0) DATE.format(Instant.ofEpochMilli(t.createdAt).atZone(ZoneId.systemDefault())) else "",
            size = Format.bytes(t.size),
            from = if (t.direction == "OUT") "This device" else devices.firstOrNull { it.id == t.peer }?.name ?: t.peer,
            location = t.location,
        )
    }

@Composable
fun FilesScreen(state: StateSnapshot, platform: PlatformActions, view: (String) -> Unit) {
    val px = with(LocalDensity.current) { ConnectTokens.Size.tile.roundToPx() }
    FilesGallery(
        items = state.fileTiles(),
        thumbnail = { f -> f.location?.let { platform.thumbnail(it, px) } },
        // Photos and videos open in the built-in viewer; documents and the rest in their app.
        onOpen = { f -> if (f.isMedia()) view(f.id) else f.location?.let(platform::open) },
        header = {
            Column(Modifier.padding(bottom = ConnectTokens.Space.s)) {
                Label("Files")
                Title("Sent and received")
            }
        },
    )
}
