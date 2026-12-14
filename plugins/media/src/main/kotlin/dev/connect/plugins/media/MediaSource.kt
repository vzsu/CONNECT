package dev.connect.plugins.media

import dev.connect.core.plugin.Logger
import dev.connect.core.storage.ImageCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.file.Path

/**
 * One adapter per platform (notifications-media-calls.md §2 "Platform sources"): Android `MediaSessionManager`,
 * Windows SMTC, later MPRIS. **Event driven** — [sessions] changes when the OS reports a change.
 */
interface MediaSource : AutoCloseable {
    val sessions: StateFlow<List<LocalSession>>
    val status: StateFlow<SourceStatus>

    fun start(scope: CoroutineScope)

    /** Runs [cmd] on local session [sessionId] (null = the OS's current one). False when unsupported or refused. */
    suspend fun command(sessionId: String?, cmd: MediaCommand): Boolean

    override fun close() {}
}

/** Image bytes compared by content, so a re-read of the same cover is not a change. */
class Artwork(val bytes: ByteArray) {
    val hash: String by lazy { ImageCache.hashOf(bytes) }
    override fun equals(other: Any?) = other is Artwork && other.hash == hash
    override fun hashCode() = hash.hashCode()
}

/** A session as an adapter reports it. [anchorNanos] is the `System.nanoTime()` at which [positionMs] was true. */
data class LocalSession(
    val sessionId: String,
    val app: String,
    val appName: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val anchorNanos: Long,
    val rate: Float = 1f,
    val artwork: Artwork? = null,
    val canPlayPause: Boolean = true,
    val canSeek: Boolean = false,
    val canNext: Boolean = false,
    val canPrev: Boolean = false,
    val canSetVolume: Boolean = false,
)

sealed class SourceStatus {
    /** This device has no local media source (Linux for now). Other devices' media still shows. */
    data object None : SourceStatus()

    data object Ok : SourceStatus()

    /** An OS permission is off. [action] names the settings screen the UI should open (e.g. `notification_listener`). */
    data class NeedsPermission(val reason: String, val action: String) : SourceStatus()

    /** The platform API is missing or failed (e.g. PowerShell blocked by policy). */
    data class Unavailable(val reason: String) : SourceStatus()
}

/** For desktops, found with `ServiceLoader` so the daemon needs no compile-time platform dependency. */
interface MediaSourceProvider {
    /** Cheap, and must not touch platform APIs on another OS. */
    fun available(): Boolean

    fun create(dataDir: Path, log: Logger): MediaSource
}

class NoMediaSource : MediaSource {
    override val sessions: StateFlow<List<LocalSession>> = MutableStateFlow(emptyList())
    override val status: StateFlow<SourceStatus> = MutableStateFlow(SourceStatus.None)
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun command(sessionId: String?, cmd: MediaCommand) = false
}

/** A source driven by hand — tests, and the desktop demo flag. */
class ManualMediaSource(initial: List<LocalSession> = emptyList(), status: SourceStatus = SourceStatus.Ok) : MediaSource {
    override val sessions = MutableStateFlow(initial)
    override val status = MutableStateFlow(status)
    val commands = java.util.concurrent.ConcurrentLinkedQueue<Pair<String?, MediaCommand>>()
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun command(sessionId: String?, cmd: MediaCommand): Boolean {
        commands += sessionId to cmd
        return true
    }
}
