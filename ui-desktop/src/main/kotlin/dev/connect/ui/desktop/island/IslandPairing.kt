package dev.connect.ui.desktop.island

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.DeviceView
import dev.connect.api.model.PairingView
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.ConnectedLink
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One call to the local API, off the UI thread; a failure becomes the Island's notice line. */
internal fun CoroutineScope.api(failure: String, report: (String) -> Unit, block: suspend (ConnectClient) -> Unit) =
    launch(Dispatchers.IO) {
        runCatching { ConnectClient.fromHome(ConnectClient.defaultHome()).use { block(it) } }
            .onFailure { report("$failure: ${it.message ?: it::class.simpleName}".uppercase()) }
    }

private const val SAS_GROUP = 3

/** "843112" → "843 112", as both screens print it. */
internal fun formatSas(sas: String) = if (sas.length == SAS_GROUP * 2) sas.chunked(SAS_GROUP).joinToString(" ") else sas

/**
 * FR-1.2 on the PC: the six digits both screens show, compared by a person. The Island takes over its expanded size
 * while a pairing waits — the comparison is the whole security of pairing, so nothing else competes with it.
 */
@Composable
internal fun PairingCard(p: PairingView, onAnswer: (accept: Boolean) -> Unit) {
    val type = ConnectTheme.type
    Column(
        Modifier.fillMaxSize().padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m), verticalAlignment = Alignment.CenterVertically) {
            DotGlyph(Glyphs.LAPTOP, dotSize = ConnectTokens.Size.glyphDotLarge)
            DotGlyph(Glyphs.PAIR, dotSize = ConnectTokens.Size.glyphDotLarge, color = ConnectTheme.palette.textSecondary)
            DotGlyph(Glyphs.forPlatform(p.platform), dotSize = ConnectTokens.Size.glyphDotLarge)
        }
        BasicText(if (p.initiator) "PAIRING WITH" else "PAIRING REQUEST FROM", style = type.label)
        BasicText(p.name, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        BasicText(
            formatSas(p.sas),
            Modifier.semantics { contentDescription = "Code ${p.sas.toList().joinToString(" ")}" },
            style = type.displayMed.copy(textAlign = TextAlign.Center),
        )
        BasicText(
            "Check that ${p.name} shows exactly the same code.",
            style = type.body.copy(color = ConnectTheme.palette.textSecondary, textAlign = TextAlign.Center),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            ActionPill("Doesn't match", { onAnswer(false) }, destructive = true, compact = true)
            ActionPill("Codes match", { onAnswer(true) }, glyph = Glyphs.CHECK, compact = true)
        }
    }
}

/** The moment a device comes online: this laptop, the link filling in, the device lighting up. */
@Composable
internal fun ConnectedMoment(device: DeviceView) {
    val type = ConnectTheme.type
    Row(
        Modifier.fillMaxSize().padding(horizontal = ConnectTokens.Space.l),
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConnectedLink(
            Glyphs.LAPTOP,
            Glyphs.forPlatform(device.platform, device.chip().tablet),
            key = device.id,
            dotSize = ConnectTokens.Size.glyphDotLarge,
            contentDescription = "${device.name} connected",
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
            BasicText(device.name, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText("CONNECTED", style = type.label)
        }
    }
}

/** A device on this network running CONNECT that is not paired yet, with the one action that matters. */
@Composable
internal fun NearbyRow(device: DeviceView, onPair: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        DotGlyph(Glyphs.forPlatform(device.platform, device.chip().tablet), color = ConnectTheme.palette.textSecondary)
        Column(Modifier.weight(1f)) {
            BasicText(device.name, style = ConnectTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            device.address?.let { BasicText(it, style = ConnectTheme.type.mono, maxLines = 1) }
        }
        ActionPill("Pair", onPair, glyph = Glyphs.PAIR, compact = true)
    }
}
