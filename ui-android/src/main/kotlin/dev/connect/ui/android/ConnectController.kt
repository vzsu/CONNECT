package dev.connect.ui.android

import androidx.compose.ui.graphics.ImageBitmap
import dev.connect.api.client.ApiException
import dev.connect.api.client.ConnectClient
import dev.connect.api.client.DaemonUnreachable
import dev.connect.api.client.SlowConsumer
import dev.connect.api.client.TokenUnavailable
import dev.connect.api.model.LatencyView
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.api.model.StateSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path

/** Live numbers from `files.progress` between snapshots. */
data class Progress(val bytes: Long, val total: Long, val rateBps: Long)

sealed interface Link {
    data object Connecting : Link
    /** No api.port / nothing listening: the service is stopped, paused or still starting. */
    data object DaemonDown : Link
    data class Denied(val reason: String) : Link
    data object Up : Link
}

/**
 * The screens' single source of truth, fed only by the local API: one `GET /v1/state` snapshot, refreshed when the
 * event stream says something changed, plus `files.progress` applied live. Reconnects by itself — the daemon may
 * restart on another port (it rewrites api.port), be paused, or not be up yet when the activity opens.
 */
class ConnectController(private val home: () -> Path, private val scope: CoroutineScope) {
    private val _link = MutableStateFlow<Link>(Link.Connecting)
    val link: StateFlow<Link> = _link
    private val _state = MutableStateFlow<StateSnapshot?>(null)
    val state: StateFlow<StateSnapshot?> = _state
    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress: StateFlow<Map<String, Progress>> = _progress
    private val _latency = MutableStateFlow<Map<String, LatencyView>>(emptyMap())
    val latency: StateFlow<Map<String, LatencyView>> = _latency
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** One-line errors for the user ("Pairing failed — …"). */
    val messages: SharedFlow<String> = _messages
    /** What plays on this phone and on devices that share with it — applied straight from `media.changed` events. */
    val mediaFeed = MediaFeed(scope)
    val media: StateFlow<MediaView> get() = mediaFeed.media
    val art: StateFlow<Map<String, ImageBitmap>> get() = mediaFeed.art
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    /** Keys of actions in flight, so a pill can show it is working and not be double-tapped. */
    val busy: StateFlow<Set<String>> = _busy

    @Volatile private var client: ConnectClient? = null
    private var loop: Job? = null
    private var refreshJob: Job? = null

    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            var backoff = 250L
            while (true) {
                try {
                    val c = ConnectClient.fromHome(home())
                    client = c
                    val s = c.state()
                    _state.value = s
                    mediaFeed.show(MediaView.of(s), client)
                    _link.value = Link.Up
                    backoff = 250L
                    c.events().collect { e ->
                        when {
                            e.topic == "files.progress" -> applyProgress(e.data as? JsonObject)
                            e.topic == MediaView.EVENT -> mediaFeed.show(MediaView.from(e.data), client)
                            e.topic == "ping.rtt" -> Unit
                            else -> scheduleRefresh()
                        }
                    }
                    // The stream ended (daemon stopping): fall through and reconnect.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TokenUnavailable) {
                    _link.value = Link.Denied("Can't read the API token")
                } catch (e: DaemonUnreachable) {
                    _link.value = Link.DaemonDown
                } catch (e: SlowConsumer) {
                    // We fell behind; a fresh snapshot is the cure.
                } catch (e: Exception) {
                    _link.value = Link.DaemonDown
                }
                client?.close(); client = null
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(2_000)
            }
        }
    }

    fun stop() { loop?.cancel(); loop = null; client?.close(); client = null }

    private fun scheduleRefresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { delay(REFRESH_COALESCE_MS); refresh() }
    }

    suspend fun refresh() {
        val c = client ?: return
        runCatching { c.state() }.onSuccess { s ->
            _state.value = s
            mediaFeed.show(MediaView.of(s), client)
            // Drop live progress for transfers that the snapshot says are finished.
            _progress.value = _progress.value.filterKeys { id -> s.transfers.any { it.transferId == id && !it.done } }
        }
    }

    /** Play/pause/next/prev on any session we may control — ours or another device's. */
    fun control(session: NowPlaying, action: String) = act("media:$action", "Couldn't $action") {
        mediaControl(action, device = session.device, sessionId = session.sessionId)
    }

    private fun applyProgress(d: JsonObject?) {
        d ?: return
        val id = (d["transferId"] as? JsonPrimitive)?.content ?: return
        fun long(k: String) = (d[k] as? JsonPrimitive)?.longOrNull ?: 0L
        _progress.value = _progress.value + (id to Progress(long("bytes"), long("total"), long("rate")))
    }

    /**
     * A Controls session (app-shell.md): the input pipe to [deviceId], open while [block] runs. Failures become a
     * false return; the caller retries. The daemon releases anything left held down when the pipe closes.
     */
    suspend fun input(deviceId: String, block: suspend dev.connect.api.client.InputPipe.() -> Unit): Boolean {
        val c = client ?: return false
        return try {
            c.input(deviceId, block)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** What [deviceId] last said about applying our input: false = its CONNECT control is off; null = no word yet. */
    suspend fun inputReady(deviceId: String): Boolean? = runCatching {
        val stats = client?.pluginCommand("input", "stats") as? JsonObject
        ((stats?.get("peers") as? JsonObject)?.get(deviceId) as? JsonPrimitive)?.booleanOrNull
    }.getOrNull()

    /** Run an API call; failures become a one-line message, success triggers a refresh. */
    fun act(key: String, label: String, block: suspend ConnectClient.() -> Unit) {
        val c = client ?: run { _messages.tryEmit("CONNECT isn't running"); return }
        if (key in _busy.value) return
        _busy.value = _busy.value + key
        scope.launch {
            try {
                c.block()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                _messages.tryEmit("$label — ${e.problem.detail ?: e.problem.title}")
            } catch (e: Exception) {
                _messages.tryEmit("$label — ${e.message ?: e.javaClass.simpleName}")
            } finally {
                _busy.value = _busy.value - key
            }
        }
    }

    fun measureLatency(peer: String) = act("latency:$peer", "Latency test failed") {
        val r = latency(peer, count = 20)
        _latency.value = _latency.value + (peer to r)
    }

    private companion object {
        const val REFRESH_COALESCE_MS = 150L
    }
}
