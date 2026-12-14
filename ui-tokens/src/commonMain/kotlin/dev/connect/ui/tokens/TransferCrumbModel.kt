package dev.connect.ui.tokens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

/** One running transfer as the Transfer Island shows it (app-shell.md). Plain values so every surface can fill it. */
data class TransferCrumbModel(
    val from: String,
    val to: String,
    val name: String,
    val fraction: Float,
    /** `pct% · MB/s`, already formatted. */
    val detail: String,
    val outgoing: Boolean,
    val failed: Boolean = false,
    /** Finished successfully: the capsule lingers briefly showing CHECK. */
    val finished: Boolean = false,
    /** How many other transfers are running. */
    val more: Int = 0,
)

/**
 * The Transfer Island's content, the same on the PC Island and the phone capsule: `FROM › TO`, the file, progress.
 */
@Composable
fun TransferCrumb(t: TransferCrumbModel, modifier: Modifier = Modifier) {
    val type = ConnectTheme.type
    val palette = ConnectTheme.palette
    Column(
        modifier.fillMaxWidth().semantics { contentDescription = "${t.name} from ${t.from} to ${t.to}, ${t.detail}" },
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
            BasicText(t.from.uppercase(), style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            DotGlyph(Glyphs.CHEVRON_RIGHT, dotSize = ConnectTokens.Size.glyphDotTiny, color = palette.textSecondary)
            BasicText(t.to.uppercase(), style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (t.more > 0) BasicText("+${t.more}", style = type.label)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            val glyph = when {
                t.failed -> Glyphs.ALERT
                t.finished -> Glyphs.CHECK
                t.outgoing -> Glyphs.SEND
                else -> Glyphs.RECEIVE
            }
            DotGlyph(glyph, color = if (t.failed) palette.accent else palette.textPrimary)
            BasicText(t.name, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            BasicText(t.detail, style = type.mono, maxLines = 1)
        }
        ProgressPill(t.fraction, error = t.failed)
    }
}
