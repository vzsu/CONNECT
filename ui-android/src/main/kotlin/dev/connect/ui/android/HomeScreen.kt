package dev.connect.ui.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.connect.api.model.DeviceView
import dev.connect.api.model.StateSnapshot
import dev.connect.api.model.TransferDto
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.DeviceChipModel
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.HairlineDivider
import dev.connect.ui.tokens.ProgressPill
import dev.connect.ui.tokens.StatBlock

@Composable
fun HomeScreen(state: StateSnapshot, controller: ConnectController, platform: PlatformActions, go: (Route) -> Unit) {
    val destination by platform.destination.collectAsStateWithLifecycle()
    val battery by platform.battery.collectAsStateWithLifecycle()
    val progress by controller.progress.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val media by controller.media.collectAsStateWithLifecycle()
    val art by controller.art.collectAsStateWithLifecycle()

    val paired = state.devices.filter { it.paired }.sortedWith(compareByDescending<DeviceView> { it.connected }.thenBy { it.name })
    val nearby = state.devices.filter { !it.paired && it.discovered && it.address != null }
    val active = state.transfers.filter { !it.done }
    val connected = paired.count { it.connected }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        item("header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("CONNECT")
                    Title(state.node.name)
                }
                Box(
                    Modifier.clip(RoundedCornerShape(ConnectTokens.Radius.pill))
                        .clickable(role = Role.Button, onClickLabel = "Settings") { go(Route.Settings) }
                        .padding(ConnectTokens.Space.s),
                ) { DotGlyph(Glyphs.GEAR, dotSize = ConnectTokens.Size.glyphDotLarge, contentDescription = "Settings") }
            }
        }
        item("stats") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l), verticalAlignment = Alignment.Bottom) {
                StatBlock("$connected", "Connected")
                StatBlock("${paired.size}", "Paired", large = false)
                StatBlock("${active.size}", "Moving", large = false)
            }
        }

        if (media.current != null || media.source.needsPermission || media.peers.isNotEmpty()) item("media") {
            NowPlayingSection(media, art, controller, platform)
        }

        // --- Things to act on ---------------------------------------------------------------------------------
        state.prompts.forEach { p ->
            item("prompt-${p.id}") {
                val what = state.caps.capabilities.firstOrNull { it.cap == p.cap }?.description?.replaceFirstChar { it.lowercase() } ?: p.cap
                Banner(Glyphs.LOCK, "${p.peerName} wants to $what${p.detail?.let { " — $it" } ?: ""}") {
                    ActionPill("Deny", { controller.act("prompt:${p.id}", "Couldn't answer") { answer(p.id, false) } }, compact = true)
                    ActionPill("Allow", { controller.act("prompt:${p.id}", "Couldn't answer") { answer(p.id, true) } }, compact = true)
                }
            }
        }
        if (destination.needsRepick) item("repick") {
            Banner(Glyphs.ALERT, "CONNECT lost access to ${destination.description}. Choose where received files go.", alert = true) {
                ActionPill("Choose folder", platform::pickDestination, compact = true)
            }
        }
        if (paired.isNotEmpty() && !battery.ignoringOptimizations) item("battery") {
            Banner(Glyphs.BATTERY, "To stay connected while the screen is off, CONNECT needs to be excluded from battery optimisation.") {
                ActionPill("Allow", platform::requestBatteryExemption, compact = true)
            }
        }
        if (paired.isNotEmpty() && battery.oemBrand != null && battery.oemStepsDone.size < battery.oemSteps.size) item("oem") {
            val stepsLeft = battery.oemSteps.size - battery.oemStepsDone.size
            Banner(Glyphs.ALERT, "${battery.oemBrand} phones stop background apps unless told not to. $stepsLeft step(s) left.") {
                ActionPill("Show steps", { go(Route.Settings) }, compact = true)
            }
        }

        // --- Devices --------------------------------------------------------------------------------------------
        item("devices") {
            Section("Devices", trailing = { ActionPill("Add", { go(Route.AddDevice) }, glyph = Glyphs.PLUS, compact = true) }) {
                if (paired.isEmpty()) Body("No paired devices yet. Devices running CONNECT on this network appear under Nearby.", secondary = true)
                paired.forEach { d -> DeviceChip(chipModel(d), expanded = true, onClick = { go(Route.Device(d.id)) }) }
            }
        }
        item("nearby") {
            Section("Nearby") {
                if (nearby.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                        DotGlyph(Glyphs.SEARCH, color = ConnectTheme.palette.textSecondary)
                        Body("Looking for devices on this network…", secondary = true)
                    }
                }
                nearby.forEach { d ->
                    Card {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
                            DotGlyph(Glyphs.forPlatform(d.platform), dotSize = ConnectTokens.Size.glyphDotLarge)
                            Column(Modifier.weight(1f)) { Title(d.name); Mono(d.address ?: "") }
                            ActionPill(
                                if ("pair:${d.id}" in busy) "Pairing…" else "Pair",
                                { controller.act("pair:${d.id}", "Pairing failed") { pair(d.address!!) } },
                                glyph = Glyphs.PAIR, enabled = "pair:${d.id}" !in busy,
                            )
                        }
                    }
                }
            }
        }

        // --- Transfers ------------------------------------------------------------------------------------------
        if (state.transfers.isNotEmpty()) item("transfers") {
            Section("Transfers", trailing = { ActionPill("All", { go(Route.Transfers) }, compact = true) }) {
                (active.ifEmpty { state.transfers.take(3) }).take(3).forEach { t ->
                    TransferRow(t, progress[t.transferId], peerName(state, t.peer))
                }
            }
        }
    }
}

@Composable
fun TransferRow(t: TransferDto, live: Progress?, peer: String, actions: @Composable () -> Unit = {}) {
    val bytes = live?.bytes ?: t.bytes
    val rate = live?.rateBps ?: t.rateBps
    val failed = t.state == "FAILED"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            DotGlyph(
                if (t.direction == "OUT") Glyphs.SEND else Glyphs.RECEIVE,
                color = if (failed) ConnectTheme.palette.accent else ConnectTheme.palette.textPrimary,
            )
            Body(t.name, Modifier.weight(1f))
            Mono(
                if (t.done) t.state.lowercase()
                else listOf("${(Format.percent(bytes, t.size) * 100).toInt()}%", Format.rate(rate)).filter { it.isNotEmpty() }.joinToString(" · "),
            )
        }
        if (!t.done) {
            val percent = Format.percent(bytes, t.size)
            ProgressPill(percent, error = failed, contentDescription = "${t.name}, ${(percent * 100).toInt()} percent")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("${if (t.direction == "OUT") "to" else "from"} $peer · ${Format.bytes(t.size)}", Modifier.weight(1f))
            actions()
        }
        t.error?.let { Body(it, alert = true) }
        HairlineDivider(Modifier.padding(top = ConnectTokens.Space.xs))
    }
}

fun peerName(state: StateSnapshot, id: String) = state.devices.firstOrNull { it.id == id }?.name ?: id.take(8)

fun chipModel(d: DeviceView) = DeviceChipModel(
    name = d.name,
    platform = d.platform,
    connected = d.connected,
    batteryPct = d.batteryPct,
    charging = d.charging == true,
    error = d.needsRepair,
    detail = when {
        d.needsRepair -> "needs re-pairing"
        d.connected ->
            listOfNotNull(d.path.uppercase().takeIf { it.isNotBlank() }, Format.micros(d.rttMicros).takeIf { d.rttMicros > 0 })
                .joinToString(" · ").ifEmpty { null }
        d.discovered -> "nearby"
        else -> null
    },
)
