package dev.connect.ui.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import dev.connect.api.model.NowPlaying
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.HairlineDivider
import dev.connect.ui.tokens.IslandCapsule
import dev.connect.ui.tokens.IslandState
import dev.connect.ui.tokens.NowPlayingRow

/** How many other sessions the expanded Island lists under the current one (§2: never six players at once). */
private const val MAX_OTHER_SESSIONS = 3

/** The whole Island: the capsule from ui-tokens, filled per state. */
@Composable
fun Island(
    state: IslandState,
    ui: IslandUi,
    art: (String?) -> ImageBitmap?,
    clock: () -> Long,
    actions: IslandActions,
    modifier: Modifier = Modifier,
) {
    IslandCapsule(state, ui.devices.map { it.dot }, modifier, onStubClick = { actions.expand(true) }) { s ->
        when (s) {
            IslandState.IDLE -> IdleRow(ui, actions)
            IslandState.ACTIVE -> ui.current?.let { c ->
                Box(Modifier.fillMaxSize().padding(ConnectTokens.Space.m), contentAlignment = Alignment.Center) {
                    Playing(c, art, clock, actions)
                }
            } ?: IdleRow(ui, actions)
            IslandState.EXPANDED -> Expanded(ui, art, clock, actions)
            IslandState.STUB -> Unit
        }
    }
}

@Composable
private fun Playing(c: NowPlaying, art: (String?) -> ImageBitmap?, clock: () -> Long, actions: IslandActions) {
    NowPlayingRow(
        model = c.model(),
        art = art(c.artworkHash),
        clock = clock,
        onPrev = { actions.control(c, "prev") },
        onToggle = { actions.control(c, "toggle") },
        onNext = { actions.control(c, "next") },
    )
}

/** Idle: device chips — or the one thing that needs saying (daemon stopped, nothing paired yet). */
@Composable
private fun IdleRow(ui: IslandUi, actions: IslandActions) {
    Row(
        Modifier.fillMaxSize().padding(horizontal = ConnectTokens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs, Alignment.CenterHorizontally),
    ) {
        when {
            ui.link == Link.DOWN -> ActionPill("Daemon stopped — start", actions::startDaemon, destructive = true, compact = true)
            ui.link == Link.CONNECTING -> BasicText("CONNECTING", style = ConnectTheme.type.label)
            ui.devices.isEmpty() -> ActionPill("Add a device", { actions.expand(true) }, glyph = Glyphs.PLUS, compact = true)
            else -> ui.devices.take(MAX_CHIPS).forEach { DeviceChip(it, Modifier.weight(1f, fill = false)) }
        }
    }
}

private const val MAX_CHIPS = 3

/** Expanded: the current track, the other sessions, one-tap sharing, and the fleet. */
@Composable
private fun Expanded(ui: IslandUi, art: (String?) -> ImageBitmap?, clock: () -> Long, actions: IslandActions) {
    val type = ConnectTheme.type
    val palette = ConnectTheme.palette
    Column(Modifier.fillMaxSize().padding(ConnectTokens.Space.m), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        val c = ui.current
        if (c != null) Playing(c, art, clock, actions) else BasicText("NOTHING PLAYING", style = type.label)
        val others = ui.media.sessions.filter { it !== c && (it.device != c?.device || it.sessionId != c.sessionId) }.take(MAX_OTHER_SESSIONS)
        if (others.isNotEmpty()) HairlineDivider()
        others.forEach { s ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
            ) {
                DotGlyph(if (s.playing) Glyphs.PLAY else Glyphs.PAUSE, color = palette.textSecondary)
                BasicText(s.headline, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val where = s.model().source
                BasicText(where.uppercase(), style = type.label, maxLines = 1)
            }
        }
        ui.shareable.take(2).forEach { p ->
            ActionPill("Show what's playing on ${p.name}", { actions.share(p) }, glyph = Glyphs.MUSIC, compact = true, modifier = Modifier.fillMaxWidth())
        }
        HairlineDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
            ui.devices.take(MAX_CHIPS).forEach { DeviceChip(it, Modifier.weight(1f, fill = false)) }
        }
    }
}
