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
import dev.connect.ui.desktop.app.AppPage
import dev.connect.ui.desktop.app.AppWindow
import dev.connect.ui.desktop.shell.ShellMenu
import dev.connect.ui.desktop.shell.sendChoose
import dev.connect.ui.desktop.shell.sendTo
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

internal val BUSY = setOf("ACTIVE", "OFFERED")
internal const val CURSOR_POLL_MILLIS = 30L
internal const val FLEET_POLL_MILLIS = 1_000L
internal const val BACKOFF_MAX_MILLIS = 5_000L
internal const val TOPMOST_CHECK_EVERY = 30 // cursor ticks, ~1 s
internal const val TRANSFERS_SHOWN = 3
internal const val BYTES_PER_MB = 1e6
internal const val PERCENT = 100
internal const val NOTICE_MILLIS = 5_000L
internal const val CELEBRATE_MILLIS = 3_500L
internal const val NEARBY_SHOWN = 2

private fun startPage(args: Array<String>): AppPage? = when {
    "--settings" in args -> AppPage.SETTINGS
    "--app" in args -> AppPage.FILES
    else -> null
}

fun main(args: Array<String>) {
    // Launch modes from Explorer's CONNECT menu (shell/ShellMenu.kt): they send, or pick, and exit — never an Island.
    args.valueAfter("--home")?.let { System.setProperty("connect.home", it) }
    args.valueAfter("--send-to")?.let { id -> args.lastOrNull()?.let { return sendTo(id, it) } }
    if ("--send" in args) args.lastOrNull()?.let { return sendChoose(it) }
    islandApp(args)
}

private fun Array<String>.valueAfter(flag: String): String? = indexOf(flag).takeIf { it >= 0 && it + 1 < size }?.let { this[it + 1] }

private fun islandApp(args: Array<String>) = application {
    // app-shell.md "The PC window": opens on Files; the Island's gear opens it on Settings.
    var appPage by remember { mutableStateOf(startPage(args)) }
    appPage?.let { AppWindow(it, onClose = { appPage = null }) }
    val controller = remember { IslandController() }
    var islandState by remember { mutableStateOf(IslandState.STUB) }

    val live = rememberLiveFleet()
    val fleet by live.fleet
    // Explorer's CONNECT menu names the two most likely devices; rewrite it when that pair changes.
    val menuDevices = fleet.devices?.let(ShellMenu::pick) // null: daemon unknown, leave the menu as it is
    LaunchedEffect(menuDevices) {
        val devices = fleet.devices ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { ShellMenu.sync(devices, ConnectClient.defaultHome().toAbsolutePath().toString()) }
    }
    val celebrate by live.celebrate
    val media = rememberLiveMedia(rememberCoroutineScope())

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
        alwaysOnTop = true, // and Win32Island.keepOnTop when something covers it (owner decision 2026-12-08)
        resizable = false,
        focusable = false, // never steals keystrokes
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
                    controller.attention(
                        when {
                            fleet.pairings.isNotEmpty() -> IslandState.EXPANDED
                            celebrate != null -> IslandState.ACTIVE
                            else -> null
                        },
                    )
                    // Busy = a transfer in flight, or music playing anywhere this PC can see (the notch shows it).
                    val playing = media.view.value.liveTrack(now) != null
                    islandState = controller.state(fleet.transfers.any { it.state in BUSY } || playing, now)
                },
            )
        }
        val extras = rememberIslandExtras(window, controller, live) { appPage = AppPage.SETTINGS }
        ConnectTheme { IslandContent(fleet, islandState, controller, extras, media) }
    }
}

/** Drop target, the notice line and the daemon actions — the Island's interactive half. */
@Composable
private fun rememberIslandExtras(window: java.awt.Window, controller: IslandController, live: LiveFleet, openSettings: () -> Unit): IslandExtras {
    val scope = rememberCoroutineScope()
    val zones = remember { DropZones() }
    var dragging by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) { if (notice != null) { delay(NOTICE_MILLIS); notice = null } }
    val drop = Modifier.islandDropTarget(
        window, zones, devices = { live.fleet.value.devices },
        onDragging = { dragging = it; controller.drag(it) },
        onDrop = { request ->
            if (request == null) {
                notice = "NOTHING TO SEND TO — DROP FILES ON A CONNECTED DEVICE"
                controller.click()
            } else {
                scope.send(request) { notice = it }
            }
        },
    )
    val actions = IslandActions(
        answer = { p, accept ->
            scope.api(if (accept) "PAIRING FAILED" else "COULDN'T CANCEL", { notice = it }) { it.confirm(p.id, sas = p.sas, accept = accept) }
        },
        pair = { d -> scope.api("PAIRING FAILED", { notice = it }) { c -> d.address?.let { c.pair(it) } } },
        openSettings = openSettings,
    )
    return IslandExtras(drop, zones, dragging, notice, live.celebrate.value, actions)
}

/**
 * Follows the monitor holding the cursor (a vanished monitor falls back to the primary), hit-tests the cursor against
 * the capsule — its current target size anchored top-centre, the stub given room enough to be reached by throwing the
 * cursor at the top edge — and makes everything outside that region click-through.
 */
internal suspend fun trackCursor(
    window: java.awt.Window,
    win: Win32Island,
    state: () -> IslandState,
    onTick: (inside: Boolean, nowMillis: Long) -> Unit,
) {
    var tick = 0
    var screen: Rectangle? = null
    var lastInside = false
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
            if (inside != lastInside) { debug("hit ${if (inside) "in" else "out"} at $p state=$s"); lastInside = inside }
            win.setClickThrough(!inside)
            onTick(inside, System.currentTimeMillis())
        }
        if (tick++ % TOPMOST_CHECK_EVERY == 0 && win.keepOnTop()) debug("raised above a covering window")
        delay(CURSOR_POLL_MILLIS)
    }
}
