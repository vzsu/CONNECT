package dev.connect.ui.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import dev.connect.api.model.MediaView
import dev.connect.api.model.NowPlaying
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.NowPlayingModel
import dev.connect.ui.tokens.NowPlayingRow

/** The API's session in the shape the shared row draws. */
fun NowPlaying.model() = NowPlayingModel(
    title = headline,
    artist = artist,
    source = if (local) "$appName · this phone" else "$appName · $deviceName",
    playing = playing,
    positionMs = positionMs,
    durationMs = durationMs,
    asOfMs = asOfMs,
    rate = rate,
    canPrev = canPrev,
    canNext = canNext,
    canPlayPause = canPlayPause,
    controllable = controllable,
)

/** How many sessions besides the current one the home screen lists. */
private const val MAX_OTHERS = 3

/** Home's "Now playing": the access prompt when Android blocks us, the current track with controls, the rest below. */
@Composable
fun NowPlayingSection(media: MediaView, art: Map<String, ImageBitmap>, controller: ConnectController, platform: PlatformActions) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l)) {
        NowPlayingContent(media, art, controller, platform)
    }
}

@Composable
private fun NowPlayingContent(media: MediaView, art: Map<String, ImageBitmap>, controller: ConnectController, platform: PlatformActions) {
    val current = media.current
    if (media.source.needsPermission) {
        Banner(Glyphs.MUSIC, "Allow notification access so CONNECT can show what's playing on this phone — here and on your PC.") {
            ActionPill("Allow", platform::openNotificationAccess, compact = true)
        }
    }
    if (current == null) {
        if (media.peers.isNotEmpty() && media.peers.none { it.read }) {
            Section("Now playing") {
                Body("To see your PC's music here, open the Island on the PC and tap \"Show what's playing\".", secondary = true)
            }
        }
        return
    }
    Section("Now playing") {
        Card {
            NowPlayingRow(
                model = current.model(),
                art = current.artworkHash?.let(art::get),
                clock = System::currentTimeMillis,
                onPrev = { controller.control(current, "prev") },
                onToggle = { controller.control(current, "toggle") },
                onNext = { controller.control(current, "next") },
                large = true,
            )
        }
        media.sessions.filter { it.device != current.device || it.sessionId != current.sessionId }.take(MAX_OTHERS).forEach { s ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                DotGlyph(if (s.playing) Glyphs.PLAY else Glyphs.PAUSE, color = ConnectTheme.palette.textSecondary)
                Body(s.headline, Modifier.weight(1f))
                Label(s.model().source)
            }
        }
    }
}
