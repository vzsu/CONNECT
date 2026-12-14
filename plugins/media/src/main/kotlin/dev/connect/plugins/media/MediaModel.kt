package dev.connect.plugins.media

import kotlinx.serialization.Serializable

/**
 * notifications-media-calls.md §2 — the one internal model every platform source normalises to.
 *
 * Differences from the spec's sketch, each forced by the spec's own rules:
 * - `artworkPng` became [artworkHash]: "the sender asks *do you have hash X?* before sending the bytes", so the bytes
 *   never ride in the state — they follow in [ArtBlob] only when the receiver asks for them.
 * - [appName] (what to show) is separate from [app] (a stable package / AppUserModelID).
 * - [rate]: a podcast at 1.5× would drift 30 s a minute if the receiver extrapolated at 1×.
 * - [canPlayPause] and [canSetVolume] — controls the source cannot honour are hidden, not shown broken.
 */
@Serializable
data class MediaState(
    val sessionId: String,
    /** Stable source id: an Android package (`com.spotify.music`) or a Windows AppUserModelID (`Spotify.exe`). */
    val app: String,
    val appName: String = app,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val positionMs: Long = 0,
    /** 0 when unknown (a live stream). */
    val durationMs: Long = 0,
    val playing: Boolean = false,
    /** When [positionMs] was true, in the SENDER's synced clock (µs). The receiver extrapolates from it. */
    val positionUpdatedAt: Long = 0,
    val rate: Float = 1f,
    /** SHA-256 (hex) of the artwork image, ≤64 KB. */
    val artworkHash: String? = null,
    val canPlayPause: Boolean = true,
    val canSeek: Boolean = false,
    val canNext: Boolean = false,
    val canPrev: Boolean = false,
    val canSetVolume: Boolean = false,
)

/** `media.state`: every session on the sender, and the one it considers current (most recently active playing). */
@Serializable
data class MediaUpdate(val sessions: List<MediaState> = emptyList(), val current: String? = null)

@Serializable
enum class MediaAction { PLAY, PAUSE, TOGGLE, NEXT, PREV, SEEK, SET_VOLUME }

/** `media.command`. [sessionId] null = the device's current session. */
@Serializable
data class MediaCommand(val action: MediaAction, val sessionId: String? = null, val positionMs: Long? = null, val volume: Float? = null)

/** `media.artReq` — "I don't have [hash]". */
@Serializable
data class ArtRequest(val hash: String)

/** `media.art` — the bytes for [hash]. A plain class: a ByteArray has no structural equality. */
@Serializable
class ArtBlob(val hash: String, val bytes: ByteArray)

/** `media.sync` — "send me your state" (a read grant just appeared). */
@Serializable
class SyncRequest

/** Where a playhead is, given where it was. Pure, so the 60-second extrapolation test needs no network. */
object Playhead {
    /** Position [elapsedMs] after [positionMs] was true. Frozen when paused; never before 0 or past a known end. */
    fun at(positionMs: Long, durationMs: Long, playing: Boolean, rate: Float, elapsedMs: Long): Long {
        val moved = if (playing && rate > 0f) (elapsedMs.coerceAtLeast(0) * rate.toDouble()).toLong() else 0L
        val p = positionMs + moved
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    fun at(s: MediaState, elapsedMs: Long) = at(s.positionMs, s.durationMs, s.playing, s.rate, elapsedMs)
}
