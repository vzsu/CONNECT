package dev.connect.ui.tokens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.geometry.Size as GeometrySize

/*
 * visual-language-and-tokens.md "Component set": the ten components, built once here and used by both ui-android and
 * ui-desktop. Rules applied throughout: values only from ConnectTokens; motion only through motionSpec(); at most two
 * type sizes per component; status by shape first and colour second; accent only for alerts, errors, recording and
 * destructive actions.
 */

/** Centre-to-centre distance of dot-matrix dots, as a multiple of the dot diameter. */
internal const val DOT_PITCH = 1.5f
/** How far a pressed pill sinks. A ratio, not a design dimension. */
private const val PRESSED_SCALE = 0.96f
/** Where a capability mark starts when its mode changes; it springs back to full size with Motion.snappy. */
private const val CAP_POP_FROM = 0.6f

// --------------------------------------------------------------------------------------------------------------------
// DotGlyph — the component that carries the identity
// --------------------------------------------------------------------------------------------------------------------

/**
 * Renders a bitmap pattern as a grid of round dots. [unlit] draws the "off" dots too (the dot-matrix display look);
 * leave it null for a clean icon.
 */
@Composable
fun DotGlyph(
    pattern: GlyphPattern,
    modifier: Modifier = Modifier,
    dotSize: Dp = ConnectTokens.Size.glyphDot,
    color: Color = ConnectTheme.palette.textPrimary,
    unlit: Color? = null,
    contentDescription: String? = null,
) {
    val pitch = dotSize * DOT_PITCH
    val a11y = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription; role = Role.Image }
    } else {
        Modifier.clearAndSetSemantics { }
    }
    Canvas(modifier.size(pitch * pattern.size).then(a11y)) {
        val p = pitch.toPx()
        val r = dotSize.toPx() / 2
        for (y in 0 until pattern.size) for (x in 0 until pattern.size) {
            val c = if (pattern[x, y]) color else unlit ?: continue
            drawCircle(c, r, Offset(x * p + p / 2, y * p + p / 2))
        }
    }
}

/** The signature from the spec: a raw square bit pattern. */
@Composable
fun DotGlyph(pattern: BooleanArray, size: Int, dotSize: Dp, color: Color, modifier: Modifier = Modifier) =
    DotGlyph(GlyphPattern("custom", size, pattern), modifier, dotSize, color)

// --------------------------------------------------------------------------------------------------------------------
// DeviceDot — one device's state in the Island stub
// --------------------------------------------------------------------------------------------------------------------

enum class DotState { CONNECTED, DISCONNECTED, ERROR }

/** 6 px: filled when connected, hollow when not, accent on an error (island-window.md "Device dots in the stub"). */
@Composable
fun DeviceDot(state: DotState, modifier: Modifier = Modifier, contentDescription: String? = null) {
    val palette = ConnectTheme.palette
    val hairline = ConnectTokens.Stroke.hairline
    val a11y = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription; stateDescription = state.name.lowercase() }
    } else {
        Modifier.clearAndSetSemantics { }
    }
    Canvas(modifier.size(ConnectTokens.Size.deviceDot).then(a11y)) {
        val r = size.minDimension / 2
        when (state) {
            DotState.CONNECTED -> drawCircle(palette.ok, r)
            DotState.DISCONNECTED -> {
                val w = hairline.toPx()
                drawCircle(palette.ok, r - w / 2, style = Stroke(w))
            }
            DotState.ERROR -> drawCircle(palette.accent, r)
        }
    }
}

// --------------------------------------------------------------------------------------------------------------------
// HairlineDivider
// --------------------------------------------------------------------------------------------------------------------

@Composable
fun HairlineDivider(modifier: Modifier = Modifier, vertical: Boolean = false) {
    val color = ConnectTheme.palette.stroke
    val w = ConnectTokens.Stroke.hairline
    Box(
        (if (vertical) modifier.width(w).fillMaxSize() else modifier.height(w).fillMaxWidth())
            .background(color)
            .clearAndSetSemantics { },
    )
}

// --------------------------------------------------------------------------------------------------------------------
// ActionPill — the button
// --------------------------------------------------------------------------------------------------------------------

/**
 * The only button. Default: raised grey pill. [destructive]: filled accent — the label stays the dark theme's
 * near-white in both themes because that is the pairing that clears 4.5:1 on red.
 */
@Composable
fun ActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    enabled: Boolean = true,
    glyph: GlyphPattern? = null,
    compact: Boolean = false,
) {
    val palette = ConnectTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) PRESSED_SCALE else 1f, motionSpec(MotionRole.SNAPPY), label = "press")
    val shape = RoundedCornerShape(ConnectTokens.Radius.pill)
    val background = when {
        !enabled -> palette.surface
        destructive -> palette.accent
        else -> palette.surfaceHigh
    }
    val foreground = when {
        !enabled -> palette.textTertiary
        destructive -> ConnectTokens.Color.textPrimary
        else -> palette.textPrimary
    }
    val border = when {
        focused -> palette.textPrimary
        destructive && enabled -> palette.accent
        else -> palette.stroke
    }
    Row(
        modifier
            .scale(scale)
            .height(if (compact) ConnectTokens.Size.controlSmall else ConnectTokens.Size.control)
            .clip(shape)
            .background(background)
            .border(if (focused) ConnectTokens.Stroke.emphasis else ConnectTokens.Stroke.hairline, border, shape)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s, Alignment.CenterHorizontally),
    ) {
        glyph?.let { DotGlyph(it, color = foreground) }
        BasicText(text.uppercase(), style = ConnectTheme.type.label.copy(color = foreground), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// --------------------------------------------------------------------------------------------------------------------
// ProgressPill — linear, never springy
// --------------------------------------------------------------------------------------------------------------------

/**
 * Transfer or task progress. Each new [fraction] is reached by straight-line interpolation over
 * [Motion.PROGRESS_LINEAR_MILLIS] — computed per frame here rather than through an animation spec, so there is no
 * easing and no overshoot. The bar is drawn in the draw phase; progress updates never recompose the caller.
 */
@Composable
fun ProgressPill(
    fraction: Float,
    modifier: Modifier = Modifier,
    error: Boolean = false,
    contentDescription: String? = null,
) {
    val palette = ConnectTheme.palette
    val target = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
    val reduced = LocalReducedMotion.current
    val shown = remember { mutableFloatStateOf(target) }
    LaunchedEffect(target, reduced) {
        val from = shown.floatValue
        if (reduced || from == target) {
            shown.floatValue = target
            return@LaunchedEffect
        }
        val span = Motion.PROGRESS_LINEAR_MILLIS * 1_000_000L
        val start = withFrameNanos { it }
        var now = start
        while (now - start < span) {
            shown.floatValue = from + (target - from) * ((now - start).toFloat() / span)
            now = withFrameNanos { it }
        }
        shown.floatValue = target
    }
    val fill = if (error) palette.accent else palette.textPrimary
    Box(
        modifier
            .fillMaxWidth()
            .height(ConnectTokens.Size.progress)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(target, 0f..1f)
                if (contentDescription != null) this.contentDescription = contentDescription
            }
            .drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(palette.surfaceHigh, cornerRadius = r)
                val w = size.width * shown.floatValue
                if (w > 0f) drawRoundRect(fill, size = GeometrySize(maxOf(w, size.height), size.height), cornerRadius = r)
            },
    )
}

// --------------------------------------------------------------------------------------------------------------------
// StatBlock — numerals as hero
// --------------------------------------------------------------------------------------------------------------------

/** A big dot-matrix numeral over a small caps label. Two type sizes, by rule. */
@Composable
fun StatBlock(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    large: Boolean = true,
    alignEnd: Boolean = false,
    alert: Boolean = false,
) {
    val palette = ConnectTheme.palette
    val type = ConnectTheme.type
    val align = if (alignEnd) TextAlign.End else TextAlign.Start
    Column(
        modifier.semantics(mergeDescendants = true) { },
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        BasicText(
            value,
            style = (if (large) type.displayLarge else type.displayMed).copy(
                color = if (alert) palette.accent else palette.textPrimary, textAlign = align,
            ),
            maxLines = 1,
        )
        BasicText(label.uppercase(), style = type.label.copy(textAlign = align), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// --------------------------------------------------------------------------------------------------------------------
// GridTile — dashboard square
// --------------------------------------------------------------------------------------------------------------------

/** Square dashboard tile: a dot-matrix glyph top-left, a numeral and its label bottom-left. */
@Composable
fun GridTile(
    glyph: GlyphPattern,
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    alert: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val palette = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.tile)
    Box(
        modifier
            // Earlier modifiers win: a caller's `fillMaxWidth().aspectRatio(1f)` in a grid overrides this default.
            .size(ConnectTokens.Size.tile)
            .clip(shape)
            .background(palette.surface)
            .border(ConnectTokens.Stroke.hairline, palette.stroke, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics(mergeDescendants = true) { }
            .padding(ConnectTokens.Space.m),
    ) {
        DotGlyph(glyph, Modifier.align(Alignment.TopStart), color = if (alert) palette.accent else palette.textPrimary)
        Column(Modifier.align(Alignment.BottomStart)) {
            BasicText(value, style = ConnectTheme.type.displayMed, maxLines = 1)
            BasicText(label.uppercase(), style = ConnectTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// --------------------------------------------------------------------------------------------------------------------
// CapMatrixCell — four states, tap to cycle
// --------------------------------------------------------------------------------------------------------------------

/** capability-model.md "The UI this implies": ● persistent · ◐ per-session · ○ ask each time · · denied. */
enum class CapCellMode(val legend: String) {
    PERSISTENT("persistent"),
    PER_SESSION("per-session"),
    ASK_ONCE("ask each time"),
    DENIED("denied");

    /** Tap order: from nothing, through the most guarded grant, up to persistent, and back. */
    fun next(): CapCellMode = when (this) {
        DENIED -> ASK_ONCE
        ASK_ONCE -> PER_SESSION
        PER_SESSION -> PERSISTENT
        PERSISTENT -> DENIED
    }

    companion object {
        /** From the API's grant mode (`PERSISTENT`/`PER_SESSION`/`ASK_ONCE`); no grant at all is [DENIED]. */
        fun of(grantMode: String?): CapCellMode = entries.firstOrNull { it.name == grantMode?.uppercase() } ?: DENIED
    }
}

/**
 * One cell of the capability matrix. Tap cycles the mode (the caller persists it and passes the new [mode] back);
 * long-press is where the caller offers an expiry. [expiring] draws a hairline ring around the mark.
 */
@Composable
fun CapMatrixCell(
    mode: CapCellMode,
    onCycle: (CapCellMode) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    expiring: Boolean = false,
    onLongPress: (() -> Unit)? = null,
    contentDescription: String? = null,
) {
    val palette = ConnectTheme.palette
    val reduced = LocalReducedMotion.current
    val pop = remember { Animatable(1f) }
    val last = remember { arrayOf(mode) }
    LaunchedEffect(mode) {
        if (last[0] != mode && !reduced) {
            pop.snapTo(CAP_POP_FROM)
            pop.animateTo(1f, Motion.snappy)
        }
        last[0] = mode
    }
    val mark = if (enabled) palette.textPrimary else palette.textTertiary
    val hairline = ConnectTokens.Stroke.hairline
    val markSize = ConnectTokens.Size.capMark
    val denied = ConnectTokens.Size.glyphDotLarge
    Canvas(
        modifier
            .size(ConnectTokens.Size.capCell)
            .combinedClickable(
                interactionSource = null,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onLongClick = onLongPress,
                onClick = { onCycle(mode.next()) },
            )
            .semantics {
                if (contentDescription != null) this.contentDescription = contentDescription
                stateDescription = mode.legend + if (expiring) ", expires" else ""
            },
    ) {
        val c = center
        val r = markSize.toPx() / 2 * pop.value
        val w = hairline.toPx()
        when (mode) {
            CapCellMode.PERSISTENT -> drawCircle(mark, r, c)
            CapCellMode.PER_SESSION -> {
                drawCircle(mark, r - w / 2, c, style = Stroke(w))
                drawArc(mark, 90f, 180f, true, topLeft = Offset(c.x - r, c.y - r), size = GeometrySize(r * 2, r * 2))
            }
            CapCellMode.ASK_ONCE -> drawCircle(mark, r - w / 2, c, style = Stroke(w))
            CapCellMode.DENIED -> drawCircle(palette.textSecondary, denied.toPx() / 2 * pop.value, c)
        }
        if (expiring) drawCircle(palette.textSecondary, size.minDimension / 2 - w, c, style = Stroke(w))
    }
}

// --------------------------------------------------------------------------------------------------------------------
// DeviceChip — name, battery, link
// --------------------------------------------------------------------------------------------------------------------

/** What a [DeviceChip] shows. UI-only, so ui-tokens stays independent of the API model. */
@Immutable
data class DeviceChipModel(
    val name: String,
    val platform: String,
    val connected: Boolean,
    val batteryPct: Int? = null,
    val charging: Boolean = false,
    val error: Boolean = false,
    /** Expanded variant's second line, e.g. "LAN · 3 ms". */
    val detail: String? = null,
    val tablet: Boolean = false,
) {
    val dot get() = when {
        error -> DotState.ERROR
        connected -> DotState.CONNECTED
        else -> DotState.DISCONNECTED
    }
    /** Low and not charging: the battery glyph turns accent (an alert, so the accent is earned). */
    val batteryLow get() = batteryPct != null && batteryPct <= LOW_BATTERY_PCT && !charging
    val batteryText get() = batteryPct?.let { "$it%" + if (charging) "+" else "" }

    companion object { const val LOW_BATTERY_PCT = 15 }
}

/**
 * One device. Compact: a pill with link dot, name and battery — what the Island's idle row shows. Expanded: a card
 * with the platform glyph, the name and one status line.
 */
@Composable
fun DeviceChip(
    device: DeviceChipModel,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val palette = ConnectTheme.palette
    val type = ConnectTheme.type
    val clickable = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    val status = buildString {
        append(device.name)
        append(if (device.connected) ", connected" else ", offline")
        if (device.error) append(", needs attention")
        device.batteryPct?.let { append(", battery $it%") }
        if (device.charging) append(", charging")
    }
    if (!expanded) {
        val shape = RoundedCornerShape(ConnectTokens.Radius.pill)
        Row(
            modifier
                .height(ConnectTokens.Size.controlSmall)
                .clip(shape)
                .background(palette.surfaceHigh)
                .then(clickable)
                .clearAndSetSemantics { contentDescription = status }
                .padding(horizontal = ConnectTokens.Space.m),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        ) {
            DeviceDot(device.dot)
            BasicText(device.name, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            device.batteryText?.let {
                if (device.batteryLow) DotGlyph(Glyphs.BATTERY, color = palette.accent)
                BasicText(it, style = type.mono.copy(color = palette.textPrimary, textAlign = TextAlign.End), maxLines = 1)
            }
        }
    } else {
        val shape = RoundedCornerShape(ConnectTokens.Radius.card)
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = ConnectTokens.Size.control)
                .clip(shape)
                .background(palette.surface)
                .border(ConnectTokens.Stroke.hairline, if (device.error) palette.accent else palette.stroke, shape)
                .then(clickable)
                .clearAndSetSemantics { contentDescription = status }
                .padding(ConnectTokens.Space.m),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
        ) {
            DotGlyph(
                Glyphs.forPlatform(device.platform, device.tablet),
                dotSize = ConnectTokens.Size.glyphDotLarge,
                color = if (device.connected) palette.textPrimary else palette.textSecondary,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
                BasicText(device.name, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                    DeviceDot(device.dot)
                    val line = listOfNotNull(if (device.connected) "connected" else "offline", device.detail).joinToString(" · ")
                    BasicText(line.uppercase(), style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            device.batteryText?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
                    DotGlyph(Glyphs.BATTERY, color = if (device.batteryLow) palette.accent else palette.textSecondary)
                    BasicText(it, style = type.label.copy(color = palette.textPrimary, textAlign = TextAlign.End), maxLines = 1)
                }
            }
        }
    }
}

// --------------------------------------------------------------------------------------------------------------------
// IslandCapsule — the Island shell, all four states
// --------------------------------------------------------------------------------------------------------------------

/** island-window.md: Stub ~120×10, Idle ~420×38, Active ~420×88, Expanded ~420×320. */
enum class IslandState(val width: Dp, val height: Dp) {
    STUB(ConnectTokens.Size.islandStubWidth, ConnectTokens.Size.islandStubHeight),
    IDLE(ConnectTokens.Size.islandWidth, ConnectTokens.Size.islandIdleHeight),
    ACTIVE(ConnectTokens.Size.islandWidth, ConnectTokens.Size.islandActiveHeight),
    EXPANDED(ConnectTokens.Size.islandWidth, ConnectTokens.Size.islandExpandedHeight);

    val pill get() = this == STUB || this == IDLE
}

/**
 * The Island shell. Owns its transitions: size and corner radius follow [Motion.emphasis] and, being springs,
 * retarget from wherever they are when [state] changes mid-flight (interruptible, anchored at the top centre where
 * the stub lives). The stub's content — one [DeviceDot] per device and the down-arrow — is drawn here; the other
 * three states render the caller's [content].
 */
@Composable
fun IslandCapsule(
    state: IslandState,
    dots: List<DotState>,
    modifier: Modifier = Modifier,
    onStubClick: () -> Unit = {},
    maxWidth: Dp = Dp.Infinity,
    content: @Composable BoxScope.(IslandState) -> Unit,
) {
    val palette = ConnectTheme.palette
    // app-shell.md: on a phone the capsule is min(islandWidth, screen − 2 × Space.m).
    val width by animateDpAsState(minOf(state.width, maxWidth), motionSpecOf(MotionRole.EMPHASIS), label = "islandWidth")
    val height by animateDpAsState(state.height, motionSpecOf(MotionRole.EMPHASIS), label = "islandHeight")
    val corner by animateDpAsState(
        if (state.pill) state.height / 2 else ConnectTokens.Radius.card,
        motionSpecOf(MotionRole.EMPHASIS),
        label = "islandCorner",
    )
    val shape = RoundedCornerShape(corner)
    val connected = dots.count { it == DotState.CONNECTED }
    Box(
        modifier
            .size(width, height)
            .clip(shape)
            .background(palette.surface)
            .border(ConnectTokens.Stroke.hairline, palette.stroke, shape)
            .semantics { stateDescription = "${state.name.lowercase()}, $connected of ${dots.size} devices connected" },
        contentAlignment = Alignment.TopCenter,
    ) {
        Crossfade(state, animationSpec = motionSpec(MotionRole.STANDARD), label = "islandContent") { s ->
            if (s == IslandState.STUB) {
                Row(
                    Modifier
                        .fillMaxSize()
                        .clickable(role = Role.Button, onClickLabel = "Expand", onClick = onStubClick)
                        .padding(horizontal = ConnectTokens.Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs, Alignment.CenterHorizontally),
                ) {
                    dots.forEach { DeviceDot(it) }
                    DotGlyph(Glyphs.CHEVRON_DOWN, dotSize = ConnectTokens.Size.glyphDotTiny, color = palette.textSecondary)
                }
            } else {
                Box(Modifier.fillMaxSize()) { content(s) }
            }
        }
    }
}
