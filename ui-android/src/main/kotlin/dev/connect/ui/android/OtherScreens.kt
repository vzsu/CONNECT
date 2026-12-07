package dev.connect.ui.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import dev.connect.ui.tokens.ComponentGallery
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.Glyphs

@Composable
fun TransfersScreen(state: StateSnapshot, controller: ConnectController, back: () -> Unit) {
    val progress by controller.progress.collectAsStateWithLifecycle()
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        item { BackRow("Transfers", back) }
        if (state.transfers.isEmpty()) item { Body("Nothing sent or received yet.", secondary = true) }
        items(state.transfers, key = { it.transferId }) { t ->
            TransferRow(t, progress[t.transferId], peerName(state, t.peer)) {
                if (!t.done) Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                    if (t.state == "PAUSED") {
                        ActionPill(
                            "Resume", { controller.act("t:${t.transferId}", "Couldn't resume") { transferAction(t.transferId, "resume") } }, compact = true,
                        )
                    } else {
                        ActionPill(
                            "Pause", { controller.act("t:${t.transferId}", "Couldn't pause") { transferAction(t.transferId, "pause") } }, compact = true,
                        )
                    }
                    ActionPill(
                        "Cancel", { controller.act("t:${t.transferId}", "Couldn't cancel") { transferAction(t.transferId, "cancel") } },
                        compact = true, destructive = true,
                    )
                }
            }
        }
    }
}

/** Manual address entry — rung 6 of the discovery ladder, "always available, never remove it". */
@Composable
fun AddDeviceScreen(controller: ConnectController, back: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val address = Format.address(text)
    val busy by controller.busy.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().padding(ConnectTokens.Space.m), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l)) {
        BackRow("Add device", back)
        Section("By address") {
            Body(
                "If a device doesn't appear under Nearby (some routers block discovery), enter the address shown by `connect status` on that device.",
                secondary = true,
            )
            TextInput(text, { text = it }, "192.168.1.20:47700", onDone = { address?.let { a -> controller.act("pair:addr", "Pairing failed") { pair(a) } } })
            Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                ActionPill(if ("pair:addr" in busy) "Pairing…" else "Pair", { address?.let { a -> controller.act("pair:addr", "Pairing failed") { pair(a) } } },
                    glyph = Glyphs.PAIR, enabled = address != null && "pair:addr" !in busy)
                ActionPill("Connect", { address?.let { a -> controller.act("connect:addr", "Couldn't connect") { connect(a) } } },
                    glyph = Glyphs.LINK, enabled = address != null)
            }
            if (text.isNotBlank() && address == null) Body("That doesn't look like an address — try 192.168.1.20 or 192.168.1.20:47700.", alert = true)
        }
    }
}

@Composable
fun SettingsScreen(state: StateSnapshot, platform: PlatformActions, go: (Route) -> Unit, back: () -> Unit) {
    val destination by platform.destination.collectAsStateWithLifecycle()
    val battery by platform.battery.collectAsStateWithLifecycle()
    val service by platform.service.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.l),
    ) {
        BackRow("Settings", back)

        Section("Received files") {
            Card(alert = destination.needsRepick) {
                KeyValue("Folder", destination.description)
                if (!destination.chosen) Body("No folder chosen yet — files are kept in CONNECT's own storage until you pick one.", secondary = true)
                destination.warning?.let { Body(it, secondary = true) }
                if (destination.needsRepick) Body("CONNECT can no longer write there.", alert = true)
                ActionPill(if (destination.chosen) "Change folder" else "Choose folder", platform::pickDestination, glyph = Glyphs.FILE)
            }
        }

        Section("Stay connected") {
            Card {
                KeyValue("Battery optimisation", if (battery.ignoringOptimizations) "Off for CONNECT" else "On")
                if (!battery.ignoringOptimizations) {
                    Body(
                        "Android pauses apps in the background to save battery. CONNECT needs to keep a quiet connection open so your devices can " +
                            "reach this one with the screen off.",
                        secondary = true,
                    )
                    ActionPill("Allow in background", platform::requestBatteryExemption, glyph = Glyphs.BATTERY)
                }
                ToggleRow("Start when the phone starts", battery.startOnBoot, platform::setStartOnBoot)
            }
            battery.oemBrand?.let { brand ->
                Card {
                    Title("$brand settings")
                    Body("These phones stop background apps on their own schedule, whatever Android's settings say. Do each step once:", secondary = true)
                    battery.oemSteps.forEachIndexed { i, step ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                            CapMatrixCell(
                                mode = if (i in battery.oemStepsDone) CapCellMode.PERSISTENT else CapCellMode.ASK_ONCE,
                                onCycle = { platform.setOemStepDone(i, i !in battery.oemStepsDone) },
                                contentDescription = "Step ${i + 1} done",
                            )
                            Body("${i + 1}. $step", Modifier.weight(1f))
                        }
                    }
                    ActionPill(if (battery.oemDeepLink) "Open $brand settings" else "Open app settings", platform::openOemSettings, glyph = Glyphs.GEAR)
                }
            }
        }

        Section("Service") {
            Card {
                KeyValue("Status", service.name.lowercase())
                Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                    if (service == ServiceStatus.PAUSED) ActionPill("Resume", platform::resumeService, glyph = Glyphs.PLAY)
                    else ActionPill("Pause", platform::pauseService, glyph = Glyphs.PAUSE)
                    ActionPill("Stop CONNECT", platform::stopService, destructive = true)
                }
            }
        }

        Section("This device") {
            Card {
                KeyValue("Name", state.node.name)
                KeyValue("Device id", state.node.id, mono = true)
                KeyValue("Role", if (state.node.admin) "admin" else "member")
                KeyValue("Listening on", "port ${state.node.listenPort}", mono = true)
                KeyValue("Local API", "127.0.0.1:${state.node.apiPort}", mono = true)
                KeyValue("Keys", state.node.keyStore)
                KeyValue("Version", state.node.version, mono = true)
            }
        }

        Section("Design") { ActionPill("Component gallery", { go(Route.Gallery) }) }
    }
}

@Composable
fun GalleryScreen(back: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(ConnectTokens.Space.m)) { BackRow("Gallery", back) }
        ComponentGallery()
    }
}
