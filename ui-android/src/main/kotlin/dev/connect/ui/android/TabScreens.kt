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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import dev.connect.api.model.DeviceView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.FilesGallery
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.GridTile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val PC_PLATFORMS = setOf("WINDOWS", "LINUX", "MACOS")
private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy")

internal fun DeviceView.isPc() = platform.uppercase() in PC_PLATFORMS

/** app-shell.md "Controls": pick a connected device first. */
@Composable
fun ControlsScreen(state: StateSnapshot, go: (Route) -> Unit) {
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
    }
}

/** A PC offers MOUSE and KEYBOARD; a phone or tablet offers its screen (Phase 5). */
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
            else -> Card {
                Title("Screen control")
                Body(
                    "Seeing and touching ${d.name}'s screen needs screen mirroring (roadmap Phase 5), which is not built yet. " +
                        "It is next after mouse and keyboard; see Apps for what works today.",
                    secondary = true,
                )
            }
        }
    }
}

private data class AppRow(val feature: String, val pc: String, val phone: String, val tablet: String)

/** apps-matrix.md, rendered. ✓ works · ◐ built, unverified · ○ planned · — n/a. */
private val APPS = listOf(
    AppRow("Pairing", "✓", "✓", "✓"),
    AppRow("Send files", "✓", "✓", "✓"),
    AppRow("Receive files", "✓", "◐", "✓"),
    AppRow("Transfer Island", "✓", "◐", "◐"),
    AppRow("Control a PC", "—", "◐", "◐"),
    AppRow("Control a phone", "○", "○", "○"),
    AppRow("Screen mirror", "○", "○", "○"),
    AppRow("Clipboard", "○", "○", "○"),
    AppRow("Gamepad", "○", "○", "○"),
    AppRow("Notifications", "○", "○", "○"),
    AppRow("Ring device", "✓", "✓", "✓"),
)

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
        Card {
            Row(Modifier.fillMaxWidth()) {
                Label("Feature", Modifier.weight(1f))
                listOf("PC", "Phone", "Tablet").forEach { Label(it, Modifier.width(ConnectTokens.Size.control + ConnectTokens.Space.m)) }
            }
            APPS.forEach { a ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Body(a.feature, Modifier.weight(1f))
                    listOf(a.pc, a.phone, a.tablet).forEach {
                        Mono(it, Modifier.width(ConnectTokens.Size.control + ConnectTokens.Space.m), align = TextAlign.Start)
                    }
                }
            }
        }
        Body("✓ works   ◐ built, not yet verified   ○ planned   — not applicable", secondary = true)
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
fun FilesScreen(state: StateSnapshot, platform: PlatformActions) {
    val px = with(LocalDensity.current) { ConnectTokens.Size.tile.roundToPx() }
    FilesGallery(
        items = state.fileTiles(),
        thumbnail = { f -> f.location?.let { platform.thumbnail(it, px) } },
        onOpen = { f -> f.location?.let(platform::open) },
        header = {
            Column(Modifier.padding(bottom = ConnectTokens.Space.s)) {
                Label("Files")
                Title("Sent and received")
            }
        },
    )
}
