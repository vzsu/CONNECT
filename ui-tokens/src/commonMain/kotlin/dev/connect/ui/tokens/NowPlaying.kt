package dev.connect.ui.tokens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.geometry.Size as GeometrySize

/**
 * The now-playing row: cover art, title, artist and source, a playhead bar, and prev / play-pause / next.
 *
 * Smoothness by construction: the playhead is extrapolated from one (position, time) pair every frame and read in the
 * draw phase only — the row itself recomposes once a second (for the time label) and when the model changes, never
 * per frame. [clock] supplies "now" in the same frame as [NowPlayingModel.asOfMs]; tests pass a fixed one.
 */
@Composable
fun NowPlayingRow(
    model: NowPlayingModel,
    art: ImageBitmap?,
    clock: () -> Long,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val palette = ConnectTheme.palette
    val type = ConnectTheme.type
    // A frame ticker that runs only while playing; everything reading it lives in draw or in derivedStateOf.
    val frame = remember { mutableLongStateOf(clock()) }
    LaunchedEffect(model.playing, model.asOfMs) {
        frame.longValue = clock()
        while (model.playing) withFrameMillis { frame.longValue = clock() }
    }
    val second by remember(model) { derivedStateOf { model.positionAt(frame.longValue) / MILLIS_PER_SECOND } }
    val artSize = if (large) ConnectTokens.Size.tile else ConnectTokens.Size.artwork
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        Artwork(art, artSize)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
            BasicText(
                model.title,
                style = type.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "${model.title}${model.artist?.let { ", $it" } ?: ""}, ${model.source}" },
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
                val sub = listOfNotNull(model.artist?.takeIf { it.isNotBlank() }, model.source).joinToString(" · ")
                BasicText(sub.uppercase(), style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (model.durationMs > 0) {
                    val at = formatPlayTime(second * MILLIS_PER_SECOND)
                    BasicText("$at / ${formatPlayTime(model.durationMs)}", style = type.label.copy(color = palette.textSecondary), maxLines = 1)
                }
            }
            PlayheadBar(model, frame::longValue)
            if (large) Controls(model, onPrev, onToggle, onNext)
        }
        if (!large) Controls(model, onPrev, onToggle, onNext)
    }
}

/** prev / play-pause / next — disabled, never hidden, when we may only watch. */
@Composable
private fun Controls(model: NowPlayingModel, onPrev: () -> Unit, onToggle: () -> Unit, onNext: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
        val can = model.controllable
        GlyphButton(Glyphs.PREV, "Previous", onPrev, enabled = can && model.canPrev)
        GlyphButton(
            if (model.playing) Glyphs.PAUSE else Glyphs.PLAY,
            if (model.playing) "Pause" else "Play",
            onToggle,
            enabled = can && model.canPlayPause,
            primary = true,
        )
        GlyphButton(Glyphs.NEXT, "Next", onNext, enabled = can && model.canNext)
    }
}

/** Cover art, or the music glyph on a plain tile while it is on its way (no blank frame, no spinner). */
@Composable
private fun Artwork(art: ImageBitmap?, size: androidx.compose.ui.unit.Dp) {
    val palette = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.tile)
    Box(Modifier.size(size).clip(shape).background(palette.surfaceHigh), contentAlignment = Alignment.Center) {
        if (art != null) {
            Image(art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(size))
        } else {
            DotGlyph(Glyphs.MUSIC, color = palette.textSecondary)
        }
    }
}

/** The playhead: computed and drawn in the draw phase from [now], so it glides at display rate without recomposing. */
@Composable
private fun PlayheadBar(model: NowPlayingModel, now: () -> Long) {
    val palette = ConnectTheme.palette
    Box(
        Modifier
            .fillMaxWidth()
            .height(ConnectTokens.Size.progress)
            .clearAndSetSemantics { }
            .drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(palette.surfaceHigh, cornerRadius = r)
                if (model.durationMs > 0) {
                    val f = (model.positionAt(now()).toFloat() / model.durationMs).coerceIn(0f, 1f)
                    val w = size.width * f
                    if (w > 0f) drawRoundRect(palette.textPrimary, size = GeometrySize(maxOf(w, size.height), size.height), cornerRadius = r)
                }
            },
    )
}

/** A round icon-only control. Sinks on press with the snappy spring, before the command goes anywhere. */
@Composable
fun GlyphButton(
    glyph: GlyphPattern,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
) {
    val palette = ConnectTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) GLYPH_PRESSED_SCALE else 1f, motionSpec(MotionRole.SNAPPY), label = "glyphPress")
    val fg = when {
        !enabled -> palette.textTertiary
        primary -> palette.ink
        else -> palette.textPrimary
    }
    Box(
        modifier
            .scale(scale)
            .size(ConnectTokens.Size.controlSmall)
            .clip(CircleShape)
            .background(if (primary && enabled) palette.textPrimary else palette.surfaceHigh)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        DotGlyph(glyph, color = fg)
    }
}

private const val GLYPH_PRESSED_SCALE = 0.92f
