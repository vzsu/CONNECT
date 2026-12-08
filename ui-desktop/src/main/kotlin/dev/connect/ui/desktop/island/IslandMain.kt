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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Rectangle

/** What the Island knows about the fleet. `devices == null`: the daemon is not reachable. */
private data class Fleet(val devices: List<DeviceView>?, val transfers: List<TransferDto>)

private val BUSY = setOf("ACTIVE", "OFFERED")
private const val CURSOR_POLL_MILLIS = 30L
private const val FLEET_POLL_MILLIS = 1_000L
private const val BACKOFF_MAX_MILLIS = 5_000L
private const val FULLSCREEN_POLL_EVERY = 30 // cursor ticks, ~1 s
private const val TRANSFERS_SHOWN = 3
private const val BYTES_PER_MB = 1e6
private const val PERCENT = 100

fun main() = application {
    val controller = remember { IslandController() }
    var fleet by remember { mutableStateOf(Fleet(null, emptyList())) }
    var islandState by remember { mutableStateOf(IslandState.STUB) }
    var fullscreen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { pollFleet { fleet = it } }

    val size = ConnectTokens.Size
    val windowState = rememberWindowState(
        size = DpSize(size.islandWidth + ConnectTokens.Space.l, size.islandExpandedHeight + ConnectTokens.Space.l),
        position = WindowPosition(Alignment.TopCenter),
    )
    Window(
        onCloseRequest = ::exitApplication,
        state = windowState,
        title = "CONNECT Island",
        undecorated = true, // FR-7.6: no title bar, no system buttons
        transparent = true,
        alwaysOnTop = true, // set once; never re-asserted in a loop
        resizable = false,
        focusable = false, // never steals keystrokes
        visible = !fullscreen,
    ) {
        val win = remember { Win32Island(window) }
        LaunchedEffect(Unit) {
            win.applyBaseStyle()
            println("island: exstyle=0x${win.exStyle()?.toUInt()?.toString(16)} (NOACTIVATE 0x8000000, TOOLWINDOW 0x80)")
            trackCursor(
                window, win,
                state = { islandState },
                onTick = { inside, now ->
                    controller.hover(inside, now)
                    islandState = controller.state(fleet.transfers.any { it.state in BUSY }, now)
                },
                onFullscreen = { fullscreen = it },
            )
        }
        ConnectTheme { IslandContent(fleet, islandState, controller) }
    }
}

/** The local API is the only door into the daemon (overview.md). Unreachable: keep showing, retry with backoff. */
private suspend fun pollFleet(publish: (Fleet) -> Unit) = withContext(Dispatchers.IO) {
    var client: ConnectClient? = null
    var backoff = FLEET_POLL_MILLIS
    while (true) {
        runCatching {
            val c = client ?: ConnectClient.fromHome(ConnectClient.defaultHome()).also { client = it }
            Fleet(c.devices().filter { it.paired }, c.transfers())
        }.onSuccess {
            publish(it)
            backoff = FLEET_POLL_MILLIS
        }.onFailure {
            client?.close()
            client = null
            publish(Fleet(null, emptyList()))
            backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MILLIS)
        }
        delay(backoff)
    }
}

/**
 * Follows the monitor holding the cursor (a vanished monitor falls back to the primary), hit-tests the cursor against
 * the capsule — its current target size anchored top-centre, the stub given room enough to be reached by throwing the
 * cursor at the top edge — and makes everything outside that region click-through.
 */
private suspend fun trackCursor(
    window: java.awt.Window,
    win: Win32Island,
    state: () -> IslandState,
    onTick: (inside: Boolean, nowMillis: Long) -> Unit,
    onFullscreen: (Boolean) -> Unit,
) {
    var tick = 0
    var screen: Rectangle? = null
    while (true) {
        MouseInfo.getPointerInfo()?.location?.let { p ->
            val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
            val here = env.screenDevices.map { it.defaultConfiguration.bounds }.firstOrNull { it.contains(p) }
                ?: env.defaultScreenDevice.defaultConfiguration.bounds
            if (here != screen) {
                screen = here
                window.setLocation(here.x + (here.width - window.width) / 2, here.y)
            }
            val s = state()
            val w = s.width.value.toInt()
            val h = maxOf(s.height.value.toInt(), ConnectTokens.Space.m.value.toInt())
            val cx = window.x + window.width / 2
            val inside = p.x in (cx - w / 2)..(cx + w / 2) && p.y in window.y..(window.y + h)
            win.setClickThrough(!inside)
            onTick(inside, System.currentTimeMillis())
        }
        if (tick++ % FULLSCREEN_POLL_EVERY == 0) onFullscreen(Win32Island.fullscreenAppRunning())
        delay(CURSOR_POLL_MILLIS)
    }
}

@Composable
private fun IslandContent(fleet: Fleet, islandState: IslandState, controller: IslandController) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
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
                IslandState.ACTIVE -> ActiveRow(fleet, onExpand = { controller.click() })
                IslandState.EXPANDED -> ExpandedPanel(fleet, onCollapse = { controller.collapseToStub() })
            }
        }
    }
}

private fun DeviceView.chip() = DeviceChipModel(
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
private fun CollapseArrow(onCollapse: () -> Unit) {
    Box(Modifier.clickable(role = Role.Button, onClickLabel = "Collapse", onClick = onCollapse).padding(ConnectTokens.Space.s)) {
        DotGlyph(Glyphs.CHEVRON_UP, color = ConnectTheme.palette.textSecondary)
    }
}

@Composable
private fun IdleRow(fleet: Fleet, onExpand: () -> Unit, onCollapse: () -> Unit) {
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
private fun ActiveRow(fleet: Fleet, onExpand: () -> Unit) {
    val t = fleet.transfers.firstOrNull { it.state in BUSY } ?: return
    Column(
        Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Expand", onClick = onExpand).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
    ) { TransferLine(t, fleet.devices) }
}

@Composable
private fun TransferLine(t: TransferDto, devices: List<DeviceView>?) {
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
private fun ExpandedPanel(fleet: Fleet, onCollapse: () -> Unit) {
    val type = ConnectTheme.type
    Column(Modifier.fillMaxSize().padding(ConnectTokens.Space.m), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText("CONNECT", style = type.label, modifier = Modifier.weight(1f))
            CollapseArrow(onCollapse)
        }
        val devices = fleet.devices
        when {
            devices == null -> BasicText("Daemon stopped. Start connectd and the Island reconnects by itself.", style = type.body)
            devices.isEmpty() -> BasicText("No devices yet. Pair one from the phone app or with connect pair.", style = type.body)
            else -> devices.forEach { DeviceChip(it.chip(), expanded = true) }
        }
        if (fleet.transfers.isNotEmpty()) {
            BasicText("TRANSFERS", style = type.label)
            fleet.transfers.take(TRANSFERS_SHOWN).forEach { TransferLine(it, devices) }
        }
    }
}
