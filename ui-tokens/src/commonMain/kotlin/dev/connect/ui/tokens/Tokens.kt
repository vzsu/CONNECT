package dev.connect.ui.tokens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.connect.ui.tokens.res.Res
import dev.connect.ui.tokens.res.doto_bold
import dev.connect.ui.tokens.res.doto_regular
import dev.connect.ui.tokens.res.jetbrains_mono_regular
import dev.connect.ui.tokens.res.space_grotesk_medium
import dev.connect.ui.tokens.res.space_grotesk_regular
import org.jetbrains.compose.resources.Font

/**
 * 07-design-system/visual-language-and-tokens.md, value for value. "Apple physics, Nothing pixels": monochrome ramp,
 * one red accent, dot-matrix numerals, grotesque body, 8 px grid, two shapes (pill and rounded rect).
 *
 * This is the ONLY place in the codebase allowed to contain a colour literal or a dimension literal
 * (`checkDesignTokens` rejects them in the UI modules).
 */
object ConnectTokens {

    object Color {
        // Base ramp — dark theme is primary; light is derived.
        val ink = Color(0xFF0A0A0A)           // near-black, backgrounds
        val surface = Color(0xFF151515)       // raised surfaces
        val surfaceHigh = Color(0xFF202020)   // controls
        val stroke = Color(0xFF2E2E2E)        // hairlines
        val textPrimary = Color(0xFFF2F2F2)
        val textSecondary = Color(0xFF8A8A8A)
        val textTertiary = Color(0xFF555555)

        // The one accent. Discipline here is the whole visual identity.
        val accent = Color(0xFFD71921)        // alerts, errors, recording, destructive

        // Functional status — deliberately muted so red stays loud.
        val ok = Color(0xFF7A7A7A)            // connected: grey, not green
        val warn = Color(0xFFB0B0B0)
    }

    /** Sizes, tracking and weights exactly as specified; the font families are bound by [ConnectTheme]. */
    object Type {
        // Display numerals and glyphs — the dot-matrix voice.
        val displayLarge = TextStyle(fontSize = 48.sp, letterSpacing = 0.02.em)
        val displayMed = TextStyle(fontSize = 28.sp)

        // Everything readable — a clean grotesque.
        val title = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium)
        val body = TextStyle(fontSize = 14.sp)
        val label = TextStyle(fontSize = 11.sp, letterSpacing = 0.08.em)  // ALL CAPS
        val mono = TextStyle(fontSize = 12.sp)  // ids, paths, logs
    }

    object Space {  // 8px grid
        val xs = 4.dp; val s = 8.dp; val m = 16.dp; val l = 24.dp; val xl = 40.dp
    }

    object Radius {
        val pill = 999.dp
        val card = 16.dp
        val tile = 12.dp
        val tight = 6.dp
    }

    object Stroke { val hairline = 1.dp; val emphasis = 2.dp }

    /** Component sizes the spec names explicitly (DeviceDot "6 px"), kept here so UI code holds no literals. */
    object Size {
        val deviceDot = 6.dp
        val glyphDotTiny = 1.dp      // chevrons inside the 10 px stub
        val glyphDot = 2.dp
        val glyphDotLarge = 3.dp
        val control = 40.dp          // 5 × 8 px grid: pills, inputs
        val controlSmall = 32.dp
        val progress = 4.dp
        val tile = 104.dp            // 13 × 8 px
        val artwork = 56.dp          // 7 × 8 px: cover art in the Island's 88 px Active state
        val capCell = 32.dp
        val capMark = 12.dp
        // island-window.md state sizes: stub ~120×10, idle ~420×38, active ~420×88, expanded ~420×320.
        val islandStubWidth = 120.dp
        val islandStubHeight = 10.dp
        val islandWidth = 420.dp
        val islandIdleHeight = 40.dp
        val islandActiveHeight = 88.dp
        val islandExpandedHeight = 320.dp
        val contentMax = 640.dp
        // app-shell.md: under compactMax the dock (bottom bar); at or over it, the sidebar.
        val compactMax = 600.dp
        val sidebar = 168.dp         // 21 × 8 px: fits the longest label ("Controls") at body size
    }
}

/** One resolved palette. Dark is primary; light inverts the ramp and keeps the accent identical. */
@Immutable
data class Palette(
    val ink: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val stroke: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val ok: Color,
    val warn: Color,
    val dark: Boolean,
) {
    companion object {
        val Dark = Palette(
            ConnectTokens.Color.ink, ConnectTokens.Color.surface, ConnectTokens.Color.surfaceHigh, ConnectTokens.Color.stroke,
            ConnectTokens.Color.textPrimary, ConnectTokens.Color.textSecondary, ConnectTokens.Color.textTertiary,
            ConnectTokens.Color.accent, ConnectTokens.Color.ok, ConnectTokens.Color.warn, dark = true,
        )

        /**
         * The ramp inverted channel by channel (0x0A → 0xF5 …), accent untouched. Two greys are nudged darker after
         * inversion because a straight inversion misses the contrast floor on near-white (the spec's own warning:
         * "a grey that reads well on near-black is often illegible on near-white"), measured by ContrastTest on all
         * three surfaces: textSecondary 0x75 → 0x5E (≥4.7:1 even on surfaceHigh) and ok 0x85 → 0x76 (≥3.3:1).
         */
        val Light = Palette(
            invert(ConnectTokens.Color.ink), invert(ConnectTokens.Color.surface), invert(ConnectTokens.Color.surfaceHigh),
            invert(ConnectTokens.Color.stroke), invert(ConnectTokens.Color.textPrimary), Color(0xFF5E5E5E),
            invert(ConnectTokens.Color.textTertiary), ConnectTokens.Color.accent, Color(0xFF767676), invert(ConnectTokens.Color.warn),
            dark = false,
        )

        private fun invert(c: Color) = Color(1f - c.red, 1f - c.green, 1f - c.blue, c.alpha)
    }
}

/** The type scale with the families bound: DotMatrix = Doto, Grotesque = Space Grotesk, Mono = JetBrains Mono (all OFL). */
@Immutable
data class Typography(
    val displayLarge: TextStyle,
    val displayMed: TextStyle,
    val title: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val mono: TextStyle,
)

val LocalPalette = staticCompositionLocalOf { Palette.Dark }
val LocalTypography = staticCompositionLocalOf<Typography> { error("wrap the UI in ConnectTheme") }
/** True when the OS asks for reduced motion; animations fall back to [Motion.reducedMotion]. */
val LocalReducedMotion = staticCompositionLocalOf { false }

object ConnectTheme {
    val palette: Palette @Composable get() = LocalPalette.current
    val type: Typography @Composable get() = LocalTypography.current
}

@Composable
fun ConnectTheme(dark: Boolean = true, reducedMotion: Boolean = false, content: @Composable () -> Unit) {
    val dotMatrix = FontFamily(Font(Res.font.doto_regular, FontWeight.Normal), Font(Res.font.doto_bold, FontWeight.Bold))
    val grotesque = FontFamily(Font(Res.font.space_grotesk_regular, FontWeight.Normal), Font(Res.font.space_grotesk_medium, FontWeight.Medium))
    val mono = FontFamily(Font(Res.font.jetbrains_mono_regular, FontWeight.Normal))
    val palette = if (dark) Palette.Dark else Palette.Light
    val type = remember(dotMatrix, grotesque, mono, palette) {
        val t = ConnectTokens.Type
        Typography(
            // Doto's bold cut: at the regular weight the dots are too sparse to read as hero numerals.
            displayLarge = t.displayLarge.copy(fontFamily = dotMatrix, fontWeight = FontWeight.Bold, color = palette.textPrimary),
            displayMed = t.displayMed.copy(fontFamily = dotMatrix, fontWeight = FontWeight.Bold, color = palette.textPrimary),
            title = t.title.copy(fontFamily = grotesque, color = palette.textPrimary),
            body = t.body.copy(fontFamily = grotesque, color = palette.textPrimary),
            label = t.label.copy(fontFamily = grotesque, color = palette.textSecondary),
            mono = t.mono.copy(fontFamily = mono, color = palette.textSecondary),
        )
    }
    CompositionLocalProvider(LocalPalette provides palette, LocalTypography provides type, LocalReducedMotion provides reducedMotion) {
        content()
    }
}
