package dev.connect.ui.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.GlyphPattern
import dev.connect.ui.tokens.Glyphs

/* Small layout pieces shared by the screens. Every value comes from ConnectTokens / ConnectTheme. */

@Composable
fun Title(text: String, modifier: Modifier = Modifier, maxLines: Int = 1) =
    BasicText(text, modifier, style = ConnectTheme.type.title, maxLines = maxLines, overflow = TextOverflow.Ellipsis)

@Composable
fun Body(text: String, modifier: Modifier = Modifier, secondary: Boolean = false, alert: Boolean = false, align: TextAlign = TextAlign.Start) {
    val p = ConnectTheme.palette
    BasicText(
        text, modifier,
        style = ConnectTheme.type.body.copy(
            color = when { alert -> p.accent; secondary -> p.textSecondary; else -> p.textPrimary },
            textAlign = align,
        ),
    )
}

/** 11 sp ALL CAPS, tracked — section heads and metadata. */
@Composable
fun Label(text: String, modifier: Modifier = Modifier, primary: Boolean = false) {
    val p = ConnectTheme.palette
    BasicText(
        text.uppercase(), modifier,
        style = ConnectTheme.type.label.copy(color = if (primary) p.textPrimary else p.textSecondary),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun Mono(text: String, modifier: Modifier = Modifier, maxLines: Int = 1, align: TextAlign = TextAlign.Start) =
    BasicText(text, modifier, style = ConnectTheme.type.mono.copy(textAlign = align), maxLines = maxLines, overflow = TextOverflow.Ellipsis)

/** A titled group: a label, then its rows. */
@Composable
fun Section(title: String, modifier: Modifier = Modifier, trailing: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        Row(Modifier.fillMaxWidth().semantics { heading() }, verticalAlignment = Alignment.CenterVertically) {
            Label(title, Modifier.weight(1f))
            trailing()
        }
        content()
    }
}

/** A raised card for a block of related rows. */
@Composable
fun Card(modifier: Modifier = Modifier, alert: Boolean = false, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.card)
    Column(
        modifier.fillMaxWidth()
            .clip(shape)
            .background(p.surface)
            .border(ConnectTokens.Stroke.hairline, if (alert) p.accent else p.stroke, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        content = content,
    )
}

/** Something the user should act on: a glyph, one line, and the action. Accent only when [alert]. */
@Composable
fun Banner(glyph: GlyphPattern, text: String, modifier: Modifier = Modifier, alert: Boolean = false, actions: @Composable RowScope.() -> Unit) {
    Card(modifier, alert = alert) {
        Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m), verticalAlignment = Alignment.Top) {
            DotGlyph(glyph, color = if (alert) ConnectTheme.palette.accent else ConnectTheme.palette.textPrimary)
            Body(text, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s, Alignment.End), content = actions)
    }
}

/** Back affordance for pushed screens (the system back gesture works too). */
@Composable
fun BackRow(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(ConnectTokens.Size.control),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
    ) {
        Row(
            Modifier.clip(RoundedCornerShape(ConnectTokens.Radius.pill))
                .clickable(role = Role.Button, onClickLabel = "Back", onClick = onBack)
                .padding(horizontal = ConnectTokens.Space.s, vertical = ConnectTokens.Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        ) {
            DotGlyph(Glyphs.CHEVRON_LEFT, dotSize = ConnectTokens.Size.glyphDotLarge)
            Label("Back", primary = true)
        }
        Box(Modifier.weight(1f))
        Label(title)
    }
}

/** A key/value line with the value right-aligned (layout rule 5: numbers right-aligned). */
@Composable
fun KeyValue(key: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
        Body(key, Modifier.weight(1f), secondary = true)
        if (mono) Mono(value, align = TextAlign.End) else Body(value, align = TextAlign.End)
    }
}

/** Single-line text input on the token pill. */
@Composable
fun TextInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Uri,
    onDone: () -> Unit = {},
) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.pill)
    val style: TextStyle = ConnectTheme.type.body
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(p.textPrimary),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier.fillMaxWidth().height(ConnectTokens.Size.control)
            .clip(shape).background(p.surfaceHigh).border(ConnectTokens.Stroke.hairline, p.stroke, shape),
        decorationBox = { inner ->
            Box(Modifier.padding(horizontal = ConnectTokens.Space.m), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) BasicText(placeholder, style = style.copy(color = p.textSecondary))
                inner()
            }
        },
    )
}

/** A two-state row control drawn with the shared mark (● on / ○ off), so no new component is invented. */
@Composable
fun ToggleRow(label: String, on: Boolean, onChange: (Boolean) -> Unit, detail: String? = null) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(ConnectTokens.Radius.tight))
            .clickable(role = Role.Switch, onClickLabel = if (on) "Turn off" else "Turn on") { onChange(!on) }
            .padding(vertical = ConnectTokens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        Column(Modifier.weight(1f)) {
            Body(label)
            detail?.let { Body(it, secondary = true) }
        }
        dev.connect.ui.tokens.CapMatrixCell(
            mode = if (on) dev.connect.ui.tokens.CapCellMode.PERSISTENT else dev.connect.ui.tokens.CapCellMode.ASK_ONCE,
            onCycle = { onChange(!on) },
            contentDescription = label,
        )
    }
}
