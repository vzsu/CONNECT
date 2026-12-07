package dev.connect.ui.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.CapCellMode
import dev.connect.ui.tokens.CapMatrixCell
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceDot
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.HairlineDivider
import dev.connect.ui.tokens.StatBlock

@Composable
fun DeviceScreen(id: String, state: StateSnapshot, controller: ConnectController, platform: PlatformActions, back: () -> Unit) {
    val d = state.devices.firstOrNull { it.id == id }
    val latency by controller.latency.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        BackRow("Device", back)
        if (d == null) {
            Body("This device is no longer paired.", secondary = true)
            return@Column
        }
        val model = chipModel(d)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
            DotGlyph(
                Glyphs.forPlatform(d.platform), dotSize = ConnectTokens.Size.glyphDotLarge,
                color = if (d.connected) ConnectTheme.palette.textPrimary else ConnectTheme.palette.textSecondary,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
                Title(d.name)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                    DeviceDot(model.dot)
                    Label(listOfNotNull(if (d.connected) "connected" else "offline", model.detail, d.platform.lowercase()).joinToString(" · "))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l), verticalAlignment = Alignment.Bottom) {
            d.batteryPct?.let { pct -> StatBlock("$pct", if (d.charging == true) "Battery % +" else "Battery %", alert = model.batteryLow) }
            StatBlock(if (d.connected && d.rttMicros > 0) Format.micros(d.rttMicros).substringBefore(' ') else "—",
                if (d.rttMicros in 1..999) "RTT µs" else "RTT ms", large = false)
        }

        if (d.needsRepair) Banner(Glyphs.ALERT, "This device's identity changed. Unpair it and pair again to trust it.", alert = true) {}

        Section("Actions") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                ActionPill("Send files", { platform.pickFilesAndSend(d.id) }, glyph = Glyphs.SEND, enabled = d.connected)
                ActionPill("Ring", { controller.act("ring:${d.id}", "Couldn't ring") { ring(d.id) } }, glyph = Glyphs.BELL, enabled = d.connected)
                ActionPill("Stop ringing", { controller.act("ring:${d.id}", "Couldn't stop") { ring(d.id, stop = true) } }, enabled = d.connected)
                ActionPill(
                    if ("latency:${d.id}" in busy) "Measuring…" else "Latency",
                    { controller.measureLatency(d.id) }, glyph = Glyphs.WIFI, enabled = d.connected && "latency:${d.id}" !in busy,
                )
                if (!d.connected && d.address != null) {
                    ActionPill("Reconnect", { controller.act("connect:${d.id}", "Couldn't connect") { connect(d.address!!) } }, glyph = Glyphs.LINK)
                }
            }
        }

        latency[d.id]?.let { l ->
            Section("Latency · ${l.samples} pings${if (l.lost > 0) " · ${l.lost} lost" else ""}") {
                Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l)) {
                    StatBlock(Format.micros(l.p50Micros), "p50", large = false)
                    StatBlock(Format.micros(l.p95Micros), "p95", large = false)
                    StatBlock(Format.micros(l.p99Micros), "p99", large = false, alert = l.lost > 0)
                }
            }
        }

        CapabilityMatrix(state, d.id, d.name, controller)

        Section("Pairing") {
            d.address?.let { KeyValue("Address", it, mono = true) }
            KeyValue("Device id", d.id, mono = true)
            var confirm by remember { mutableStateOf(false) }
            ActionPill(
                if (confirm) "Tap again to unpair" else "Unpair",
                { if (confirm) controller.act("unpair:${d.id}", "Couldn't unpair") { unpair(d.id); back() } else confirm = true },
                destructive = true,
            )
        }
    }
}

/**
 * capability-model.md "The UI this implies": one row per capability, two columns for this pair of devices —
 * what the other device may do here, and what this device may do there. Tap cycles the mode (admin only), long-press
 * grants it for an hour.
 */
@Composable
private fun CapabilityMatrix(state: StateSnapshot, peer: String, peerName: String, controller: ConnectController) {
    val self = state.node.id
    val caps = state.caps
    Section("Capabilities${if (caps.canEdit) "" else " · set by your admin device"}") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f))
            Column(Modifier.width(ConnectTokens.Size.tile)) { Label(peerName); Label("→ this device") }
            Column(Modifier.width(ConnectTokens.Size.tile)) { Label("This device"); Label("→ $peerName") }
        }
        HairlineDivider()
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
                            contentDescription = "${info.cap}, ${if (subject == peer) "$peerName on this device" else "this device on $peerName"}",
                            onCycle = { next ->
                                controller.act("cap:$subject:$obj:${info.cap}", "Couldn't change ${info.cap}") {
                                    if (next == CapCellMode.DENIED) revoke(subject, obj, info.cap) else grant(subject, obj, info.cap, next.name)
                                }
                            },
                            onLongPress = {
                                val m = if (mode == CapCellMode.DENIED) CapCellMode.PER_SESSION else mode
                                controller.act("cap:$subject:$obj:${info.cap}", "Couldn't set expiry") {
                                    grant(subject, obj, info.cap, m.name, expiresAt = System.currentTimeMillis() + HOUR_MS)
                                }
                            }.takeIf { caps.canEdit },
                        )
                    }
                }
            }
        }
        Label("● persistent  ◐ per-session  ○ ask each time  · denied")
    }
}

private const val HOUR_MS = 60 * 60 * 1000L
