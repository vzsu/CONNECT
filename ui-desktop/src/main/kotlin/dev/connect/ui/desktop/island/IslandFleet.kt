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
import dev.connect.api.model.fraction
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
import dev.connect.ui.tokens.TransferCrumbModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Rectangle

/** What the Island knows about the fleet. `devices == null`: the daemon is not reachable. */
internal data class Fleet(
    val devices: List<DeviceView>?,
    val transfers: List<TransferDto>,
    val nearby: List<DeviceView> = emptyList(),
    val pairings: List<PairingView> = emptyList(),
)

/** The fleet as last polled, and the device (if any) whose connected moment is playing. */
internal class LiveFleet(val fleet: State<Fleet>, val celebrate: State<DeviceView?>)

@Composable
internal fun rememberLiveFleet(): LiveFleet {
    val fleet = remember { mutableStateOf(Fleet(null, emptyList())) }
    val celebrate = remember { mutableStateOf<DeviceView?>(null) }
    LaunchedEffect(Unit) {
        var wasConnected: Set<String>? = null
        pollFleet { next ->
            // A device that was not connected on the previous poll and is now: play the connected moment once.
            val now = next.devices?.filter { it.connected }?.map { it.id }?.toSet()
            val before = wasConnected
            if (now != null && before != null) next.devices.firstOrNull { it.id in now - before }?.let { celebrate.value = it }
            if (now != null) wasConnected = now
            fleet.value = next
        }
    }
    LaunchedEffect(celebrate.value) { if (celebrate.value != null) { delay(CELEBRATE_MILLIS); celebrate.value = null } }
    return remember { LiveFleet(fleet, celebrate) }
}

/** The local API is the only door into the daemon (overview.md). Unreachable: keep showing, retry with backoff. */
internal suspend fun pollFleet(publish: (Fleet) -> Unit) = withContext(Dispatchers.IO) {
    var client: ConnectClient? = null
    var backoff = FLEET_POLL_MILLIS
    while (true) {
        runCatching {
            val c = client ?: ConnectClient.fromHome(ConnectClient.defaultHome()).also { client = it }
            val all = c.devices()
            Fleet(
                devices = all.filter { it.paired },
                transfers = c.transfers(),
                nearby = all.filter { !it.paired && it.discovered && it.address != null },
                pairings = c.pairings(),
            )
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

/** app-shell.md Transfer Island: `This PC › Redmi Pad SE` for outgoing, the reverse for incoming. */
internal fun TransferDto.crumb(devices: List<DeviceView>?, more: Int = 0): TransferCrumbModel {
    val peerName = devices?.firstOrNull { it.id == peer }?.name ?: peer
    val out = direction == "OUT"
    val pct = (fraction * PERCENT).toInt()
    val rate = if (rateBps > 0) " · ${"%.1f".format(rateBps / BYTES_PER_MB)} MB/s" else ""
    return TransferCrumbModel(
        from = if (out) "This PC" else peerName,
        to = if (out) peerName else "This PC",
        name = name,
        fraction = fraction,
        detail = "$pct%$rate",
        outgoing = out,
        failed = state == "FAILED",
        finished = state == "COMPLETE",
        more = more,
    )
}
