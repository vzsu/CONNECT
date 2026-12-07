package dev.connect.ui.tokens

import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * visual-language-and-tokens.md "Testing": contrast, dark and light — ≥4.5:1 for body text, ≥3:1 for large text and
 * UI components — computed with the WCAG 2.x relative-luminance formula for every pairing the components draw.
 */
class ContrastTest {

    private fun lum(c: Color): Double {
        fun ch(v: Float) = v.toDouble().let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = listOf(lum(a), lum(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun check(p: Palette) {
        val theme = if (p.dark) "dark" else "light"
        val failures = mutableListOf<String>()
        fun need(name: String, fg: Color, bg: Color, min: Double) {
            val r = ratio(fg, bg)
            if (r < min) failures += "$theme: $name = ${"%.2f".format(r)}:1 < $min:1"
        }
        val backgrounds = mapOf("ink" to p.ink, "surface" to p.surface, "surfaceHigh" to p.surfaceHigh)
        for ((bgName, bg) in backgrounds) {
            // Body-size text: titles, body, labels and mono all sit on these three surfaces.
            need("textPrimary on $bgName", p.textPrimary, bg, 4.5)
            need("textSecondary on $bgName", p.textSecondary, bg, 4.5)
            // UI components: device dots, warn marks, the accent on alerts.
            need("ok on $bgName", p.ok, bg, 3.0)
            need("warn on $bgName", p.warn, bg, 3.0)
            need("accent on $bgName", p.accent, bg, 3.0)
        }
        // Large text: StatBlock numerals in accent on the page.
        need("accent numerals on ink", p.accent, p.ink, 3.0)
        // The destructive ActionPill label (label size → body rule) on the accent fill.
        need("destructive label on accent", ConnectTokens.Color.textPrimary, p.accent, 4.5)
        // ProgressPill fill against its track (a UI component).
        need("progress fill on track", p.textPrimary, p.surfaceHigh, 3.0)
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test fun `dark theme meets the contrast floor`() = check(Palette.Dark)

    @Test fun `light theme meets the contrast floor`() = check(Palette.Light)

    @Test fun `light theme keeps the accent identical`() = assertEquals(Palette.Dark.accent, Palette.Light.accent)

    @Test fun `there is exactly one accent and no green`() {
        for (p in listOf(Palette.Dark, Palette.Light)) {
            val colours = listOf(p.ink, p.surface, p.surfaceHigh, p.stroke, p.textPrimary, p.textSecondary, p.textTertiary, p.ok, p.warn)
            // Every non-accent token is a neutral grey (r == g == b).
            colours.forEach { assertTrue(it.red == it.green && it.green == it.blue, "$it is not neutral") }
        }
    }

    @Test fun `dark tokens are the spec values exactly`() {
        val expect = mapOf(
            "ink" to 0xFF0A0A0A, "surface" to 0xFF151515, "surfaceHigh" to 0xFF202020, "stroke" to 0xFF2E2E2E,
            "textPrimary" to 0xFFF2F2F2, "textSecondary" to 0xFF8A8A8A, "textTertiary" to 0xFF555555,
            "accent" to 0xFFD71921, "ok" to 0xFF7A7A7A, "warn" to 0xFFB0B0B0,
        )
        val c = ConnectTokens.Color
        val actual = mapOf(
            "ink" to c.ink, "surface" to c.surface, "surfaceHigh" to c.surfaceHigh, "stroke" to c.stroke,
            "textPrimary" to c.textPrimary, "textSecondary" to c.textSecondary, "textTertiary" to c.textTertiary,
            "accent" to c.accent, "ok" to c.ok, "warn" to c.warn,
        )
        expect.forEach { (k, v) -> assertEquals(Color(v), actual[k], k) }
    }

    @Test fun `glyph set covers at least twelve patterns`() {
        assertTrue(Glyphs.all.size >= 12)
        assertEquals(Glyphs.all.size, Glyphs.all.map { it.name }.toSet().size, "glyph names are unique")
    }
}
