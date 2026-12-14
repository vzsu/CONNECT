package dev.connect.ui.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChipModel
import dev.connect.ui.tokens.IslandState
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Renders every Island state to `build/island/<state>.png` — reviewable evidence without a Windows desktop. */
class IslandRenderTest {
    private val now = 1_000_000L
    private val phone = DeviceChipModel("Pixel 8", "ANDROID", connected = true, batteryPct = 64, detail = "LAN")
    private val track = NowPlaying(
        device = "n-phone", deviceName = "Pixel 8", sessionId = "spotify#1", app = "com.spotify.music", appName = "Spotify",
        title = "Midnight City", artist = "M83", positionMs = 95_000, durationMs = 243_000, playing = true, asOfMs = now - 2_000,
        canNext = true, canPrev = true, controllable = true, lastActiveMs = now - 60_000,
    )
    private val pcTrack = track.copy(device = "self", deviceName = "PC", local = true, sessionId = "chrome", appName = "Chrome",
        title = "Lo-fi beats", artist = null, playing = false)
    private val ui = IslandUi(
        link = Link.UP, admin = true, devices = listOf(phone),
        media = MediaView(track, listOf(track, pcTrack), peers = listOf(MediaPeer("n-tab", "Tab S9", "ANDROID"))),
    )
    private val none = object : IslandActions {
        override fun control(session: NowPlaying, action: String) = Unit
        override fun share(peer: MediaPeer) = Unit
        override fun startDaemon() = Unit
        override fun expand(open: Boolean) = Unit
    }

    private fun render(name: String, state: IslandState, u: IslandUi, dark: Boolean = true): File {
        val out = File("build/island/$name.png").apply { parentFile.mkdirs() }
        ImageComposeScene(width = 480, height = 360, density = Density(1f)) {
            ConnectTheme(dark = dark) {
                Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink).padding(top = ConnectTokens.Space.s), contentAlignment = Alignment.TopCenter) {
                    Island(state, u, { null }, { now }, none)
                }
            }
        }.use { scene ->
            var t = 0L
            repeat(90) { scene.render(t); t += 16_000_000L }
            out.writeBytes(scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
        return out
    }

    @Test fun `every state renders`() {
        val files = listOf(
            render("stub", IslandState.STUB, ui),
            render("idle", IslandState.IDLE, ui),
            render("active-now-playing", IslandState.ACTIVE, ui),
            render("active-now-playing-light", IslandState.ACTIVE, ui, dark = false),
            render("expanded", IslandState.EXPANDED, ui),
            render("daemon-stopped", IslandState.IDLE, IslandUi(link = Link.DOWN)),
            render("no-devices", IslandState.IDLE, IslandUi(link = Link.UP)),
        )
        files.forEach { assertTrue(it.length() > 1_000, "${it.name} looks empty (${it.length()} bytes)") }
    }

    @Test fun `music playing anywhere opens the notch and paused music folds away after a while`() {
        assertEquals(IslandState.ACTIVE, islandState(ui, hovered = false, expanded = false, nowMs = now))
        val paused = ui.copy(media = ui.media.copy(current = track.copy(playing = false)))
        assertEquals(IslandState.ACTIVE, islandState(paused, false, false, now))
        assertEquals(IslandState.STUB, islandState(paused, false, false, now + PAUSED_LINGER_MS))
        assertEquals(IslandState.IDLE, islandState(paused, true, false, now + PAUSED_LINGER_MS))
        assertEquals(IslandState.EXPANDED, islandState(ui, false, true, now))
        assertEquals(IslandState.IDLE, islandState(IslandUi(link = Link.DOWN), false, true, now), "daemon down says so instead of expanding")
    }

    @Test fun `the playhead is extrapolated locally and clamped`() {
        assertEquals(97_000, track.positionAt(now))
        assertEquals(97_000, track.model().positionAt(now), "shared row and API agree")
        assertEquals(243_000, track.positionAt(now + 10 * 60_000))
        assertEquals(95_000, track.copy(playing = false).positionAt(now))
        assertEquals("Spotify · Pixel 8", track.model().source)
        assertEquals("Chrome · this PC", pcTrack.model().source)
        assertEquals(listOf("n-tab"), ui.shareable.map { it.device })
        assertTrue(ui.copy(admin = false).shareable.isEmpty(), "only the admin can share")
    }
}
