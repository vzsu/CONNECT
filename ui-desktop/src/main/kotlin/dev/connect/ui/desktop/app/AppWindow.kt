package dev.connect.ui.desktop.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import dev.connect.api.model.DeviceView
import dev.connect.ui.desktop.control.ControlPadWindow
import dev.connect.ui.desktop.video.ImageViewerWindow
import dev.connect.ui.desktop.video.VideoWindow
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.GlyphPattern
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.NavDestination
import dev.connect.ui.tokens.Sidebar
import dev.connect.ui.tokens.SidebarItem
import kotlinx.coroutines.delay
import java.awt.Cursor

private const val WIDTH_RATIO = 1.75f
private const val HEIGHT_RATIO = 1.25f
private const val NOTICE_MILLIS = 6_000L

private const val SCREEN_SHARE = 0.85f

/** Never larger than [SCREEN_SHARE] of the usable screen (taskbar excluded), so every edge and control is reachable. */
private fun fitScreen(wanted: DpSize): DpSize {
    val env = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
    // maximumWindowBounds is in device pixels here; the default transform's scale (1.25 at 125 %) turns it into dp.
    val scale = env.defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX.toFloat().coerceAtLeast(1f)
    val area = env.maximumWindowBounds
    val w = (area.width / scale * SCREEN_SHARE).dp
    val h = (area.height / scale * SCREEN_SHARE).dp
    return DpSize(minOf(wanted.width, w), minOf(wanted.height, h))
}

private fun AppPage.destination(): NavDestination? = NavDestination.entries.firstOrNull { it.name == name }

/**
 * app-shell.md "The PC window": undecorated, drawn entirely on ink — no Windows caption, no white bar. Our own drag
 * strip moves it (double-click maximises), three dot-glyph controls minimise / maximise / close, and the right and
 * bottom edges resize. Closing hides it; the Island and the daemon keep running.
 */
@Composable
fun AppWindow(start: AppPage, onClose: () -> Unit) {
    val state = rememberWindowState(
        size = fitScreen(DpSize(ConnectTokens.Size.contentMax * WIDTH_RATIO, ConnectTokens.Size.contentMax * HEIGHT_RATIO)),
        position = WindowPosition(Alignment.Center),
    )
    Window(onCloseRequest = onClose, state = state, title = "CONNECT", undecorated = true, resizable = true) {
        LaunchedEffect(Unit) { window.toFront(); window.requestFocus() }
        ConnectTheme {
            var page by remember(start) { mutableStateOf(start) }
            Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink)) {
                Column(Modifier.fillMaxSize()) {
                    TitleStrip(state, onClose)
                    AppBody(page) { page = it }
                }
                ResizeEdges(state)
            }
        }
    }
}

@Composable
private fun AppBody(page: AppPage, select: (AppPage) -> Unit) {
    val data by rememberAppData()
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) { if (notice != null) { delay(NOTICE_MILLIS); notice = null } }
    val actions = Actions(rememberCoroutineScope()) { notice = it }
    val snapshot = data.state
    var video by remember { mutableStateOf<String?>(null) }
    video?.let { VideoWindow(it) { video = null } }
    var driving by remember { mutableStateOf<DeviceView?>(null) }
    var photos by remember { mutableStateOf<Pair<List<FileTileModel>, Int>?>(null) }
    photos?.let { (list, i) -> ImageViewerWindow(list, i) { photos = null } }
    driving?.let { d -> ControlPadWindow(d.id, d.name) { driving = null } }
    Row(Modifier.fillMaxSize()) {
        Sidebar(
            deviceName = snapshot?.node?.name ?: "CONNECT",
            deviceGlyph = Glyphs.LAPTOP,
            selected = page.destination(),
            onSelect = { d -> select(AppPage.valueOf(d.name)) },
        ) {
            SidebarItem("Settings", Glyphs.GEAR, page == AppPage.SETTINGS) { select(AppPage.SETTINGS) }
            if (snapshot?.node?.admin == true) SidebarItem("Admin", Glyphs.LOCK, page == AppPage.ADMIN) { select(AppPage.ADMIN) }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when {
                snapshot == null -> Page("CONNECT", "Daemon unreachable") {
                    Card(alert = true) { Body("The daemon isn't running. Start connectd; this window reconnects by itself.") }
                }
                else -> PageContent(page, snapshot, data, actions, notice, Openers({ video = it }, { driving = it }, { list, i -> photos = list to i }))
            }
        }
    }
}

/** The strip across the top: drag to move, double-click to maximise, our own window controls on the right. */
@Composable
private fun FrameWindowScope.TitleStrip(state: WindowState, onClose: () -> Unit) {
    val maximise = {
        state.placement = if (state.placement == WindowPlacement.Maximized) WindowPlacement.Floating else WindowPlacement.Maximized
    }
    Row(
        Modifier.fillMaxWidth().height(ConnectTokens.Size.control).background(ConnectTheme.palette.surface),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WindowDraggableArea(Modifier.weight(1f).fillMaxHeight()) {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onDoubleTap = { maximise() }) }
                    .padding(horizontal = ConnectTokens.Space.m),
                contentAlignment = Alignment.CenterStart,
            ) {
                Label("CONNECT")
            }
        }
        WindowButton(Glyphs.MINUS, "Minimise") { state.isMinimized = true }
        WindowButton(Glyphs.SQUARE, if (state.placement == WindowPlacement.Maximized) "Restore" else "Maximise", onClick = maximise)
        WindowButton(Glyphs.CROSS, "Close", danger = true, onClick = onClose)
    }
}

@Composable
private fun WindowButton(glyph: GlyphPattern, label: String, danger: Boolean = false, onClick: () -> Unit) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val p = ConnectTheme.palette
    Box(
        Modifier.size(ConnectTokens.Size.control).hoverable(hover)
            .background(if (hovered) p.surfaceHigh else p.surface)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { DotGlyph(glyph, color = if (hovered && danger) p.accent else p.textSecondary, contentDescription = label) }
}

/** Undecorated windows have no system border to grab, so the right and bottom edges (and the corner) resize. */
@Composable
private fun BoxScope.ResizeEdges(state: WindowState) {
    val density = LocalDensity.current.density
    fun Modifier.resize(dx: Boolean, dy: Boolean, cursor: Int) = pointerHoverIcon(PointerIcon(Cursor(cursor))).pointerInput(dx, dy) {
        detectDragGestures { change, drag ->
            change.consume()
            val s = state.size
            val w = if (dx) (s.width + (drag.x / density).dp).coerceAtLeast(ConnectTokens.Size.contentMax) else s.width
            val h = if (dy) (s.height + (drag.y / density).dp).coerceAtLeast(ConnectTokens.Size.islandExpandedHeight) else s.height
            state.size = DpSize(w, h)
        }
    }
    val edge = ConnectTokens.Space.xs
    Box(Modifier.align(Alignment.CenterEnd).width(edge).fillMaxHeight().resize(dx = true, dy = false, Cursor.E_RESIZE_CURSOR))
    Box(Modifier.align(Alignment.BottomCenter).height(edge).fillMaxWidth().resize(dx = false, dy = true, Cursor.S_RESIZE_CURSOR))
    Box(Modifier.align(Alignment.BottomEnd).size(ConnectTokens.Space.m).resize(dx = true, dy = true, Cursor.SE_RESIZE_CURSOR))
}

/** A page: label, title, then its content in a scrolling column of contentMax width. */
@Composable
internal fun Page(label: String, title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.l),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        Column {
            Label(label)
            Title(title)
        }
        content()
    }
}
