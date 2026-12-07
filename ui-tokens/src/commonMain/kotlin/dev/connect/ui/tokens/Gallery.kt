package dev.connect.ui.tokens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * The preview gallery the ui-tokens acceptance criteria ask for: every component, every state, in whichever theme
 * the caller wraps it in. Both apps can show it on a debug screen; the desktop test renders it to PNG in both themes.
 */
@Composable
fun ComponentGallery(modifier: Modifier = Modifier) {
    val palette = ConnectTheme.palette
    val type = ConnectTheme.type
    val space = ConnectTokens.Space
    Column(
        modifier.background(palette.ink).padding(space.l),
        verticalArrangement = Arrangement.spacedBy(space.l),
    ) {
        Section("Island — stub · idle · active · expanded") {
            val dots = listOf(DotState.CONNECTED, DotState.CONNECTED, DotState.DISCONNECTED, DotState.ERROR)
            Column(verticalArrangement = Arrangement.spacedBy(space.m)) {
                IslandState.entries.forEach { s ->
                    IslandCapsule(s, dots) { state ->
                        GalleryIslandContent(state)
                    }
                }
            }
        }
        Section("DeviceChip — compact") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(space.s), verticalArrangement = Arrangement.spacedBy(space.s)) {
                galleryDevices.forEach { DeviceChip(it) }
            }
        }
        Section("DeviceChip — expanded") {
            Column(Modifier.width(ConnectTokens.Size.islandWidth), verticalArrangement = Arrangement.spacedBy(space.s)) {
                galleryDevices.forEach { DeviceChip(it, expanded = true) }
            }
        }
        Section("DeviceDot · ProgressPill") {
            Column(Modifier.width(ConnectTokens.Size.islandWidth), verticalArrangement = Arrangement.spacedBy(space.m)) {
                Row(horizontalArrangement = Arrangement.spacedBy(space.s), verticalAlignment = Alignment.CenterVertically) {
                    DotState.entries.forEach { DeviceDot(it) }
                }
                ProgressPill(0.62f)
                ProgressPill(0.18f, error = true)
            }
        }
        Section("StatBlock · GridTile") {
            Row(horizontalArrangement = Arrangement.spacedBy(space.l), verticalAlignment = Alignment.Bottom) {
                StatBlock("3", "Devices")
                StatBlock("2.4", "ms p50", large = false)
                StatBlock("12", "Errors", large = false, alert = true)
            }
            Row(Modifier.padding(top = space.m), horizontalArrangement = Arrangement.spacedBy(space.s)) {
                GridTile(Glyphs.PHONE, "3", "Devices")
                GridTile(Glyphs.FILE, "14", "Transfers")
                GridTile(Glyphs.ALERT, "1", "Needs repair", alert = true)
            }
        }
        Section("CapMatrixCell — tap to cycle") {
            Row(horizontalArrangement = Arrangement.spacedBy(space.s), verticalAlignment = Alignment.CenterVertically) {
                CapCellMode.entries.forEach { m ->
                    var mode by remember { mutableStateOf(m) }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CapMatrixCell(mode, { mode = it })
                        BasicText(mode.legend.uppercase(), style = type.label)
                    }
                }
                CapMatrixCell(CapCellMode.PER_SESSION, {}, expiring = true)
            }
        }
        Section("ActionPill · HairlineDivider") {
            Row(horizontalArrangement = Arrangement.spacedBy(space.s)) {
                ActionPill("Send", {}, glyph = Glyphs.SEND)
                ActionPill("Pair", {})
                ActionPill("Unpair", {}, destructive = true)
                ActionPill("Disabled", {}, enabled = false)
            }
            HairlineDivider(Modifier.padding(top = space.m))
        }
        Section("DotGlyph — ${Glyphs.all.size} patterns") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(space.m), verticalArrangement = Arrangement.spacedBy(space.m)) {
                Glyphs.all.forEach { DotGlyph(it, dotSize = ConnectTokens.Size.glyphDotLarge, unlit = palette.surfaceHigh) }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        BasicText(title.uppercase(), style = ConnectTheme.type.label)
        content()
    }
}

@Composable
private fun GalleryIslandContent(state: IslandState) {
    val space = ConnectTokens.Space
    when (state) {
        IslandState.STUB -> Unit
        IslandState.IDLE -> Row(
            Modifier.fillMaxWidth().padding(horizontal = space.xs, vertical = space.xs),
            horizontalArrangement = Arrangement.spacedBy(space.xs),
        ) {
            galleryDevices.take(2).forEach { DeviceChip(it) }
        }
        IslandState.ACTIVE -> Column(Modifier.padding(space.m), verticalArrangement = Arrangement.spacedBy(space.s)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DotGlyph(Glyphs.SEND)
                BasicText("  holiday.mov → Pixel 6a", style = ConnectTheme.type.body, modifier = Modifier.weight(1f))
                BasicText("41.2 MB/s", style = ConnectTheme.type.mono)
            }
            ProgressPill(0.47f)
        }
        IslandState.EXPANDED -> Column(Modifier.padding(space.m), verticalArrangement = Arrangement.spacedBy(space.s)) {
            Row(horizontalArrangement = Arrangement.spacedBy(space.l)) {
                StatBlock("3", "Devices", large = false)
                StatBlock("1", "Transfer", large = false)
            }
            HairlineDivider()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(space.s), verticalArrangement = Arrangement.spacedBy(space.s)) {
                galleryDevices.forEach { DeviceChip(it) }
            }
            HairlineDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText("holiday.mov", style = ConnectTheme.type.body, modifier = Modifier.weight(1f))
                BasicText("47%", style = ConnectTheme.type.mono)
            }
            ProgressPill(0.47f)
        }
    }
}

private val galleryDevices = listOf(
    DeviceChipModel("Pixel 6a", "ANDROID", connected = true, batteryPct = 82, detail = "LAN · 3 ms"),
    DeviceChipModel("Redmi Pad", "ANDROID", connected = true, batteryPct = 9, tablet = true, detail = "LAN · 5 ms"),
    DeviceChipModel("Narzo", "ANDROID", connected = false, batteryPct = 41, charging = true),
    DeviceChipModel("Laptop", "WINDOWS", connected = true, error = true, detail = "needs repair"),
)

/** Gallery wrapped in a theme — what the desktop test renders twice. */
@Composable
fun ThemedGallery(dark: Boolean) {
    ConnectTheme(dark = dark) {
        Box(Modifier.background(ConnectTheme.palette.ink)) { ComponentGallery() }
    }
}
