package dev.connect.plugins.media

import dev.connect.core.plugin.PeerHandle
import dev.connect.core.storage.ImageCache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.Base64

/** Our session as `media.state` carries it: the playhead stamped in our synced clock, artwork reduced to its hash. */
internal fun LocalSession.toWire(nowMicros: Long, nowNanos: Long, art: ImageCache): MediaState = MediaState(
    sessionId = sessionId.take(MediaPlugin.MAX_TEXT),
    app = app.take(MediaPlugin.MAX_TEXT),
    appName = appName.take(MediaPlugin.MAX_TEXT),
    title = title?.take(MediaPlugin.MAX_TEXT),
    artist = artist?.take(MediaPlugin.MAX_TEXT),
    album = album?.take(MediaPlugin.MAX_TEXT),
    positionMs = positionMs.coerceAtLeast(0),
    durationMs = durationMs.coerceAtLeast(0),
    playing = playing,
    positionUpdatedAt = nowMicros - (nowNanos - anchorNanos) / NANOS_PER_MICRO,
    rate = rate,
    // Over the cap: no artwork rather than a stall — the adapter is meant to scale it down first.
    artworkHash = artwork?.let { a -> art.put(a.bytes) },
    canPlayPause = canPlayPause,
    canSeek = canSeek,
    canNext = canNext,
    canPrev = canPrev,
    canSetVolume = canSetVolume,
)

/** A peer's state, trimmed to what we are willing to hold and show. A bad artwork hash is dropped, not trusted. */
internal fun MediaState.sanitized(): MediaState = copy(
    sessionId = sessionId.take(MediaPlugin.MAX_TEXT),
    app = app.take(MediaPlugin.MAX_TEXT),
    appName = appName.take(MediaPlugin.MAX_TEXT),
    title = title?.take(MediaPlugin.MAX_TEXT),
    artist = artist?.take(MediaPlugin.MAX_TEXT),
    album = album?.take(MediaPlugin.MAX_TEXT),
    positionMs = positionMs.coerceAtLeast(0),
    durationMs = durationMs.coerceAtLeast(0),
    rate = if (rate.isFinite()) rate.coerceIn(0f, MAX_RATE) else 1f,
    artworkHash = artworkHash?.takeIf { ImageCache.valid(it) },
)

/** The `media.changed` / snapshot JSON — see [MediaViewJson]. The caller adds the source status. */
internal fun buildView(book: MediaBook, art: ImageCache, peers: List<PeerHandle>, nowMicros: Long, nowMs: Long): MediaViewJson {
    val byId = peers.associateBy { it.id }
    val rows = book.ranked().map { e ->
        val s = e.state
        val local = e.device == book.selfId
        NowPlayingJson(
            device = e.device, deviceName = e.deviceName, local = local, sessionId = s.sessionId, app = s.app, appName = s.appName,
            title = s.title, artist = s.artist, album = s.album,
            positionMs = Playhead.at(s, (nowMicros - e.anchorMicros) / MediaBook.MICROS_PER_MS),
            durationMs = s.durationMs, playing = s.playing, rate = s.rate, asOfMs = nowMs,
            artworkHash = s.artworkHash, artworkReady = s.artworkHash?.let(art::has) == true,
            canPlayPause = s.canPlayPause, canSeek = s.canSeek, canNext = s.canNext, canPrev = s.canPrev, canSetVolume = s.canSetVolume,
            controllable = local || byId[e.device]?.ourCaps?.contains(MediaPlugin.CONTROL) == true,
            lastActiveMs = e.lastActiveMs,
        )
    }
    val grants = peers.map { p ->
        MediaPeerJson(
            device = p.id, name = p.displayName, platform = p.platform.name,
            read = MediaPlugin.READ in p.ourCaps, control = MediaPlugin.CONTROL in p.ourCaps, shared = MediaPlugin.READ in p.caps,
        )
    }
    return MediaViewJson(rows.firstOrNull(), rows, peers = grants)
}

internal fun artJson(hash: String, bytes: ByteArray): JsonObject = buildJsonObject {
    put("hash", hash)
    put("data", Base64.getEncoder().encodeToString(bytes))
}

/** The local API's `control` arguments. Unknown actions are an error, not a guess. */
internal fun parseCommand(args: JsonObject): MediaCommand {
    val name = args.text("action") ?: throw IllegalArgumentException("action required")
    val action = ACTIONS[name.lowercase()] ?: throw IllegalArgumentException("unknown action $name (${ACTIONS.keys.joinToString()})")
    val position = args.text("positionMs")?.toLongOrNull()
    val volume = args.text("volume")?.toFloatOrNull()
    require(action != MediaAction.SEEK || position != null) { "seek needs positionMs" }
    require(action != MediaAction.SET_VOLUME || volume != null) { "volume needs volume (0..1)" }
    return MediaCommand(action, args.text("sessionId"), position?.coerceAtLeast(0), volume?.coerceIn(0f, 1f))
}

private val ACTIONS = mapOf(
    "play" to MediaAction.PLAY, "pause" to MediaAction.PAUSE, "toggle" to MediaAction.TOGGLE, "next" to MediaAction.NEXT,
    "prev" to MediaAction.PREV, "previous" to MediaAction.PREV, "seek" to MediaAction.SEEK, "volume" to MediaAction.SET_VOLUME,
)

private const val NANOS_PER_MICRO = 1_000L
private const val MAX_RATE = 4f
