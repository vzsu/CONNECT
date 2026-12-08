package dev.connect.ui.tokens

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp

/**
 * The "you're connected" moment, shared by the Island and the phone so both ends show the same thing: this device's
 * glyph, a dotted link that fills in from here to there, and the other device's glyph lighting up as the link lands.
 * Driven by [Motion.emphasis] (a spring, so it can be interrupted and re-keyed); reduced motion gets the 100 ms fade.
 *
 * [key] restarts the animation — pass the peer id so a second connection plays it again.
 */
@Composable
fun ConnectedLink(
    from: GlyphPattern,
    to: GlyphPattern,
    key: Any,
    modifier: Modifier = Modifier,
    dotSize: Dp = ConnectTokens.Size.glyphDot,
    contentDescription: String = "Connected",
) {
    val palette = ConnectTheme.palette
    val progress = remember(key) { Animatable(0f) }
    val spec = motionSpec(MotionRole.EMPHASIS)
    LaunchedEffect(key) { progress.animateTo(1f, spec) }
    val p = progress.value.coerceIn(0f, 1f)
    Row(
        modifier.semantics { this.contentDescription = contentDescription },
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DotGlyph(from, dotSize = dotSize, color = palette.textPrimary)
        val pitch = dotSize * DOT_PITCH
        Canvas(Modifier.size(pitch * LINK_DOTS * LINK_SPACING, pitch * to.size)) {
            val step = size.width / LINK_DOTS
            val r = dotSize.toPx() / 2 * LINK_DOT_SCALE
            for (i in 0 until LINK_DOTS) {
                // Each dot lights in turn as the spring sweeps past it: the link travels from here to there.
                val lit = (p * (LINK_DOTS + 1) - i).coerceIn(0f, 1f)
                drawCircle(palette.textTertiary, r, Offset(step * i + step / 2, size.height / 2))
                if (lit > 0f) drawCircle(palette.textPrimary.copy(alpha = lit), r, Offset(step * i + step / 2, size.height / 2))
            }
        }
        DotGlyph(to, dotSize = dotSize, color = lerp(palette.textTertiary, palette.textPrimary, p))
    }
}

private const val LINK_DOTS = 7
private const val LINK_SPACING = 1.5f
private const val LINK_DOT_SCALE = 1.4f
