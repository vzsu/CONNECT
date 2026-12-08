package dev.connect.ui.desktop.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.connect.api.model.CapsMatrix
import dev.connect.api.model.DeviceView
import dev.connect.api.model.PairingView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.desktop.island.NearbyRow
import dev.connect.ui.desktop.island.chip
import dev.connect.ui.desktop.island.formatSas
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.CapCellMode
import dev.connect.ui.tokens.CapMatrixCell
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.HairlineDivider

private const val HOUR_MS = 60 * 60 * 1000L

/** FR-1.2 in the window too: the six digits to compare, and the two answers. */
@Composable
internal fun PendingPairing(p: PairingView, actions: Actions) {
    Card(alert = true) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
            DotGlyph(Glyphs.forPlatform(p.platform), dotSize = ConnectTokens.Size.glyphDotLarge)
            Column(Modifier.weight(1f)) {
                Label(if (p.initiator) "Pairing with" else "Pairing request from")
                Title(p.name)
            }
            BasicText(formatSas(p.sas), style = ConnectTheme.type.displayMed)
        }
        Body("Pair only if ${p.name} shows exactly the same code.", secondary = true)
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            ActionPill("Doesn't match", { actions.run("COULDN'T CANCEL") { it.confirm(p.id, sas = p.sas, accept = false) } }, destructive = true)
            ActionPill(
                "Codes match",
                { actions.run("PAIRING FAILED", "Paired with ${p.name}") { it.confirm(p.id, sas = p.sas, accept = true) } },
                glyph = Glyphs.CHECK,
            )
        }
    }
}

@Composable
internal fun DevicesSection(state: StateSnapshot, actions: Actions) {
    val paired = state.devices.filter { it.paired }
    val nearby = state.devices.filter { !it.paired && it.discovered && it.address != null }
    Section("Devices") {
        if (paired.isEmpty()) Card { Body("No devices paired yet. Open CONNECT on your phone on the same Wi-Fi, then pair it below.") }
        paired.forEach { PairedDevice(it, state, actions) }
    }
    Section("Nearby") {
        Card {
            if (nearby.isEmpty()) Body("No unpaired devices running CONNECT on this network.", secondary = true)
            nearby.forEach { d -> NearbyRow(d) { actions.run("PAIRING FAILED", "Compare the code on both screens") { c -> d.address?.let { c.pair(it) } } } }
        }
    }
}

@Composable
private fun PairedDevice(d: DeviceView, state: StateSnapshot, actions: Actions) {
    var open by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    Card(alert = d.needsRepair) {
        DeviceChip(d.chip(), expanded = true)
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            ActionPill(if (open) "Hide capabilities" else "Capabilities", { open = !open }, glyph = Glyphs.LOCK, compact = true)
            ActionPill(
                if (armed) "Unpair ${d.name}? Click again" else "Unpair",
                {
                    if (armed) actions.run("COULDN'T UNPAIR", "Unpaired ${d.name}") { it.unpair(d.id) }
                    armed = !armed
                },
                destructive = true,
                glyph = Glyphs.UNLINK,
                compact = true,
            )
        }
        if (open) CapsTable(state.caps, self = state.node.id, peer = d.id, peerName = d.name, actions)
    }
}

/**
 * capability-model.md "The UI this implies": per capability, what the other device may do here and what this PC may do
 * there. Click cycles the mode (admin only); long-press grants it for an hour.
 */
@Composable
private fun CapsTable(caps: CapsMatrix, self: String, peer: String, peerName: String, actions: Actions) {
    HairlineDivider()
    if (!caps.canEdit) Label("Set by your admin device")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f))
        Column(Modifier.width(ConnectTokens.Size.tile)) { Label(peerName); Label("on this PC") }
        Column(Modifier.width(ConnectTokens.Size.tile)) { Label("This PC"); Label("on $peerName") }
    }
    caps.capabilities.forEach { info ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Mono(info.cap)
                Body(info.description, secondary = true)
            }
            listOf(peer to self, self to peer).forEach { (subject, obj) ->
                val g = caps.grants.firstOrNull { it.subject == subject && it.obj == obj && it.cap == info.cap && it.valid }
                val mode = CapCellMode.of(g?.mode)
                Box(Modifier.width(ConnectTokens.Size.tile), contentAlignment = Alignment.CenterStart) {
                    CapMatrixCell(
                        mode = mode,
                        enabled = caps.canEdit,
                        expiring = g?.expiresAt != null,
                        contentDescription = "${info.cap}, ${if (subject == peer) "$peerName on this PC" else "this PC on $peerName"}",
                        onCycle = { next ->
                            actions.run("COULDN'T CHANGE ${info.cap.uppercase()}") {
                                if (next == CapCellMode.DENIED) it.revoke(subject, obj, info.cap) else it.grant(subject, obj, info.cap, next.name)
                            }
                        },
                        onLongPress = {
                            val m = if (mode == CapCellMode.DENIED) CapCellMode.PER_SESSION else mode
                            actions.run("COULDN'T SET EXPIRY") { it.grant(subject, obj, info.cap, m.name, expiresAt = System.currentTimeMillis() + HOUR_MS) }
                            Unit
                        }.takeIf { caps.canEdit },
                    )
                }
            }
        }
    }
    Label("● persistent  ◐ per-session  ○ ask each time  · denied")
}
