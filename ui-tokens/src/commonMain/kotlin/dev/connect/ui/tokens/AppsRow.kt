package dev.connect.ui.tokens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/** One row of apps-matrix.md: ✓ works · ◐ built, not yet verified · ○ planned · — not applicable. */
data class AppsRow(val feature: String, val pc: String, val phone: String, val tablet: String)

/** apps-matrix.md as data, the same on every device. Update both together. */
val APPS_MATRIX = listOf(
    AppsRow("Pairing", "✓", "✓", "✓"),
    AppsRow("Send files", "✓", "✓", "✓"),
    AppsRow("Receive files", "✓", "◐", "✓"),
    AppsRow("Transfer Island", "✓", "◐", "◐"),
    AppsRow("Control a PC (mouse, keys)", "—", "◐", "✓"),
    AppsRow("Control a phone (cursor, keys)", "◐", "◐", "◐"),
    AppsRow("Screen mirror", "○", "○", "○"),
    AppsRow("Clipboard", "○", "○", "○"),
    AppsRow("Gamepad", "○", "○", "○"),
    AppsRow("Notifications", "○", "○", "○"),
    AppsRow("Ring device", "✓", "✓", "✓"),
)

/** The Apps destination's table (app-shell.md). */
@Composable
fun AppsMatrix(modifier: Modifier = Modifier) {
    val type = ConnectTheme.type
    val p = ConnectTheme.palette
    val col = ConnectTokens.Size.control + ConnectTokens.Space.m
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        Row(Modifier.fillMaxWidth()) {
            BasicText("FEATURE", Modifier.weight(1f), style = type.label)
            listOf("PC", "PHONE", "TABLET").forEach { BasicText(it, Modifier.width(col), style = type.label) }
        }
        HairlineDivider()
        APPS_MATRIX.forEach { a ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(a.feature, Modifier.weight(1f), style = type.body)
                listOf(a.pc, a.phone, a.tablet).forEach { BasicText(it, Modifier.width(col), style = type.mono) }
            }
        }
        BasicText("✓ works   ◐ built, not yet verified   ○ planned   — not applicable", style = type.body.copy(color = p.textSecondary))
    }
}
