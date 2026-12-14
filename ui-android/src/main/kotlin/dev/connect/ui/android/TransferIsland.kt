package dev.connect.ui.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import dev.connect.api.model.StateSnapshot
import dev.connect.api.model.TransferDto
import dev.connect.api.model.fraction
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.IslandCapsule
import dev.connect.ui.tokens.IslandState
import dev.connect.ui.tokens.MotionRole
import dev.connect.ui.tokens.TransferCrumb
import dev.connect.ui.tokens.TransferCrumbModel
import dev.connect.ui.tokens.motionSpec
import dev.connect.ui.tokens.motionSpecOf
import kotlinx.coroutines.delay

private const val LINGER_MILLIS = 1_500L
private const val PERCENT = 100
private val RUNNING = setOf("QUEUED", "OFFERED", "ACTIVE", "PAUSED")

/** app-shell.md "The Transfer Island": `FROM › TO`, the file, progress — the same content as the PC Island. */
internal fun TransferDto.crumb(state: StateSnapshot, more: Int): TransferCrumbModel {
    val peerName = state.devices.firstOrNull { it.id == peer }?.name ?: peer
    val out = direction == "OUT"
    val rate = Format.rate(rateBps).let { if (it.isEmpty()) "" else " · $it" }
    return TransferCrumbModel(
        from = if (out) "This device" else peerName,
        to = if (out) peerName else "This device",
        name = name,
        fraction = if (this.state == "COMPLETE") 1f else fraction,
        detail = when (this.state) {
            "COMPLETE" -> "Done"
            "FAILED" -> "Failed"
            else -> "${(fraction * PERCENT).toInt()}%$rate"
        },
        outgoing = out,
        failed = this.state == "FAILED",
        finished = this.state == "COMPLETE",
        more = more,
    )
}

/**
 * The phone's Transfer Island: a capsule at the top while anything moves, lingering [LINGER_MILLIS] on the last
 * transfer's outcome. Tapping it opens [onOpen] (Files).
 */
@Composable
fun TransferIsland(state: StateSnapshot, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val running = state.transfers.filter { it.state in RUNNING }
    var lastId by remember { mutableStateOf<String?>(null) }
    var lingering by remember { mutableStateOf(false) }
    val current = running.firstOrNull()?.transferId
    LaunchedEffect(current) { if (current != null) lastId = current }
    LaunchedEffect(running.isEmpty(), lastId) {
        if (running.isEmpty() && lastId != null) {
            lingering = true
            delay(LINGER_MILLIS)
            lingering = false
            lastId = null
        }
    }
    val shown = running.firstOrNull() ?: state.transfers.firstOrNull { it.transferId == lastId }.takeIf { lingering }
    val slide = motionSpecOf<IntOffset>(MotionRole.EMPHASIS)
    val fade = motionSpec(MotionRole.STANDARD)
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val room = maxWidth - ConnectTokens.Space.m * 2
        AnimatedVisibility(
            visible = shown != null,
            enter = slideInVertically(slide) { -it } + fadeIn(fade),
            exit = slideOutVertically(slide) { -it } + fadeOut(fade),
        ) {
            val t = shown ?: return@AnimatedVisibility
            IslandCapsule(IslandState.ACTIVE, dots = emptyList(), maxWidth = room) {
                Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Open files", onClick = onOpen).padding(ConnectTokens.Space.m)) {
                    TransferCrumb(t.crumb(state, (running.size - 1).coerceAtLeast(0)))
                }
            }
        }
    }
}
