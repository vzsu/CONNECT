package dev.connect.ui.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Path

/**
 * Feeds the Island from the local API: one snapshot, then the event stream — `media.changed` is applied in place
 * (it carries the whole media view), anything else triggers one coalesced snapshot refresh. Never polls.
 */
class IslandController(private val scope: CoroutineScope, private val home: Path = ConnectClient.defaultHome()) : IslandActions {
    private val _ui = MutableStateFlow(IslandUi())
    val ui: StateFlow<IslandUi> = _ui
    private val _art = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val art: StateFlow<Map<String, ImageBitmap>> = _art
    private val _expanded = MutableStateFlow(false)
    val expanded: StateFlow<Boolean> = _expanded

    @Volatile private var client: ConnectClient? = null
    private val fetching = HashSet<String>()
    private var refresh: Job? = null

    fun start(): Job = scope.launch {
        var backoff = MIN_BACKOFF_MS
        while (isActive) {
            val c = runCatching { ConnectClient.fromHome(home) }.getOrNull()
            if (c == null) {
                _ui.update { it.copy(link = Link.DOWN) }
            } else {
                client = c
                runCatching { follow(c) }
                client = null
                runCatching { c.close() }
                _ui.update { it.copy(link = Link.DOWN) }
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun follow(c: ConnectClient) {
        snapshot(c)
        c.events().collect { e ->
            if (e.topic == MediaView.EVENT) {
                setMedia(MediaView.from(e.data))
            } else if (refresh?.isActive != true) {
                refresh = scope.launch { delay(REFRESH_GAP_MS); runCatching { snapshot(c) } }
            }
        }
    }

    private suspend fun snapshot(c: ConnectClient) {
        val s = c.state()
        _ui.value = IslandUi.of(s)
        fetchArt(_ui.value.media)
    }

    private fun setMedia(m: MediaView) {
        _ui.update { it.copy(media = m) }
        fetchArt(m)
    }

    /** Artwork crosses the API once per image (by hash), when the daemon says it holds it. */
    private fun fetchArt(m: MediaView) {
        val c = client ?: return
        m.sessions.filter { it.artworkReady }.mapNotNull { it.artworkHash }.distinct()
            .filter { it !in _art.value && synchronized(fetching) { fetching.add(it) } }
            .forEach { h ->
                scope.launch {
                    val img = runCatching { c.mediaArt(h)?.let { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() } }.getOrNull()
                    if (img != null) _art.update { (it + (h to img)).entries.toList().takeLast(MAX_ART).associate { e -> e.toPair() } }
                    synchronized(fetching) { fetching.remove(h) }
                }
            }
    }

    override fun control(session: NowPlaying, action: String) {
        val c = client ?: return
        scope.launch { runCatching { c.mediaControl(action, device = session.device, sessionId = session.sessionId) } }
    }

    /** One tap: both devices may see and steer each other's music. */
    override fun share(peer: MediaPeer) {
        val c = client ?: return
        scope.launch {
            runCatching {
                c.mediaAccess(viewer = "self", owner = peer.device, read = true)
                c.mediaAccess(viewer = peer.device, owner = "self", read = true)
            }
        }
    }

    override fun startDaemon() {
        scope.launch { runCatching { ProcessBuilder("connect", "daemon", "start").inheritIO().start() } }
    }

    override fun expand(open: Boolean) {
        _expanded.value = open
    }

    private companion object {
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 15_000L
        const val REFRESH_GAP_MS = 150L
        const val MAX_ART = 16
    }
}
