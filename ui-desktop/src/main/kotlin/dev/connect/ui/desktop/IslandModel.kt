package dev.connect.ui.desktop

import dev.connect.api.model.DeviceView
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.DeviceChipModel
import dev.connect.ui.tokens.IslandState
import dev.connect.ui.tokens.NowPlayingModel

/** Whether the Island can reach the daemon. */
enum class Link { CONNECTING, UP, DOWN }

/** Everything the Island draws — a pure value, so every state can be rendered in a test without a daemon. */
data class IslandUi(
    val link: Link = Link.CONNECTING,
    val admin: Boolean = false,
    val devices: List<DeviceChipModel> = emptyList(),
    val media: MediaView = MediaView.EMPTY,
) {
    val current: NowPlaying? get() = media.current

    /** Connected devices whose music we could see with one tap (admin only — grants issue from the admin). */
    val shareable: List<MediaPeer> get() = if (admin) media.peers.filter { !it.read } else emptyList()

    companion object {
        fun of(s: StateSnapshot, link: Link = Link.UP) = IslandUi(
            link = link,
            admin = s.node.admin,
            devices = s.devices.filter { it.paired }.map { it.chip() },
            media = MediaView.of(s),
        )
    }
}

fun DeviceView.chip() = DeviceChipModel(
    name = name, platform = platform, connected = connected, batteryPct = batteryPct, charging = charging == true,
    error = needsRepair, detail = path.takeIf { connected && it.isNotEmpty() },
)

/** The API's session in the shape the shared row draws. */
fun NowPlaying.model() = NowPlayingModel(
    title = headline,
    artist = artist,
    source = if (local) "$appName · this PC" else "$appName · $deviceName",
    playing = playing,
    positionMs = positionMs,
    durationMs = durationMs,
    asOfMs = asOfMs,
    rate = rate,
    canPrev = canPrev,
    canNext = canNext,
    canPlayPause = canPlayPause,
    controllable = controllable,
)

/** How long a paused track keeps the Island in Active before it folds back to the stub. */
const val PAUSED_LINGER_MS = 5 * 60_000L

/**
 * island-window.md: the stub at rest; Idle while hovered (or when there is something to say, like a stopped daemon);
 * Active for one live thing — the current track; Expanded when the user opens it.
 */
fun islandState(ui: IslandUi, hovered: Boolean, expanded: Boolean, nowMs: Long): IslandState {
    val c = ui.current
    val live = c != null && (c.playing || nowMs - c.lastActiveMs < PAUSED_LINGER_MS)
    val needsSaying = ui.link == Link.DOWN || (ui.link == Link.UP && ui.devices.isEmpty())
    return when {
        expanded && ui.link == Link.UP -> IslandState.EXPANDED
        needsSaying -> IslandState.IDLE
        live -> IslandState.ACTIVE
        hovered -> IslandState.IDLE
        else -> IslandState.STUB
    }
}
