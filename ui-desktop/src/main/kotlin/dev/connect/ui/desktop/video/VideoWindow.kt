package dev.connect.ui.desktop.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import dev.connect.ui.desktop.app.Body
import dev.connect.ui.desktop.app.Label
import dev.connect.ui.desktop.app.Mono
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.ProgressPill
import kotlinx.coroutines.delay
import java.io.File

private const val POLL_MILLIS = 250L
private const val STEP_MILLIS = 10_000L
private const val MS_PER_S = 1000L
private const val S_PER_MIN = 60L
private const val WIDTH_RATIO = 1.6f
private const val HEIGHT_RATIO = 1.0f

/**
 * app-shell.md "Video": a borderless dark window around VLC's output. Space plays/pauses, ← → jump 10 s,
 * F or a double-click toggles full screen, Esc closes. The controls are ours; VLC only draws frames.
 */
@Composable
fun VideoWindow(path: String, onClose: () -> Unit) {
    val state = rememberWindowState(
        size = DpSize(ConnectTokens.Size.contentMax * WIDTH_RATIO, ConnectTokens.Size.contentMax * HEIGHT_RATIO),
        position = WindowPosition(Alignment.Center),
    )
    val player = remember(path) { runCatching { VideoPlayer(path) } }
    DisposableEffect(player) { onDispose { player.getOrNull()?.close() } }
    val full = { state.placement = if (state.placement == WindowPlacement.Fullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen }
    Window(
        onCloseRequest = onClose,
        state = state,
        title = File(path).name,
        undecorated = true,
        onPreviewKeyEvent = { e ->
            val p = player.getOrNull()
            if (e.type != KeyEventType.KeyDown || p == null) return@Window false
            when (e.key) {
                Key.Spacebar -> p.toggle()
                Key.DirectionRight -> p.seek(p.timeMs + STEP_MILLIS)
                Key.DirectionLeft -> p.seek(p.timeMs - STEP_MILLIS)
                Key.F -> full()
                Key.Escape -> onClose()
                else -> return@Window false
            }
            true
        },
    ) {
        ConnectTheme {
            Column(Modifier.fillMaxSize().background(ConnectTheme.palette.ink)) {
                WindowDraggableArea(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(ConnectTokens.Space.s), verticalAlignment = Alignment.CenterVertically) {
                        Label(File(path).name, Modifier.weight(1f))
                        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Close", onClick = onClose).padding(ConnectTokens.Space.xs)) {
                            DotGlyph(Glyphs.CROSS, contentDescription = "Close")
                        }
                    }
                }
                player.fold(
                    onSuccess = { Playback(it, full) },
                    onFailure = { Box(Modifier.fillMaxSize().padding(ConnectTokens.Space.l)) { Body(it.message ?: "Can't play this file.", alert = true) } },
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.Playback(p: VideoPlayer, full: () -> Unit) {
    var time by remember { mutableLongStateOf(0L) }
    var length by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    LaunchedEffect(p) {
        p.onClick = { n -> if (n >= 2) full() else p.toggle() }
        delay(POLL_MILLIS) // the canvas needs a native window before VLC can draw into it
        p.attachAndPlay()
        while (true) {
            time = p.timeMs; length = p.lengthMs; playing = p.playing
            delay(POLL_MILLIS)
        }
    }
    SwingPanel(
        factory = { p.canvas },
        modifier = Modifier.weight(1f).fillMaxWidth(),
    )
    Row(
        Modifier.fillMaxWidth().padding(ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        Box(
            Modifier.size(ConnectTokens.Size.control).clickable(role = Role.Button, onClickLabel = if (playing) "Pause" else "Play") { p.toggle() },
            contentAlignment = Alignment.Center,
        ) {
            DotGlyph(if (playing) Glyphs.PAUSE else Glyphs.PLAY, contentDescription = if (playing) "Pause" else "Play")
        }
        Mono(clock(time))
        Box(
            Modifier.weight(1f).height(ConnectTokens.Size.control).pointerInput(length) {
                detectTapGestures { o -> if (length > 0) p.seek((o.x / size.width * length).toLong()) }
            },
            contentAlignment = Alignment.Center,
        ) { ProgressPill(if (length > 0) time.toFloat() / length else 0f, contentDescription = "Seek") }
        Mono(clock(length))
    }
}

private fun clock(ms: Long): String {
    val s = ms / MS_PER_S
    val h = s / (S_PER_MIN * S_PER_MIN)
    val m = s / S_PER_MIN % S_PER_MIN
    return if (h > 0) "%d:%02d:%02d".format(h, m, s % S_PER_MIN) else "%d:%02d".format(m, s % S_PER_MIN)
}
