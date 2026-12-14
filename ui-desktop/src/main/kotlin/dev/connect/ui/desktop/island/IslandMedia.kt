package dev.connect.ui.desktop.island

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.NowPlayingModel
import dev.connect.ui.tokens.NowPlayingRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How long a paused track keeps the Island Active before it folds back (the music stopped, the notch goes quiet). */
internal const val PAUSED_LINGER_MILLIS = 5 * 60_000L
private const val MAX_ART = 16

/**
 * What plays on this PC and on every device that shares with it. Unlike the fleet (polled), media follows the
 * `media.changed` event stream: one snapshot, then the whole view on every change, so the playhead never waits on a
 * poll — it is extrapolated locally from (position, time) by [NowPlayingRow].
 */
internal class LiveMedia(
    val view: State<MediaView>,
    val art: State<Map<String, ImageBitmap>>,
    val admin: State<Boolean>,
    private val client: State<ConnectClient?>,
    private val scope: CoroutineScope,
) {
    fun control(session: NowPlaying, action: String) = withClient { it.mediaControl(action, device = session.device, sessionId = session.sessionId) }

    /** One tap, both ways: this PC and [peer] may each see and steer what plays on the other. Admin only. */
    fun share(peer: MediaPeer) = withClient {
        it.mediaAccess(viewer = "self", owner = peer.device, read = true)
        it.mediaAccess(viewer = peer.device, owner = "self", read = true)
    }

    private fun withClient(block: suspend (ConnectClient) -> Unit) {
        val c = client.value ?: return
        scope.launch(Dispatchers.IO) { runCatching { block(c) } }
    }
}

/** The track the Island shows, while it is live: playing, or paused less than [PAUSED_LINGER_MILLIS] ago. */
internal fun MediaView.liveTrack(nowMillis: Long): NowPlaying? =
    current?.takeIf { it.playing || nowMillis - it.lastActiveMs < PAUSED_LINGER_MILLIS }

/** Connected devices whose music this PC could see with one tap. */
internal fun MediaView.shareable(admin: Boolean): List<MediaPeer> = if (admin) peers.filter { !it.read } else emptyList()

internal fun NowPlaying.model() = NowPlayingModel(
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

@Composable
internal fun rememberLiveMedia(scope: CoroutineScope): LiveMedia {
    val view = remember { mutableStateOf(MediaView.EMPTY) }
    val art = remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    val admin = remember { mutableStateOf(false) }
    val client = remember { mutableStateOf<ConnectClient?>(null) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            var backoff = FLEET_POLL_MILLIS
            while (true) {
                runCatching {
                    ConnectClient.fromHome(ConnectClient.defaultHome()).use { c ->
                        client.value = c
                        admin.value = c.node().admin
                        val show: suspend (MediaView) -> Unit = { m -> view.value = m; fetchArt(c, m, art) }
                        show(c.media())
                        backoff = FLEET_POLL_MILLIS
                        c.events(MediaView.EVENT).collect { show(MediaView.from(it.data)) }
                    }
                }
                client.value = null
                view.value = MediaView.EMPTY
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MILLIS)
            }
        }
    }
    return remember { LiveMedia(view, art, admin, client, scope) }
}

/** Artwork crosses the API once per image, by hash, when the daemon says it holds it. */
private suspend fun fetchArt(c: ConnectClient, m: MediaView, art: androidx.compose.runtime.MutableState<Map<String, ImageBitmap>>) {
    m.sessions.filter { it.artworkReady }.mapNotNull { it.artworkHash }.distinct().filter { it !in art.value }.forEach { h ->
        val img = runCatching { c.mediaArt(h)?.let { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() } }.getOrNull()
        if (img != null) art.value = (art.value + (h to img)).entries.toList().takeLast(MAX_ART).associate { it.toPair() }
    }
}

/** A transfer in flight comes first; otherwise the music that made the Island active. */
@Composable
internal fun ActiveContent(fleet: Fleet, media: LiveMedia, onExpand: () -> Unit) {
    val track = media.view.value.liveTrack(System.currentTimeMillis())
    if (fleet.transfers.none { it.state in BUSY } && track != null) NowPlayingActive(track, media, onExpand) else ActiveRow(fleet, onExpand)
}

/** Active, when music is the live thing: the shared now-playing row, sized for the 88 px capsule. */
@Composable
internal fun NowPlayingActive(track: NowPlaying, media: LiveMedia, onExpand: () -> Unit) {
    Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Expand", onClick = onExpand).padding(ConnectTokens.Space.m)) {
        NowPlayingLine(track, media)
    }
}

@Composable
internal fun NowPlayingLine(track: NowPlaying, media: LiveMedia) {
    NowPlayingRow(
        model = track.model(),
        art = track.artworkHash?.let { media.art.value[it] },
        clock = System::currentTimeMillis,
        onPrev = { media.control(track, "prev") },
        onToggle = { media.control(track, "toggle") },
        onNext = { media.control(track, "next") },
    )
}

/** Expanded: the current track, the other players (at most two more), and one-tap sharing per connected device. */
@Composable
internal fun PanelMedia(media: LiveMedia) {
    val view = media.view.value
    val type = ConnectTheme.type
    view.current?.let { NowPlayingLine(it, media) }
    view.sessions.filter { s -> s.device != view.current?.device || s.sessionId != view.current?.sessionId }.take(2).forEach { s ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            DotGlyph(if (s.playing) Glyphs.PLAY else Glyphs.PAUSE, color = ConnectTheme.palette.textSecondary)
            BasicText(s.headline, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            BasicText(s.model().source.uppercase(), style = type.label, maxLines = 1)
        }
    }
    view.shareable(media.admin.value).take(1).forEach { p ->
        ActionPill("Show what's playing on ${p.name}", { media.share(p) }, glyph = Glyphs.MUSIC, compact = true, modifier = Modifier.fillMaxWidth())
    }
}
