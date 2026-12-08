package dev.connect.ui.desktop.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.connect.ui.tokens.CapCellMode
import dev.connect.ui.tokens.CapMatrixCell
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens

/*
 * The desktop copies of the Android app's layout pieces (ui-android Parts.kt), so both apps read as one product.
 * Every value comes from ConnectTokens / ConnectTheme. Follow-up: move these into ui-tokens and share them.
 */

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier) =
    BasicText(text, modifier, style = ConnectTheme.type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
internal fun Body(text: String, modifier: Modifier = Modifier, secondary: Boolean = false, alert: Boolean = false, align: TextAlign = TextAlign.Start) {
    val p = ConnectTheme.palette
    val color = when {
        alert -> p.accent
        secondary -> p.textSecondary
        else -> p.textPrimary
    }
    BasicText(text, modifier, style = ConnectTheme.type.body.copy(color = color, textAlign = align))
}

/** 11 sp ALL CAPS, tracked: section heads and metadata. */
@Composable
internal fun Label(text: String, modifier: Modifier = Modifier) = BasicText(
    text.uppercase(),
    modifier,
    style = ConnectTheme.type.label.copy(color = ConnectTheme.palette.textSecondary),
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
)

@Composable
internal fun Mono(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) =
    BasicText(text, modifier, style = ConnectTheme.type.mono.copy(textAlign = align), maxLines = 1, overflow = TextOverflow.Ellipsis)

/** A titled group: a label, then its rows. */
@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
        Label(title, Modifier.semantics { heading() })
        content()
    }
}

/** A raised card for a block of related rows. */
@Composable
internal fun Card(alert: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.card)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(p.surface)
            .border(ConnectTokens.Stroke.hairline, if (alert) p.accent else p.stroke, shape)
            .padding(ConnectTokens.Space.m),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        content = content,
    )
}

/** A key/value line with the value right-aligned. */
@Composable
internal fun KeyValue(key: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
        Body(key, Modifier.weight(1f), secondary = true)
        if (mono) Mono(value, align = TextAlign.End) else Body(value, align = TextAlign.End)
    }
}

/** Single-line text input on the token pill. */
@Composable
internal fun TextInput(value: String, onValueChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.pill)
    val style = ConnectTheme.type.body
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(p.textPrimary),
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

/** A two-state row drawn with the shared mark (filled on, hollow off), as on Android. */
@Composable
internal fun ToggleRow(label: String, on: Boolean, onChange: (Boolean) -> Unit, detail: String? = null) {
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
        CapMatrixCell(
            mode = if (on) CapCellMode.PERSISTENT else CapCellMode.ASK_ONCE,
            onCycle = { onChange(!on) },
            contentDescription = label,
        )
    }
}
