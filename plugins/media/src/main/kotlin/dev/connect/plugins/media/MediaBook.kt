package dev.connect.plugins.media

import dev.connect.core.envelope.NodeId
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * What every device is playing — ours from the [MediaSource], theirs from `media.state` — and which session counts as
 * "current": the most recently active playing one (§2 "Multiple sessions"), else the most recently active paused one.
 */
internal class MediaBook(val selfId: NodeId) {
    /** [anchorMicros]: our local synced-clock time at which `state.positionMs` was true. */
    class Entry(val device: NodeId, val deviceName: String, val state: MediaState, val anchorMicros: Long, val lastActiveMs: Long)

    private val byDevice = ConcurrentHashMap<NodeId, List<Entry>>()

    /** Replaces [device]'s sessions. A session is "active" again when it starts or stops playing, or changes track. */
    fun put(device: NodeId, deviceName: String, states: List<MediaState>, nowMs: Long, anchorOf: (MediaState) -> Long) {
        val before = byDevice[device].orEmpty().associateBy { it.state.sessionId }
        byDevice[device] = states.map { s ->
            val prev = before[s.sessionId]
            val active = when {
                prev == null -> if (s.playing) nowMs else 0L
                prev.state.playing != s.playing || !sameTrack(prev.state, s) -> nowMs
                else -> prev.lastActiveMs
            }
            Entry(device, deviceName, s, anchorOf(s), active)
        }
    }

    fun remove(device: NodeId): Boolean = byDevice.remove(device) != null

    fun devices(): Set<NodeId> = byDevice.keys

    fun sessionsOf(device: NodeId): List<MediaState> = byDevice[device].orEmpty().map { it.state }

    fun has(device: NodeId, sessionId: String) = byDevice[device].orEmpty().any { it.state.sessionId == sessionId }

    /** Our own sessions as `media.state` carries them. */
    fun localUpdate(): MediaUpdate {
        val mine = byDevice[selfId].orEmpty()
        return MediaUpdate(mine.map { it.state }, pick(mine)?.state?.sessionId)
    }

    /** Everything, current first, then playing, then most recently active. */
    fun ranked(): List<Entry> {
        val all = byDevice.values.flatten()
        val current = pick(all)
        return all.sortedWith(compareByDescending<Entry> { it === current }.thenByDescending { it.state.playing }.thenByDescending { it.lastActiveMs })
    }

    private fun pick(entries: List<Entry>): Entry? =
        entries.filter { it.state.playing }.maxByOrNull { it.lastActiveMs } ?: entries.maxByOrNull { it.lastActiveMs }

    companion object {
        /** A position the receiver could not have predicted by more than this is worth a message (no timer pushes). */
        const val DRIFT_MS = 1_000L

        fun sameTrack(a: MediaState, b: MediaState) = a.title == b.title && a.artist == b.artist && a.album == b.album

        /**
         * True when [new] tells a receiver holding [old] something it could not work out itself: different sessions,
         * metadata or flags, or a playhead more than [DRIFT_MS] away from where extrapolating [old] puts it.
         */
        fun material(old: MediaUpdate?, new: MediaUpdate, nowMicros: Long): Boolean {
            if (old == null || old.current != new.current || old.sessions.size != new.sessions.size) return true
            return old.sessions.zip(new.sessions).any { (o, n) -> changed(o, n, nowMicros) }
        }

        private fun changed(o: MediaState, n: MediaState, nowMicros: Long): Boolean {
            if (o.copy(positionMs = 0, positionUpdatedAt = 0) != n.copy(positionMs = 0, positionUpdatedAt = 0)) return true
            val predicted = Playhead.at(o, (nowMicros - o.positionUpdatedAt) / MICROS_PER_MS)
            val actual = Playhead.at(n, (nowMicros - n.positionUpdatedAt) / MICROS_PER_MS)
            return abs(predicted - actual) > DRIFT_MS
        }

        const val MICROS_PER_MS = 1_000L
    }
}

// ------------------------------------------------------------------------------------------------ the UI's view
// The shape of `GET /v1/state` → pluginState.media and of every `media.changed` event. api-model's MediaView mirrors
// it field for field (a daemon test decodes one into the other), so the Island and the phone app share one schema.

@Serializable
internal data class NowPlayingJson(
    val device: String,
    val deviceName: String,
    val local: Boolean,
    val sessionId: String,
    val app: String,
    val appName: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    /** Where the playhead is at [asOfMs]; a UI keeps extrapolating locally (never polls). */
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val rate: Float,
    /** Wall-clock ms on this machine. */
    val asOfMs: Long,
    val artworkHash: String?,
    val artworkReady: Boolean,
    val canPlayPause: Boolean,
    val canSeek: Boolean,
    val canNext: Boolean,
    val canPrev: Boolean,
    val canSetVolume: Boolean,
    /** Local, or we hold `media.control` over that device. */
    val controllable: Boolean,
    val lastActiveMs: Long,
)

@Serializable
internal data class SourceJson(val status: String, val detail: String? = null, val action: String? = null)

/** A connected peer's media grants, for the one-tap "show what's playing" switch. */
@Serializable
internal data class MediaPeerJson(
    val device: String,
    val name: String,
    val platform: String,
    /** We may see what plays there. */
    val read: Boolean,
    /** We may control it. */
    val control: Boolean,
    /** It may see what plays here. */
    val shared: Boolean,
)

@Serializable
internal data class MediaViewJson(
    val current: NowPlayingJson? = null,
    val sessions: List<NowPlayingJson> = emptyList(),
    val source: SourceJson = SourceJson("none"),
    val peers: List<MediaPeerJson> = emptyList(),
)

internal fun SourceStatus.json(): SourceJson = when (this) {
    SourceStatus.None -> SourceJson("none")
    SourceStatus.Ok -> SourceJson("ok")
    is SourceStatus.NeedsPermission -> SourceJson("needs_permission", reason, action)
    is SourceStatus.Unavailable -> SourceJson("unavailable", reason)
}
