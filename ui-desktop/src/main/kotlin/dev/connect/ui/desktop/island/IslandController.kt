package dev.connect.ui.desktop.island

import dev.connect.ui.tokens.IslandState

/**
 * The Island's state machine (island-window.md "Transitions"), kept free of Compose and Win32 so it can be tested.
 *
 * - Stub → Idle: the cursor reaches the stub (hover).
 * - Idle → Active: automatic while something is happening (a transfer in flight).
 * - Idle/Active → Expanded: a click.
 * - Any → Stub: the up-arrow, or [collapseAfterMillis] with the cursor away (the "configurable auto-collapse timeout").
 * - Expanded → Idle: the cursor leaves for [collapseAfterMillis] ("click outside" needs focus, which the Island never takes).
 * - A pairing waiting for its code comparison, or a device that just connected, holds the state it needs.
 * - A file drag over the Island expands it to show the devices as drop zones ("Drag and drop onto the Island"), even
 *   from a pinned stub; the drag ending puts it back where the other rules say.
 */
class IslandController(private val collapseAfterMillis: Long = DEFAULT_COLLAPSE_MILLIS) {
    private var expanded = false
    private var stubPinned = false
    private var hovering = false
    private var dragging = false
    private var attention: IslandState? = null
    private var leftAt = Long.MIN_VALUE / 2

    /** Feed the cursor's position relative to the Island's hit region. */
    fun hover(inside: Boolean, nowMillis: Long) {
        if (hovering && !inside) leftAt = nowMillis
        // The up-arrow keeps the stub until the cursor has left and come back.
        if (!hovering && inside && stubPinned) stubPinned = false
        hovering = inside
    }

    fun click() { if (!stubPinned) expanded = true }

    fun collapseToStub() { expanded = false; stubPinned = true }

    /** Something that needs the person now (a pairing code to compare, a device that just connected) holds [state]. */
    fun attention(state: IslandState?) { attention = state }

    fun drag(active: Boolean) {
        dragging = active
        if (active) stubPinned = false
    }

    fun state(busy: Boolean, nowMillis: Long): IslandState {
        val away = !hovering && nowMillis - leftAt >= collapseAfterMillis
        if (expanded && away) expanded = false
        return when {
            dragging -> IslandState.EXPANDED
            attention != null -> attention!!
            stubPinned -> IslandState.STUB
            expanded -> IslandState.EXPANDED
            busy -> IslandState.ACTIVE
            !away -> IslandState.IDLE
            else -> IslandState.STUB
        }
    }

    companion object { const val DEFAULT_COLLAPSE_MILLIS = 2_000L }
}
