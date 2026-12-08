package dev.connect.ui.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTokens

/** HID usages (core ConnectKey) for the special-key row; ui-android may not depend on core, so they are spelled here. */
private object Hid {
    const val ENTER = 0x28
    const val ESCAPE = 0x29
    const val BACKSPACE = 0x2A
    const val TAB = 0x2B
    const val RIGHT = 0x4F
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52
    const val CTRL = 0xE0
    const val SHIFT = 0xE1
    const val ALT = 0xE2
    const val META = 0xE3
}

private const val FIELD_RESET = 64

/**
 * Text typed with the keyboard on this phone, minus what it last sent, as a pure function. A shorter value means the
 * user deleted: send that many Backspaces. Returns (backspaces, text to type).
 */
internal fun typedDiff(before: String, after: String): Pair<Int, String> {
    val common = before.commonPrefixWith(after).length
    return (before.length - common) to after.substring(common)
}

/**
 * app-shell.md KEYBOARD: this phone's keyboard types on the PC; a row of keys a phone keyboard lacks sits above it.
 * Modifiers are sticky toggles (tap Ctrl, then C); leaving the screen releases everything (the daemon does it).
 */
@Composable
fun KeysScreen(id: String, state: StateSnapshot, controller: ConnectController, back: () -> Unit) {
    val session = rememberControlSession(id, controller)
    val events = session.events
    var field by remember { mutableStateOf("") }
    val held = remember { mutableStateOf(setOf<Int>()) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun tap(code: Int) = events.trySend { key(code, true); key(code, false) }
    fun toggle(code: Int) {
        val down = code !in held.value
        held.value = if (down) held.value + code else held.value - code
        events.trySend { key(code, down) }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m)) {
        SessionHeader(id, state, session, back)
        Column(Modifier.padding(horizontal = ConnectTokens.Space.m), verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
                ActionPill("Esc", { tap(Hid.ESCAPE) }, compact = true)
                ActionPill("Tab", { tap(Hid.TAB) }, compact = true)
                listOf("Ctrl" to Hid.CTRL, "Shift" to Hid.SHIFT, "Alt" to Hid.ALT, "Win" to Hid.META).forEach { (label, code) ->
                    ActionPill(if (code in held.value) "$label ●" else label, { toggle(code) }, compact = true)
                }
                listOf("←" to Hid.LEFT, "↑" to Hid.UP, "↓" to Hid.DOWN, "→" to Hid.RIGHT).forEach { (label, code) ->
                    ActionPill(label, { tap(code) }, compact = true)
                }
                ActionPill("⌫", { tap(Hid.BACKSPACE) }, compact = true)
                ActionPill("Enter", { tap(Hid.ENTER) }, compact = true)
            }
            TextInput(
                value = field,
                onValueChange = { next ->
                    val (back, typed) = typedDiff(field, next)
                    if (back > 0) events.trySend { repeat(back) { key(Hid.BACKSPACE, true); key(Hid.BACKSPACE, false) } }
                    if (typed.isNotEmpty()) events.trySend { text(typed) }
                    // Keep the field short so a long session never diffs a long string.
                    field = if (next.length > FIELD_RESET && typed.isNotEmpty()) "" else next
                },
                placeholder = "Type here — it appears on the PC",
                modifier = Modifier.focusRequester(focus),
                keyboardType = KeyboardType.Text,
                onDone = { tap(Hid.ENTER) },
            )
            Body("Held modifiers show ●. Leaving this screen releases every key.", secondary = true)
        }
    }
}
