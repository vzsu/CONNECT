package dev.connect.ui.tokens

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

/** app-shell.md: the four destinations, in this order, on every device. */
enum class NavDestination(val label: String, val glyph: GlyphPattern) {
    HOME("Home", Glyphs.HOME),
    CONTROLS("Controls", Glyphs.CURSOR),
    APPS("Apps", Glyphs.GRID),
    FILES("Files", Glyphs.FILE),
}

/** The phone's bottom bar: four equal slots, glyph over label; only colour changes, on the snappy spring. */
@Composable
fun Dock(selected: NavDestination, onSelect: (NavDestination) -> Unit, modifier: Modifier = Modifier) {
    val p = ConnectTheme.palette
    Column(modifier.fillMaxWidth().background(p.surface)) {
        HairlineDivider()
        Row(Modifier.fillMaxWidth().height(ConnectTokens.Size.control + ConnectTokens.Space.s * 2), verticalAlignment = Alignment.CenterVertically) {
            NavDestination.entries.forEach { d ->
                val color by animateColorAsState(if (d == selected) p.textPrimary else p.textSecondary, motionSpecOf(MotionRole.SNAPPY), label = "dock")
                Column(
                    Modifier.weight(1f).fillMaxHeight()
                        .semantics { this.selected = d == selected }
                        .clickable(role = Role.Tab, onClickLabel = d.label) { onSelect(d) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs, Alignment.CenterVertically),
                ) {
                    DotGlyph(d.glyph, dotSize = ConnectTokens.Size.glyphDotLarge, color = color)
                    BasicText(d.label.uppercase(), style = ConnectTheme.type.label.copy(color = color), maxLines = 1)
                }
            }
        }
    }
}

/**
 * The tablet's and PC's rail: this device at the top, the four destinations, then [footer] (Settings, Admin) at the
 * bottom. The selected item sits on a surfaceHigh pill.
 */
@Composable
fun Sidebar(
    deviceName: String,
    deviceGlyph: GlyphPattern,
    selected: NavDestination?,
    onSelect: (NavDestination) -> Unit,
    modifier: Modifier = Modifier,
    footer: @Composable ColumnScope.() -> Unit = {},
) {
    Column(
        modifier.width(ConnectTokens.Size.sidebar).fillMaxHeight().background(ConnectTheme.palette.surface).padding(ConnectTokens.Space.s),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs),
    ) {
        Row(
            Modifier.padding(ConnectTokens.Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        ) {
            DotGlyph(deviceGlyph, color = ConnectTheme.palette.textPrimary)
            BasicText(deviceName, style = ConnectTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        HairlineDivider()
        NavDestination.entries.forEach { d -> SidebarItem(d.label, d.glyph, d == selected) { onSelect(d) } }
        Box(Modifier.weight(1f))
        HairlineDivider()
        footer()
    }
}

/** One rail entry; also used for the footer's Settings and Admin. */
@Composable
fun SidebarItem(label: String, glyph: GlyphPattern, selected: Boolean, onClick: () -> Unit) {
    val p = ConnectTheme.palette
    val color by animateColorAsState(if (selected) p.textPrimary else p.textSecondary, motionSpecOf(MotionRole.SNAPPY), label = "rail")
    Row(
        Modifier.fillMaxWidth().height(ConnectTokens.Size.control).clip(RoundedCornerShape(ConnectTokens.Radius.pill))
            .background(if (selected) p.surfaceHigh else p.surface)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClickLabel = label, onClick = onClick)
            .padding(horizontal = ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
    ) {
        DotGlyph(glyph, color = color)
        BasicText(label, style = ConnectTheme.type.body.copy(color = color), maxLines = 1)
    }
}
