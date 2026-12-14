package dev.connect.ui.android

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.connect.api.model.CapabilityInfo
import dev.connect.api.model.CapsMatrix
import dev.connect.api.model.DeviceView
import dev.connect.api.model.GrantView
import dev.connect.api.model.MediaPeer
import dev.connect.api.model.MediaSourceView
import dev.connect.api.model.MediaView
import dev.connect.api.model.NodeInfo
import dev.connect.api.model.NowPlaying
import dev.connect.api.model.PairingView
import dev.connect.api.model.PromptView
import dev.connect.api.model.StateSnapshot
import dev.connect.api.model.TransferDto
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Paths

/**
 * Draws every Android screen in both themes on a phone-sized window and writes PNGs to build/screens/, so the screens
 * themselves — not just the component gallery — can be checked against 07-design-system by eye.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xhdpi")
class ScreenRenderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private enum class Screen { HOME, DEVICE, PAIRING, TRANSFERS, SETTINGS, HOME_EMPTY }

    @Test
    fun `render every screen in both themes`() {
        var screen by mutableStateOf(Screen.HOME)
        var dark by mutableStateOf(true)
        // The now-playing playhead ticks every frame while music plays, so the UI is never "idle": drive the clock by hand.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember { ConnectController({ Paths.get("/nonexistent") }, scope) }
            ConnectTheme(dark = dark) {
                Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = ConnectTokens.Size.contentMax).fillMaxWidth()) {
                        Content(screen, controller)
                    }
                }
            }
        }
        val out = File("build/screens").apply { mkdirs() }
        for (d in listOf(true, false)) for (s in Screen.entries) {
            dark = d; screen = s
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(2_000) // let springs settle
            val root = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { root.draw(Canvas(bmp)) }
            File(out, "${s.name.lowercase()}-${if (d) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Composable
    private fun Content(screen: Screen, controller: ConnectController) {
        SideEffect {
            controller.mediaFeed.show(
                when (screen) {
                    Screen.HOME -> playing
                    Screen.HOME_EMPTY -> MediaView(source = MediaSourceView("needs_permission", "access is off", MediaView.ACTION_NOTIFICATION_ACCESS))
                    else -> MediaView.EMPTY
                },
            )
        }
        when (screen) {
            Screen.HOME -> HomeScreen(state, controller, platform, go = {})
            Screen.HOME_EMPTY -> HomeScreen(empty, controller, platform(oemBanner = true), go = {})
            Screen.DEVICE -> DeviceScreen(PC, state, controller, platform, back = {})
            Screen.PAIRING -> PairingScreen(pairing, controller)
            Screen.TRANSFERS -> TransfersScreen(state, controller, back = {})
            Screen.SETTINGS -> SettingsScreen(state, platform, go = {}, back = {})
        }
    }

    private val platform = platform(oemBanner = false)

    private fun platform(oemBanner: Boolean) = object : PlatformActions {
        override val service = MutableStateFlow(ServiceStatus.RUNNING)
        override val destination = MutableStateFlow(DestinationInfo("Download/CONNECT", chosen = true))
        override val battery = MutableStateFlow(
            BatteryInfo(
                ignoringOptimizations = !oemBanner,
                oemBrand = "Realme / Oppo / OnePlus",
                oemSteps = listOf(
                    "Settings → Battery → App battery management → CONNECT", "Allow background activity + Allow auto-launch", "Recents → lock CONNECT",
                ),
                oemStepsDone = if (oemBanner) setOf(0) else setOf(0, 1, 2),
                oemDeepLink = true,
            ),
        )
        override val reducedMotion = false
        override fun startService() = Unit
        override fun pauseService() = Unit
        override fun resumeService() = Unit
        override fun stopService() = Unit
        override fun pickFilesAndSend(deviceId: String) = Unit
        override fun pickDestination() = Unit
        override fun requestBatteryExemption() = Unit
        override fun openOemSettings() = Unit
        override fun setOemStepDone(index: Int, done: Boolean) = Unit
        override fun setStartOnBoot(on: Boolean) = Unit
        override fun refresh() = Unit
    }

    private companion object {
        val pcSong = NowPlaying(
            device = "7inofmxadci4v4co", deviceName = "Studio PC", sessionId = "spotify", app = "spotify.exe", appName = "Spotify",
            title = "Midnight City", artist = "M83", positionMs = 95_000, durationMs = 243_000, playing = true,
            asOfMs = System.currentTimeMillis(), canNext = true, canPrev = true, controllable = true,
        )
        val podcast = NowPlaying(
            device = "k3v9q2mxa7c4e8tb", deviceName = "Pixel 6a", local = true, sessionId = "pc#1", app = "com.google.android.apps.podcasts",
            appName = "Podcasts", title = "The Daily", positionMs = 600_000, durationMs = 1_800_000, controllable = true,
        )
        val playing = MediaView(pcSong, listOf(pcSong, podcast), MediaSourceView("ok"),
            listOf(MediaPeer("7inofmxadci4v4co", "Studio PC", "WINDOWS", read = true, control = true, shared = true)))
        const val SELF = "k3v9q2mxa7c4e8tb"
        const val PC = "7inofmxadci4v4co"
        const val PAD = "p2d8w5yq0rh6uz1n"
        val node = NodeInfo(SELF, "Pixel 6a", "ANDROID", admin = false, version = "0.1.0", ready = true, listenPort = 47700, apiPort = 47600,
            keyStore = "Android Keystore (AES-256-GCM wrapping key)", uptimeMs = 3_720_000)
        val devices = listOf(
            DeviceView(PC, "Studio PC", "WINDOWS", paired = true, connected = true, discovered = true, admin = true, address = "192.168.1.20:47700",
                rttMicros = 2_400, path = "LAN · UDP", batteryPct = null),
            DeviceView(PAD, "Redmi Pad", "ANDROID", paired = true, connected = false, discovered = false, batteryPct = 9, charging = false,
                lastSeen = System.currentTimeMillis() - 3_600_000),
            DeviceView("n4rz0q8l1m2k3j4h", "Narzo 50", "ANDROID", paired = false, connected = false, discovered = true, address = "192.168.1.31:47700"),
        )
        val caps = listOf(
            CapabilityInfo("file.send", "PERSISTENT", "low", true, "Send files"),
            CapabilityInfo("file.recv", "PERSISTENT", "low", true, "Receive files"),
            CapabilityInfo("clip.read", "ASK_ONCE", "medium", false, "Read the clipboard"),
            CapabilityInfo("input.inject", "PER_SESSION", "high", false, "Control the pointer and keyboard"),
            CapabilityInfo("fleet.ring", "PERSISTENT", "low", true, "Ring the device"),
        )
        val grants = listOf(
            GrantView("g1", PC, SELF, "file.send", "PERSISTENT", 0, null, PC, true),
            GrantView("g2", SELF, PC, "file.send", "PERSISTENT", 0, null, PC, true),
            GrantView("g3", PC, SELF, "fleet.ring", "PERSISTENT", 0, null, PC, true),
            GrantView("g4", PC, SELF, "input.inject", "PER_SESSION", 0, System.currentTimeMillis() + 1_800_000, PC, true),
        )
        val transfers = listOf(
            TransferDto("t1", "IN", PC, "holiday.mov", 2_400_000_000, 1_128_000_000, "ACTIVE", rateBps = 41_200_000),
            TransferDto("t2", "OUT", PC, "receipts-2026.pdf", 3_200_000, 3_200_000, "COMPLETE"),
            TransferDto("t3", "OUT", PAD, "notes.txt", 12_000, 0, "QUEUED"),
        )
        val state = StateSnapshot(node, devices, transfers, CapsMatrix(caps, grants, canEdit = false), pairings = emptyList(),
            prompts = listOf(PromptView("p1", PC, "Studio PC", "clip.read", null, createdAt = 0)), plugins = emptyList())
        val empty = StateSnapshot(node, emptyList(), emptyList(), CapsMatrix(caps, emptyList(), canEdit = false), emptyList(), emptyList(), emptyList())
        val pairing = PairingView("pr1", "482913", PC, "Studio PC", "WINDOWS", initiator = false, address = "192.168.1.20:47700")
    }
}
