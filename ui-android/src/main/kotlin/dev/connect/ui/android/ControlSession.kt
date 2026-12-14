package dev.connect.ui.android

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.style.TextAlign
import dev.connect.api.client.InputPipe
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val GAIN = 1.6f // dp of finger travel → px of cursor; Windows acceleration adds the rest
private const val SCROLL_STEP_DP = 24f // two-finger travel per wheel notch
private const val TAP_MILLIS = 250L
private const val NFR1_MICROS = 25_000L * 2 // budget is one-way; the chip shows round trip

/** One frame's worth of motion. */
internal data class Drained(val dx: Float, val dy: Float, val sx: Float, val sy: Float) {
    val moved get() = dx != 0f || dy != 0f
    val scrolled get() = sx != 0f || sy != 0f
}

/**
 * Latest-wins motion (app-shell.md "Latency budget"): finger deltas fold into one accumulator — O(1), no queue —
 * and the session flushes it once per display frame. Discrete events (clicks, keys) queue in order.
 */
internal class InputAccumulator {
    private var dx = 0f
    private var dy = 0f
    private var sx = 0f
    private var sy = 0f

    @Synchronized fun move(x: Float, y: Float) { dx += x; dy += y }
    @Synchronized fun scroll(x: Float, y: Float) { sx += x; sy += y }

    /** Takes what built up since the last frame; zeros mean "nothing to send". */
    @Synchronized fun drain(): Drained = Drained(dx, dy, sx, sy).also { dx = 0f; dy = 0f; sx = 0f; sy = 0f }
}

/** Opens the pipe for the screen's lifetime; flushes motion every frame and forwards discrete events in order. */
@Composable
internal fun rememberControlSession(id: String, controller: ConnectController): ControlSession {
    val session = remember(id) { ControlSession(InputAccumulator(), Channel(Channel.UNLIMITED)) }
    LaunchedEffect(id) {
        // Reconnects for as long as the screen is open: a daemon still starting, a Wi-Fi blip or a restarted service
        // must never leave a dead trackpad behind.
        var wait = RETRY_FIRST_MILLIS
        while (true) {
            controller.input(id) {
                val pipe = this
                session.live = true
                wait = RETRY_FIRST_MILLIS
                session.acc.drain() // motion made while disconnected is stale: drop it, don't jump
                coroutineScope {
                    launch { for (e in session.events) pipe.e() }
                    while (true) {
                        withFrameNanos { }
                        val d = session.acc.drain()
                        if (d.moved) pipe.move(d.dx, d.dy)
                        if (d.scrolled) pipe.scroll(d.sx, d.sy)
                    }
                }
            }
            session.live = false
            delay(wait)
            wait = (wait * 2).coerceAtMost(RETRY_MAX_MILLIS)
        }
    }
    LaunchedEffect(id) {
        while (true) { session.targetReady = controller.inputReady(id); delay(STATUS_POLL_MILLIS) }
    }
    return session
}

/** A live Controls session: where gestures go, and what the header shows about the link. */
internal class ControlSession(val acc: InputAccumulator, val events: Channel<suspend InputPipe.() -> Unit>) {
    var live by mutableStateOf(false)
    var targetReady by mutableStateOf<Boolean?>(null)
}

private const val RETRY_FIRST_MILLIS = 300L
private const val RETRY_MAX_MILLIS = 3_000L
private const val STATUS_POLL_MILLIS = 1_000L

/** The header every Controls session shares: back, the device, and its live round trip. */
@Composable
internal fun SessionHeader(id: String, state: StateSnapshot, session: ControlSession, back: () -> Unit) {
    val d = state.devices.firstOrNull { it.id == id }
    Row(Modifier.fillMaxWidth().padding(horizontal = ConnectTokens.Space.m), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { BackRow(d?.name ?: "Device", back) }
        val rtt = d?.rttMicros ?: 0
        when {
            !session.live || d?.connected != true -> Body("Reconnecting…", alert = true)
            else -> {
                if (rtt > 0) Mono(Format.micros(rtt), Modifier.padding(start = ConnectTokens.Space.s))
                if (rtt > NFR1_MICROS) Body(" slow", alert = true)
            }
        }
    }
    if (session.targetReady == false) {
        Box(Modifier.padding(horizontal = ConnectTokens.Space.m)) {
            Card(alert = true) {
                Body(
                    "${d?.name ?: "That device"} isn't applying your input: CONNECT control is off there. " +
                        "On it, open Controls → Allow control of this phone → Turn on.",
                )
            }
        }
    }
}

/**
 * app-shell.md MOUSE: the whole surface is a trackpad. One finger moves; tap clicks; two-finger tap right-clicks;
 * two-finger drag scrolls. L and R below hold buttons for drags.
 */
@Composable
fun TrackpadScreen(id: String, state: StateSnapshot, controller: ConnectController, back: () -> Unit) {
    val session = rememberControlSession(id, controller)
    val acc = session.acc
    val events = session.events
    val density = LocalDensity.current.density
    val slop = LocalViewConfiguration.current.touchSlop
    Column(Modifier.fillMaxSize()) {
        SessionHeader(id, state, session, back)
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(ConnectTokens.Space.m)
                .clip(RoundedCornerShape(ConnectTokens.Radius.card)).background(ConnectTheme.palette.surface)
                .pointerInput(id) { trackpadGestures(acc, events, density, slop) },
            contentAlignment = Alignment.Center,
        ) {
            Body("One finger moves · tap clicks\nTwo fingers scroll · two-finger tap right-clicks", secondary = true, align = TextAlign.Center)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = ConnectTokens.Space.m).padding(bottom = ConnectTokens.Space.m),
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        ) {
            HoldButton("L", Modifier.weight(1f)) { down -> events.trySend { button(0, down) } }
            HoldButton("R", Modifier.weight(1f)) { down -> events.trySend { button(1, down) } }
        }
    }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.trackpadGestures(
    acc: InputAccumulator,
    events: Channel<suspend InputPipe.() -> Unit>,
    density: Float,
    slop: Float,
) = awaitEachGesture {
    val first = awaitFirstDown(requireUnconsumed = false)
    val start = first.uptimeMillis
    var travelled = 0f
    var maxFingers = 1
    var end = start
    var last = mutableMapOf(first.id to first.position)
    while (true) {
        val ev = awaitPointerEvent()
        end = ev.changes.firstOrNull()?.uptimeMillis ?: end
        val pressed = ev.changes.filter { it.pressed }
        maxFingers = maxOf(maxFingers, pressed.size)
        val moved = pressed.mapNotNull { c -> last[c.id]?.let { c.position - it } }
        if (moved.isNotEmpty()) {
            val avg = moved.fold(Offset.Zero) { a, b -> a + b } / moved.size.toFloat()
            travelled += avg.getDistance()
            if (pressed.size >= 2) {
                acc.scroll(-avg.x / (SCROLL_STEP_DP * density), -avg.y / (SCROLL_STEP_DP * density))
            } else {
                acc.move(avg.x / density * GAIN, avg.y / density * GAIN)
            }
        }
        ev.changes.forEach(PointerInputChange::consume)
        last = pressed.associate { it.id to it.position }.toMutableMap()
        if (pressed.isEmpty()) break
    }
    if (travelled < slop && end - start < TAP_MILLIS) {
        val button = if (maxFingers >= 2) 1 else 0
        events.trySend { button(button, true); button(button, false) }
    }
}

/** A pill that reports press and release, for holding a mouse button through a drag. */
@Composable
internal fun HoldButton(text: String, modifier: Modifier = Modifier, onHold: (Boolean) -> Unit) {
    var down by remember { mutableStateOf(false) }
    val p = ConnectTheme.palette
    Box(
        modifier.height(ConnectTokens.Size.control).clip(RoundedCornerShape(ConnectTokens.Radius.pill))
            .background(if (down) p.surfaceHigh else p.surface)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    down = true; onHold(true)
                    do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed })
                    down = false; onHold(false)
                }
            },
        contentAlignment = Alignment.Center,
    ) { BasicText(text, style = ConnectTheme.type.label.copy(color = p.textPrimary)) }
}
