package dev.connect.daemon

import dev.connect.api.client.ConnectClient
import dev.connect.api.model.MediaView
import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.sqliteIn
import dev.connect.core.tempDir
import dev.connect.plugins.media.Artwork
import dev.connect.plugins.media.LocalSession
import dev.connect.plugins.media.ManualMediaSource
import dev.connect.plugins.media.MediaAction
import dev.connect.plugins.media.MediaPlugin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The UIs decode the media plugin's JSON with api-model types; this pins the two together through the real API. */
class MediaApiContractTest {
    private var daemon: Daemon? = null
    private var client: ConnectClient? = null

    @AfterTest fun tearDown() = runBlocking {
        runCatching { client?.close() }
        runCatching { daemon?.stop() }
        Unit
    }

    @Test
    fun `snapshot, event, artwork and control all decode into the api-model types`() = runBlocking {
        val cover = Random(3).nextBytes(4_000)
        val song = LocalSession(
            sessionId = "spotify", app = "spotify.exe", appName = "Spotify", title = "Midnight City", artist = "M83", album = "Hurry Up",
            positionMs = 30_000, durationMs = 243_000, playing = true, anchorNanos = System.nanoTime(), artwork = Artwork(cover),
            canNext = true, canPrev = true, canSeek = true,
        )
        val source = ManualMediaSource(listOf(song))
        val home = tempDir("home-media")
        val d = Daemon(DaemonOptions(
            home = home, platform = Platform.WINDOWS, secretStore = InMemorySecretStore(), dbFactory = sqliteIn(home),
            appVersion = "test", log = ConsoleLogger.named("pc"), displayNameDefault = "pc",
            plugins = { listOf(MediaPlugin(source)) }, apiPort = 0, listenPort = 0,
        )).also { daemon = it }
        d.start()
        val api = ConnectClient.fromHome(home).also { client = it }

        eventually(what = "local session in the snapshot") { api.media().current != null }
        val now = api.media()
        val c = now.current!!
        assertEquals("Midnight City", c.title)
        assertEquals("Spotify", c.appName)
        assertTrue(c.local && c.controllable && c.playing && c.canNext && c.canSeek)
        assertTrue(c.positionMs in 30_000..40_000, "playhead ${c.positionMs}")
        assertEquals("ok", now.source.status)
        assertContentEquals(cover, api.mediaArt(c.artworkHash!!), "artwork round-trips by hash")

        // A change arrives as a media.changed event carrying the whole view.
        val event = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000) { api.events(MediaView.EVENT).map { MediaView.from(it.data) }.first { it.current?.playing == false } }
        }
        eventually(what = "subscribed") { d.api.eventClients >= 1 }
        source.sessions.value = listOf(song.copy(playing = false, positionMs = 61_000, anchorNanos = System.nanoTime()))
        val paused = event.await().current!!
        assertEquals(false, paused.playing)
        assertEquals(61_000, paused.positionAt(paused.asOfMs + 5_000), "a paused playhead stays put")

        assertTrue(api.mediaControl("next"))
        assertTrue(api.mediaControl("seek", positionMs = 90_000))
        assertEquals(listOf(MediaAction.NEXT, MediaAction.SEEK), source.commands.map { it.second.action })
        assertEquals(90_000L, source.commands.last().second.positionMs)
    }
}
