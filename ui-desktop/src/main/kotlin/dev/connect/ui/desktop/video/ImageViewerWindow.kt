package dev.connect.ui.desktop.video

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import dev.connect.ui.desktop.app.Label
import dev.connect.ui.desktop.app.PcThumbnails
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.Glyphs

private const val VIEW_PX = 1600 // shorter side; a 4K screen at fit-to-window never needs more
private const val MAX_ZOOM = 8f
private const val WHEEL_STEP = 1.15f
private const val WIDTH_RATIO = 1.6f

/**
 * app-shell.md "Files → viewer" on the PC: a borderless dark window. ← → step through the photos, the wheel zooms,
 * drag pans, double-click fits, F or Enter fills the screen, Esc closes.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ImageViewerWindow(photos: List<FileTileModel>, start: Int, onClose: () -> Unit) {
    val state = rememberWindowState(
        size = DpSize(ConnectTokens.Size.contentMax * WIDTH_RATIO, ConnectTokens.Size.contentMax),
        position = WindowPosition(Alignment.Center),
    )
    var index by remember { mutableIntStateOf(start.coerceIn(0, photos.lastIndex)) }
    val view = remember { ZoomState() }
    fun go(step: Int) { index = (index + step).mod(photos.size); view.reset() }
    val full = { state.placement = if (state.placement == WindowPlacement.Fullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen }
    val item = photos[index]
    Window(
        onCloseRequest = onClose,
        state = state,
        title = item.name,
        undecorated = true,
        onPreviewKeyEvent = { e -> e.type == KeyEventType.KeyDown && keys(e.key, ::go, full, onClose) },
    ) {
        ConnectTheme {
            Column(Modifier.fillMaxSize().background(ConnectTheme.palette.ink)) {
                WindowDraggableArea(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(ConnectTokens.Space.s), verticalAlignment = Alignment.CenterVertically) {
                        Label("${item.name} · ${item.date} · ${item.size} · ${index + 1} / ${photos.size}", Modifier.weight(1f))
                        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Close", onClick = onClose).padding(ConnectTokens.Space.xs)) {
                            DotGlyph(Glyphs.CROSS, contentDescription = "Close")
                        }
                    }
                }
                PhotoStage(item, photos.size > 1, view, ::go)
            }
        }
    }
}

private fun keys(key: Key, go: (Int) -> Unit, full: () -> Unit, close: () -> Unit): Boolean {
    when (key) {
        Key.DirectionRight -> go(1)
        Key.DirectionLeft -> go(-1)
        Key.F, Key.Enter -> full()
        Key.Escape -> close()
        else -> return false
    }
    return true
}

/** Zoom and pan of the photo on screen; reset when the photo changes. */
private class ZoomState {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    fun reset() { scale = 1f; offset = Offset.Zero }
    fun wheel(dy: Float) {
        scale = (if (dy < 0) scale * WHEEL_STEP else scale / WHEEL_STEP).coerceIn(1f, MAX_ZOOM)
        if (scale == 1f) offset = Offset.Zero
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.PhotoStage(item: FileTileModel, many: Boolean, view: ZoomState, go: (Int) -> Unit) {
    val image by produceState<ImageBitmap?>(null, item.location) { value = item.location?.let { PcThumbnails.loadLarge(it, VIEW_PX) } }
    Box(
        Modifier.weight(1f).fillMaxWidth()
            .onPointerEvent(PointerEventType.Scroll) { ev -> view.wheel(ev.changes.firstOrNull()?.scrollDelta?.y ?: 0f) }
            .pointerInput(Unit) { detectDragGestures { c, d -> c.consume(); if (view.scale > 1f) view.offset += d } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { view.reset() }) },
        contentAlignment = Alignment.Center,
    ) {
        val img = image
        if (img == null) {
            DotGlyph(Glyphs.FILE, dotSize = ConnectTokens.Size.glyphDotLarge)
        } else {
            Image(
                img,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = view.scale; scaleY = view.scale; translationX = view.offset.x; translationY = view.offset.y
                },
            )
        }
        if (many) {
            NavZone(Glyphs.CHEVRON_LEFT, "Previous", Modifier.align(Alignment.CenterStart)) { go(-1) }
            NavZone(Glyphs.CHEVRON_RIGHT, "Next", Modifier.align(Alignment.CenterEnd)) { go(1) }
        }
    }
}

@Composable
private fun NavZone(glyph: dev.connect.ui.tokens.GlyphPattern, label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.padding(ConnectTokens.Space.m).clickable(role = Role.Button, onClickLabel = label, onClick = onClick).padding(ConnectTokens.Space.s)) {
        DotGlyph(glyph, contentDescription = label)
    }
}
