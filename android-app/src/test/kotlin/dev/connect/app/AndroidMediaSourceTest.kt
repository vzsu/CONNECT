package dev.connect.app

import android.app.Application
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import dev.connect.platform.android.media.AndroidMediaSource
import dev.connect.platform.android.media.MediaListenerService
import dev.connect.plugins.media.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaSessionManager
import java.time.Duration
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The phone's media source against Robolectric's media session shadows: access, mapping, covers, callbacks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidMediaSourceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sources = mutableListOf<AndroidMediaSource>()

    @After fun tearDown() {
        sources.forEach { it.close() }
        scope.cancel()
        ShadowMediaSessionManager.reset()
    }

    private fun source() = AndroidMediaSource(app).also { sources += it; it.start(scope) }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!cond()) {
            // Robolectric's paused loopers run only when stepped — the source's handler thread included.
            ShadowLooper.getAllLoopers().forEach { shadowOf(it).idle() }
            check(System.nanoTime() < end) { "timed out waiting for $what" }
            Thread.sleep(20)
        }
    }

    private fun cover(): Bitmap {
        val px = IntArray(640 * 640) { Random(it).nextInt() or (0xFF shl 24) }
        return Bitmap.createBitmap(px, 640, 640, Bitmap.Config.ARGB_8888)
    }

    private fun spotify(playing: Boolean, art: Bitmap? = null): MediaController {
        val c = MediaController(app, MediaSession(app, "spotify").sessionToken)
        shadowOf(c).setPackageName("com.spotify.music")
        shadowOf(c).setMetadata(
            MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Song A").putString(MediaMetadata.METADATA_KEY_ARTIST, "Band")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "LP").putLong(MediaMetadata.METADATA_KEY_DURATION, 200_000)
                .apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }.build(),
        )
        shadowOf(c).setPlaybackState(state(playing))
        return c
    }

    private fun state(playing: Boolean) = PlaybackState.Builder()
        .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, 61_000, 1f, SystemClock.elapsedRealtime() - 2_000)
        .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SEEK_TO)
        .build()

    private fun grantAccess() =
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(MediaListenerService.component(app), true)

    @Test fun `without notification access it asks for it, naming the screen`() {
        val src = source()
        until("needs-permission") { src.status.value is SourceStatus.NeedsPermission }
        assertEquals(AndroidMediaSource.ACTION_NOTIFICATION_ACCESS, (src.status.value as SourceStatus.NeedsPermission).action)
        assertTrue(src.sessions.value.isEmpty())
    }

    @Test fun `with access it reports Spotify with its playhead, controls and a cover under the cap`() {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        grantAccess()
        val c = spotify(playing = true, art = cover())
        shadowOf(app.getSystemService(MediaSessionManager::class.java)).addController(c)
        val src = source()
        until("a session") { src.sessions.value.isNotEmpty() }
        val s = src.sessions.value.single()
        assertEquals(SourceStatus.Ok, src.status.value)
        assertEquals("Spotify", s.appName)
        assertEquals("com.spotify.music", s.app)
        assertEquals("Song A", s.title)
        assertEquals(200_000, s.durationMs)
        assertEquals(61_000, s.positionMs)
        assertTrue(s.playing && s.canNext && s.canSeek && s.canPlayPause && !s.canPrev)
        val ageMs = (System.nanoTime() - s.anchorNanos) / 1_000_000
        assertTrue(ageMs in 1_900..4_000, "stamped 2 s before it was read: $ageMs ms")
        val bytes = s.artwork!!.bytes
        assertTrue(bytes.size <= 64 * 1024, "cover ${bytes.size} bytes")
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertTrue(decoded == null || maxOf(decoded.width, decoded.height) <= 320) // Robolectric may not decode JPEG pixels

        shadowOf(c).setPlaybackState(state(playing = false))
        shadowOf(c).executeOnPlaybackStateChanged(state(playing = false))
        until("paused") { src.sessions.value.singleOrNull()?.playing == false }
        assertEquals(s.artwork, src.sessions.value.single().artwork, "a playback change re-encodes no cover")

        shadowOf(c).executeOnSessionDestroyed()
        until("gone") { src.sessions.value.isEmpty() }
    }
}
