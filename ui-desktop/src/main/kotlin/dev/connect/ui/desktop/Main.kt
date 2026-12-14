package dev.connect.ui.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import kotlinx.coroutines.delay

/** How often the stub re-checks whether a paused track has lingered long enough to fold away. */
private const val LINGER_CHECK_MS = 30_000L

/**
 * island-window.md: an undecorated, transparent, always-on-top window at the top centre that never takes focus. The
 * window is sized for the largest state; the capsule inside animates between states. WS_EX_NOACTIVATE is approximated
 * with a non-focusable AWT window — untested on Windows hardware.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() = application {
    val size = DpSize(ConnectTokens.Size.islandWidth, ConnectTokens.Size.islandExpandedHeight)
    val window = rememberWindowState(size = size, position = WindowPosition(Alignment.TopCenter))
    Window(
        onCloseRequest = ::exitApplication,
        state = window,
        title = "CONNECT",
        undecorated = true,
        transparent = true,
        alwaysOnTop = true,
        resizable = false,
        focusable = false,
    ) {
        val scope = rememberCoroutineScope()
        val controller = remember { IslandController(scope).also { it.start() } }
        val ui by controller.ui.collectAsState()
        val art by controller.art.collectAsState()
        val expanded by controller.expanded.collectAsState()
        var hovered by remember { mutableStateOf(false) }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) { while (true) { delay(LINGER_CHECK_MS); now = System.currentTimeMillis() } }
        ConnectTheme(dark = true) {
            Box(
                Modifier.fillMaxSize()
                    .onPointerEvent(PointerEventType.Enter) { hovered = true }
                    .onPointerEvent(PointerEventType.Exit) { hovered = false; controller.expand(false) },
                contentAlignment = Alignment.TopCenter,
            ) {
                Island(islandState(ui, hovered, expanded, now), ui, { h -> h?.let(art::get) }, System::currentTimeMillis, controller)
            }
        }
    }
}
