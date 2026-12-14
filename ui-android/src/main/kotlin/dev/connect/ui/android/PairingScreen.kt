package dev.connect.ui.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.connect.api.model.DeviceView
import dev.connect.api.model.PairingView
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.ConnectedLink
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs

/**
 * FR-1.2: the six-digit code both screens show, compared by a human. The numerals are the hero — dot-matrix at
 * display size — because this comparison is the whole security of pairing.
 */
@Composable
fun PairingScreen(p: PairingView, controller: ConnectController) {
    val busy by controller.busy.collectAsStateWithLifecycle()
    val working = "confirm:${p.id}" in busy
    Column(
        Modifier.fillMaxSize().padding(ConnectTokens.Space.l),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m), verticalAlignment = Alignment.CenterVertically) {
            DotGlyph(Glyphs.PHONE, dotSize = ConnectTokens.Size.glyphDotLarge)
            DotGlyph(Glyphs.PAIR, dotSize = ConnectTokens.Size.glyphDotLarge, color = ConnectTheme.palette.textSecondary)
            DotGlyph(Glyphs.forPlatform(p.platform), dotSize = ConnectTokens.Size.glyphDotLarge)
        }
        Label(if (p.initiator) "Pairing with" else "Pairing request from")
        Title(p.name)
        BasicText(
            Format.sas(p.sas),
            Modifier.semantics { contentDescription = "Code ${p.sas.toList().joinToString(" ")}" },
            style = ConnectTheme.type.displayLarge.copy(textAlign = TextAlign.Center),
        )
        Body("Check that ${p.name} shows exactly the same code.", secondary = true, align = TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            ActionPill(
                "Doesn't match",
                { controller.act("confirm:${p.id}", "Couldn't cancel pairing") { confirm(p.id, accept = false) } },
                destructive = true, enabled = !working,
            )
            ActionPill(
                if (working) "Pairing…" else "Codes match",
                { controller.act("confirm:${p.id}", "Pairing failed") { confirm(p.id, accept = true) } },
                glyph = Glyphs.CHECK, enabled = !working,
            )
        }
        Mono(p.address)
    }
}

/** Right after pairing: this phone, the link filling in, the other device lighting up — the Island shows the same. */
@Composable
fun ConnectedScreen(device: DeviceView) {
    Column(
        Modifier.fillMaxSize().padding(ConnectTokens.Space.l),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ConnectedLink(
            Glyphs.PHONE,
            Glyphs.forPlatform(device.platform),
            key = device.id,
            dotSize = ConnectTokens.Size.glyphDotLarge,
            contentDescription = "${device.name} connected",
        )
        Label("Connected")
        Title(device.name)
        Body("Files can go both ways now. Share anything to CONNECT, or drop it on the Island on the PC.", secondary = true, align = TextAlign.Center)
    }
}
