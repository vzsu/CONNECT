package dev.connect.ui.desktop.island

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.connect.api.model.DeviceView
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.IslandState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The notch with music playing: renders PNGs into build/island, plus the rules that make music open it. */
class IslandMediaTest {
    private val now = System.currentTimeMillis()
    private val track = NowPlaying(
        device = "n-phone", deviceName = "Redmi Pad SE", sessionId = "spotify#1", app = "com.spotify.music", appName = "Spotify",
        title = "Midnight City", artist = "M83", positionMs = 95_000, durationMs = 243_000, playing = true, asOfMs = now,
        canNext = true, canPrev = true, controllable = true, lastActiveMs = now - 60_000,
    )
    private val pc = track.copy(device = "self", deviceName = "PC", local = true, sessionId = "chrome", appName = "Chrome", title = "Lo-fi beats",
        artist = null, playing = false)
    private val view = MediaView(track, listOf(track, pc), peers = listOf(MediaPeer("n-pixel", "Pixel 6a", "ANDROID")))
    private val devices = listOf(
        DeviceView("n-phone", "Redmi Pad SE", "ANDROID", paired = true, connected = true, discovered = true, batteryPct = 64, path = "LAN"),
    )

    private fun media(v: MediaView, admin: Boolean = true) =
        LiveMedia(mutableStateOf(v), mutableStateOf(emptyMap()), mutableStateOf(admin), mutableStateOf(null), CoroutineScope(Dispatchers.Unconfined))

    private fun render(name: String, state: IslandState, v: MediaView): File {
        val out = File("build/island/$name.png").apply { parentFile.mkdirs() }
        val extras = IslandExtras(Modifier, DropZones(), dragging = false, notice = null, celebrate = null, actions = IslandActions({ _, _ -> }, {}, {}))
        val fleet = Fleet(devices, emptyList())
        ImageComposeScene(width = 480, height = 360, density = Density(1f)) {
            ConnectTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink).padding(top = ConnectTokens.Space.s), contentAlignment = Alignment.TopCenter) {
                    IslandContent(fleet, state, IslandController(), extras, media(v))
                }
            }
        }.use { scene ->
            var t = 0L
            repeat(90) { scene.render(t); t += 16_000_000L }
            out.writeBytes(scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
        return out
    }

    @Test fun `the notch shows what is playing, active and expanded`() {
        listOf(render("now-playing-active", IslandState.ACTIVE, view), render("now-playing-expanded", IslandState.EXPANDED, view))
            .forEach { assertTrue(it.length() > 5_000, "${it.name} looks empty (${it.length()} bytes)") }
    }

    @Test fun `music keeps the notch active and paused music folds away after a while`() {
        assertEquals(track, view.liveTrack(now))
        val paused = view.copy(current = track.copy(playing = false))
        assertEquals("spotify#1", paused.liveTrack(now)?.sessionId)
        assertNull(paused.liveTrack(track.lastActiveMs + PAUSED_LINGER_MILLIS))
        assertNull(MediaView.EMPTY.liveTrack(now))
        val c = IslandController()
        assertEquals(IslandState.ACTIVE, c.state(busy = view.liveTrack(now) != null, nowMillis = now), "music alone opens the notch")
    }

    @Test fun `sources read naturally and only the admin is offered sharing`() {
        assertEquals("Spotify · Redmi Pad SE", track.model().source)
        assertEquals("Chrome · this PC", pc.model().source)
        assertEquals(97_000, track.copy(asOfMs = now - 2_000).model().positionAt(now))
        assertEquals(listOf("n-pixel"), view.shareable(admin = true).map { it.device })
        assertTrue(view.shareable(admin = false).isEmpty())
    }
}
