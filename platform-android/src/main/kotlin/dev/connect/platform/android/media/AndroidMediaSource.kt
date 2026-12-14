package dev.connect.platform.android.media

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import dev.connect.core.storage.ImageCache
import dev.connect.plugins.media.Artwork
import dev.connect.plugins.media.LocalSession
import dev.connect.plugins.media.MediaAction
import dev.connect.plugins.media.MediaCommand
import dev.connect.plugins.media.MediaSource
import dev.connect.plugins.media.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Android media (notifications-media-calls.md §2): `MediaSessionManager.getActiveSessions` — Spotify, YouTube Music,
 * podcast apps, the browser. Android answers only an app whose notification listener ([MediaListenerService]) the user
 * enabled, so without it this source reports [SourceStatus.NeedsPermission] and the plugin degrades with a deep link.
 *
 * Event driven: active-session changes, each controller's playback and metadata callbacks, and a settings observer for
 * the user granting or withdrawing access. Everything runs on one handler thread, so the bookkeeping needs no locks.
 */
class AndroidMediaSource(context: Context) : MediaSource {
    private val app = context.applicationContext
    private val manager = app.getSystemService(MediaSessionManager::class.java)
    private val thread = HandlerThread("connect-media").apply { start() }
    private val handler = Handler(thread.looper)
    private val dispatcher = handler.asCoroutineDispatcher()

    override val sessions = MutableStateFlow<List<LocalSession>>(emptyList())
    override val status = MutableStateFlow<SourceStatus>(SourceStatus.Ok)

    private class Tracked(val controller: MediaController, val callback: MediaController.Callback) {
        /** The last cover we encoded: (track key + bitmap identity) → bytes, so a playback tick re-encodes nothing. */
        var art: Pair<String, Artwork?>? = null
    }

    private val tracked = LinkedHashMap<MediaSession.Token, Tracked>()
    private val labels = HashMap<String, String>()
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> track(list.orEmpty()) }
    private val accessObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun start(scope: CoroutineScope) {
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(ENABLED_LISTENERS), false, accessObserver)
        scope.launch(dispatcher) { MediaListenerService.connected.drop(1).collect { refresh() } }
        handler.post { refresh() }
    }

    /** (Re)attach when notification access is on; otherwise say what to fix. Handler thread. */
    private fun refresh() {
        if (!accessGranted(app)) return needsAccess()
        try {
            manager.removeOnActiveSessionsChangedListener(sessionsChanged)
            manager.addOnActiveSessionsChangedListener(sessionsChanged, MediaListenerService.component(app), handler)
            track(manager.getActiveSessions(MediaListenerService.component(app)))
            status.value = SourceStatus.Ok
        } catch (ignored: SecurityException) {
            needsAccess() // withdrawn between the check and the call
        }
    }

    private fun needsAccess() {
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionsChanged) }
        track(emptyList())
        status.value = SourceStatus.NeedsPermission("notification access is off — CONNECT needs it to see what's playing", ACTION_NOTIFICATION_ACCESS)
    }

    /** Follow exactly the sessions Android lists (most recently active first). Handler thread. */
    private fun track(list: List<MediaController>) {
        val live = list.map { it.sessionToken }.toSet()
        tracked.keys.filter { it !in live }.forEach { t -> tracked.remove(t)?.let { it.controller.unregisterCallback(it.callback) } }
        for (c in list) {
            if (c.sessionToken in tracked) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
                override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
                override fun onSessionDestroyed() {
                    tracked.remove(c.sessionToken)
                    publish()
                }
            }
            c.registerCallback(cb, handler)
            tracked[c.sessionToken] = Tracked(c, cb)
        }
        publish()
    }

    private fun publish() {
        val nanos = System.nanoTime()
        val elapsed = SystemClock.elapsedRealtime()
        sessions.value = tracked.values.mapNotNull { describe(it, nanos, elapsed) }
    }

    private fun describe(t: Tracked, nowNanos: Long, nowElapsed: Long): LocalSession? {
        val c = t.controller
        val state = c.playbackState
        val meta = c.metadata
        if (state == null && meta == null) return null
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        // PlaybackState stamps the position in elapsedRealtime; re-anchor it to System.nanoTime() as the plugin expects.
        val stamped = state?.lastPositionUpdateTime ?: 0
        val ageMs = if (stamped in 1..nowElapsed) nowElapsed - stamped else 0
        val actions = state?.actions ?: 0L
        val volumeFixed = c.playbackInfo?.volumeControl == android.media.VolumeProvider.VOLUME_CONTROL_FIXED
        return LocalSession(
            sessionId = idOf(c), app = c.packageName, appName = label(c.packageName),
            title = title?.takeIf { it.isNotBlank() }, artist = artist?.takeIf { it.isNotBlank() }, album = album?.takeIf { it.isNotBlank() },
            positionMs = state?.position?.coerceAtLeast(0) ?: 0, durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0,
            playing = state?.state == PlaybackState.STATE_PLAYING, anchorNanos = nowNanos - ageMs * NANOS_PER_MS,
            rate = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f, artwork = artFor(t, meta, "$title|$artist|$album"),
            canPlayPause = actions == 0L || actions and PLAY_PAUSE_ACTIONS != 0L,
            canSeek = actions and PlaybackState.ACTION_SEEK_TO != 0L,
            canNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            canPrev = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
            canSetVolume = !volumeFixed,
        )
    }

    private fun artFor(t: Tracked, meta: MediaMetadata?, track: String): Artwork? {
        val bmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val key = "$track|${bmp?.let(System::identityHashCode)}"
        t.art?.takeIf { it.first == key }?.let { return it.second }
        val art = bmp?.let(::encode)?.let(::Artwork)
        t.art = key to art
        return art
    }

    private fun label(pkg: String): String = labels.getOrPut(pkg) {
        KNOWN[pkg] ?: try {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (ignored: PackageManager.NameNotFoundException) {
            pkg.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() } // not visible to us (Android 11+ package visibility)
        }
    }

    override suspend fun command(sessionId: String?, cmd: MediaCommand): Boolean = withContext(dispatcher) {
        val t = sessionId?.let { id -> tracked.values.firstOrNull { idOf(it.controller) == id } }
            ?: tracked.values.firstOrNull { it.controller.playbackState?.state == PlaybackState.STATE_PLAYING } ?: tracked.values.firstOrNull()
        t?.controller?.let { apply(it, cmd) } ?: false
    }

    override fun close() {
        app.contentResolver.unregisterContentObserver(accessObserver)
        handler.post {
            runCatching { manager.removeOnActiveSessionsChangedListener(sessionsChanged) }
            tracked.values.forEach { it.controller.unregisterCallback(it.callback) }
            tracked.clear()
            thread.quitSafely()
        }
    }

    companion object {
        /** What [SourceStatus.NeedsPermission.action] says; the app maps it to [MediaListenerService.settingsIntent]. */
        const val ACTION_NOTIFICATION_ACCESS = "notification_listener"
        private const val ENABLED_LISTENERS = "enabled_notification_listeners"
        private const val NANOS_PER_MS = 1_000_000L
        private const val JPEG_QUALITY = 85
        private val SIDES = intArrayOf(320, 256, 192, 128)
        private const val PLAY_PAUSE_ACTIONS = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE

        /**
         * The platform's own answer on 8.1+. Not NotificationManagerCompat's: it caches the last non-null setting in a
         * static, so a withdrawn grant could still read as granted.
         */
        private fun accessGranted(app: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                app.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(MediaListenerService.component(app))
            } else {
                Settings.Secure.getString(app.contentResolver, ENABLED_LISTENERS).orEmpty().split(':')
                    .any { ComponentName.unflattenFromString(it)?.packageName == app.packageName }
            }

        /** A JPEG small enough for the 64 KB cap: covers are photos, and JPEG keeps them a quarter the size of PNG. */
        private fun encode(b: Bitmap): ByteArray? {
            for (side in SIDES) {
                val k = side.toFloat() / maxOf(b.width, b.height)
                val scaled = if (k < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).roundToInt()), maxOf(1, (b.height * k).roundToInt()), true) else b
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                if (out.size() <= ImageCache.DEFAULT_MAX_ITEM_BYTES) return out.toByteArray()
            }
            return null
        }

        /** Sends [cmd] to the player; false when it lacks what the command needs (no position, no volume range). */
        private fun apply(c: MediaController, cmd: MediaCommand): Boolean = when (cmd.action) {
            MediaAction.SEEK -> cmd.positionMs?.let { c.transportControls.seekTo(it) } != null
            MediaAction.SET_VOLUME -> setVolume(c, cmd.volume)
            else -> true.also { transport(c, cmd.action) }
        }

        private fun transport(c: MediaController, action: MediaAction) {
            val tc = c.transportControls
            when (action) {
                MediaAction.PLAY -> tc.play()
                MediaAction.PAUSE -> tc.pause()
                MediaAction.TOGGLE -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
                MediaAction.NEXT -> tc.skipToNext()
                MediaAction.PREV -> tc.skipToPrevious()
                MediaAction.SEEK, MediaAction.SET_VOLUME -> Unit
            }
        }

        private fun setVolume(c: MediaController, volume: Float?): Boolean {
            val max = c.playbackInfo?.maxVolume
            if (volume == null || max == null) return false
            c.setVolumeTo((volume * max).roundToInt(), 0)
            return true
        }

        private fun idOf(c: MediaController) = "${c.packageName}#${Integer.toHexString(c.sessionToken.hashCode())}"

        private val KNOWN = mapOf(
            "com.spotify.music" to "Spotify", "com.google.android.apps.youtube.music" to "YouTube Music",
            "com.google.android.youtube" to "YouTube", "com.apple.android.music" to "Apple Music", "com.amazon.mp3" to "Amazon Music",
            "deezer.android.app" to "Deezer", "com.aspiro.tidal" to "TIDAL", "com.soundcloud.android" to "SoundCloud",
            "com.google.android.apps.podcasts" to "Podcasts", "au.com.shiftyjelly.pocketcasts" to "Pocket Casts",
        )
    }
}
