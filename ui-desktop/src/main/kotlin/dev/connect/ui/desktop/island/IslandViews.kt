package dev.connect.ui.desktop.island

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.DeviceView
import dev.connect.api.model.PairingView
import dev.connect.api.model.TransferDto
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.DeviceChipModel
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.DotState
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.IslandCapsule
import dev.connect.ui.tokens.IslandState
import dev.connect.ui.tokens.ProgressPill
import dev.connect.ui.tokens.TransferCrumb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Rectangle

/** Drag-and-drop plumbing and the one-line notice, handed down to the states that show them. */
internal class IslandExtras(
    val drop: Modifier,
    val zones: DropZones,
    val dragging: Boolean,
    val notice: String?,
    val celebrate: DeviceView?,
    val actions: IslandActions,
)

/** What the Island can ask the daemon to do. */
internal class IslandActions(
    val answer: (PairingView, Boolean) -> Unit,
    val pair: (DeviceView) -> Unit,
    val openSettings: () -> Unit,
)

@Composable
internal fun IslandContent(fleet: Fleet, islandState: IslandState, controller: IslandController, extras: IslandExtras, media: LiveMedia) {
    Box(Modifier.fillMaxSize().then(extras.drop), contentAlignment = Alignment.TopCenter) {
        val dots = fleet.devices?.map {
            when {
                it.needsRepair -> DotState.ERROR
                it.connected -> DotState.CONNECTED
                else -> DotState.DISCONNECTED
            }
        } ?: listOf(DotState.ERROR)
        IslandCapsule(islandState, dots, onStubClick = { controller.click() }) { s ->
            when (s) {
                IslandState.STUB -> Unit
                IslandState.IDLE -> IdleRow(fleet, onExpand = { controller.click() }, onCollapse = { controller.collapseToStub() })
                IslandState.ACTIVE -> extras.celebrate?.let { ConnectedMoment(it) } ?: ActiveContent(fleet, media) { controller.click() }
                IslandState.EXPANDED -> fleet.pairings.firstOrNull()?.let { p -> PairingCard(p) { extras.actions.answer(p, it) } }
                    ?: ExpandedPanel(fleet, extras, media, onCollapse = { controller.collapseToStub() })
            }
        }
    }
}

internal fun DeviceView.chip() = DeviceChipModel(
    name = name,
    platform = platform,
    connected = connected,
    batteryPct = batteryPct,
    charging = charging == true,
    error = needsRepair,
    detail = if (connected) listOf(path.ifEmpty { "LAN" }, "${rttMicros / 1000} ms").joinToString(" · ") else null,
    tablet = name.contains("pad", ignoreCase = true) || name.contains("tab", ignoreCase = true),
)

@Composable
internal fun CollapseArrow(onCollapse: () -> Unit) {
    Box(Modifier.clickable(role = Role.Button, onClickLabel = "Collapse", onClick = onCollapse).padding(ConnectTokens.Space.s)) {
        DotGlyph(Glyphs.CHEVRON_UP, color = ConnectTheme.palette.textSecondary)
    }
}

@Composable
internal fun IdleRow(fleet: Fleet, onExpand: () -> Unit, onCollapse: () -> Unit) {
    val type = ConnectTheme.type
    Row(
        Modifier.fillMaxSize().padding(start = ConnectTokens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs),
    ) {
        Row(
            Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = "Expand", onClick = onExpand),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs),
        ) {
            val devices = fleet.devices
            when {
                devices == null -> BasicText("DAEMON STOPPED — RUN CONNECTD", style = type.label.copy(color = ConnectTheme.palette.accent))
                devices.isEmpty() -> BasicText("ADD A DEVICE", style = type.label)
                else -> devices.forEach { DeviceChip(it.chip()) }
            }
        }
        CollapseArrow(onCollapse)
    }
}

@Composable
internal fun ActiveRow(fleet: Fleet, onExpand: () -> Unit) {
    val busy = fleet.transfers.filter { it.state in BUSY }
    val t = busy.firstOrNull() ?: return
    Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Expand", onClick = onExpand).padding(ConnectTokens.Space.m)) {
        TransferCrumb(t.crumb(fleet.devices, busy.size - 1))
    }
}

@Composable
internal fun TransferLine(t: TransferDto, devices: List<DeviceView>?) {
    val type = ConnectTheme.type
    val palette = ConnectTheme.palette
    val peer = devices?.firstOrNull { it.id == t.peer }?.name ?: t.peer
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        DotGlyph(if (t.direction == "OUT") Glyphs.SEND else Glyphs.RECEIVE, color = palette.textPrimary)
        BasicText(t.name, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        val pct = if (t.size > 0) t.bytes * PERCENT / t.size else 0
        val rate = if (t.rateBps > 0) " · ${"%.1f".format(t.rateBps / BYTES_PER_MB)} MB/s" else ""
        BasicText("${if (t.direction == "OUT") "TO" else "FROM"} ${peer.uppercase()} · $pct%$rate", style = type.label, maxLines = 1)
    }
    ProgressPill(
        if (t.size > 0) t.bytes.toFloat() / t.size else 0f,
        error = t.state == "FAILED",
        contentDescription = "${t.name} ${t.state.lowercase()}",
    )
}

@Composable
internal fun ExpandedPanel(fleet: Fleet, extras: IslandExtras, media: LiveMedia, onCollapse: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(ConnectTokens.Space.m), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        PanelHeader(extras, onCollapse)
        if (!extras.dragging) PanelMedia(media)
        PanelDevices(fleet.devices, extras.zones)
        if (!extras.dragging) PanelLists(fleet, extras)
    }
}

@Composable
internal fun PanelHeader(extras: IslandExtras, onCollapse: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val header = when {
            extras.dragging -> "DROP ON A DEVICE TO SEND"
            extras.notice != null -> extras.notice
            else -> "CONNECT"
        }
        val failed = extras.notice?.contains("FAILED") == true || extras.notice?.contains("COULDN'T") == true
        val color = if (failed) ConnectTheme.palette.accent else ConnectTheme.palette.textSecondary
        BasicText(header, style = ConnectTheme.type.label.copy(color = color), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Settings", onClick = extras.actions.openSettings).padding(ConnectTokens.Space.s)) {
            DotGlyph(Glyphs.GEAR, color = ConnectTheme.palette.textSecondary)
        }
        CollapseArrow(onCollapse)
    }
}

@Composable
internal fun PanelDevices(devices: List<DeviceView>?, zones: DropZones) {
    val type = ConnectTheme.type
    when {
        devices == null -> BasicText("Daemon stopped. Start connectd and the Island reconnects by itself.", style = type.body)
        devices.isEmpty() -> BasicText("No devices yet. Pair one below, from the phone app, or with connect pair.", style = type.body)
        else -> devices.forEach { DeviceChip(it.chip(), Modifier.dropZone(zones, it.id), expanded = true) }
    }
}

@Composable
internal fun PanelLists(fleet: Fleet, extras: IslandExtras) {
    val type = ConnectTheme.type
    if (fleet.nearby.isNotEmpty()) {
        BasicText("NEARBY", style = type.label)
        fleet.nearby.take(NEARBY_SHOWN).forEach { d -> NearbyRow(d) { extras.actions.pair(d) } }
    }
    if (fleet.transfers.isNotEmpty()) {
        BasicText("TRANSFERS", style = type.label)
        val room = if (fleet.nearby.isEmpty()) TRANSFERS_SHOWN else 1
        fleet.transfers.take(room).forEach { TransferLine(it, fleet.devices) }
    }
}
