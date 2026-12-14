package dev.connect.ui.tokens

import androidx.compose.runtime.Immutable

/**
 * What a now-playing row shows. A plain model (like [DeviceChipModel]) so ui-tokens stays free of the API module;
 * each UI maps its API type into this. [positionMs] was true at [asOfMs] on the clock the caller passes in.
 */
@Immutable
data class NowPlayingModel(
    val title: String,
    val artist: String?,
    /** "Spotify · Phone" — the app and where it plays. */
    val source: String,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val asOfMs: Long,
    val rate: Float = 1f,
    val canPrev: Boolean = false,
    val canNext: Boolean = false,
    val canPlayPause: Boolean = true,
    /** False when we may see but not steer it: the controls are shown disabled, never hidden. */
    val controllable: Boolean = true,
) {
    fun positionAt(nowMs: Long): Long {
        val elapsed = (nowMs - asOfMs).coerceAtLeast(0)
        val moved = if (playing && rate > 0f) (elapsed * rate.toDouble()).toLong() else 0L
        val p = positionMs + moved
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }
}

/** m:ss, or h:mm:ss for long items. */
fun formatPlayTime(ms: Long): String {
    val total = (ms / MILLIS_PER_SECOND).coerceAtLeast(0)
    val h = total / SECONDS_PER_HOUR
    val m = (total % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val s = total % SECONDS_PER_MINUTE
    val ss = s.toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$ss" else "$m:$ss"
}

/** Milliseconds per second — shared by the row's once-a-second label. */
internal const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
