# The Island Window (Windows)

**Satisfies:** FR-7.5, FR-7.6
**Phase:** 3
**Lives in:** `ui-desktop/island/`

The floating surface pinned to the top-centre of the screen. No title bar, no minimise/maximise/close.

---

## The honest starting point

⚠️ **Windows laptops have no notch.** The reference images show a macOS-style notch island, where the hardware provides a natural anchor and a reason for the shape.

On Windows there is no notch, so the Island is a **borderless always-on-top window pinned to the top-centre**, overlapping whatever is behind it. This is a real difference and it changes two things:

1. The collapsed state must be **genuinely small and unobtrusive**, because unlike a notch it is covering real content rather than occupying dead pixels.
2. It should get out of the way — see "Avoidance" below.

Prior art for the behaviour (not the implementation) is on macOS: NotchNook and the open-source Boring Notch. Study how they handle expansion, hover and dismissal.

---

## Window configuration

```kotlin
Window(
    undecorated = true,          // no title bar, no system buttons — FR-7.6
    transparent = true,          // rounded corners and shadow
    alwaysOnTop = true,
    resizable = false,
    focusable = false            // ← important, see below
)
```

**`focusable = false` is the key setting.** An always-on-top window that takes focus steals keystrokes from whatever the user is typing in. The Island must be clickable without becoming the active window. On Windows this means `WS_EX_NOACTIVATE`; set it through the native window handle if the Compose API does not expose it directly.

### Click-through when idle
When collapsed and inactive, the window should pass mouse events through to whatever is behind it, except within the small stub's own bounds. `WS_EX_TRANSPARENT`, toggled dynamically. Without this, the Island eats clicks on a maximised window's tab bar, which is maddening.

---

## States

| State | Size | Content |
|---|---|---|
| **Stub** (collapsed) | ~120 × 10 px | A dark grey rounded sliver with a down-arrow and small device dots. FR-7.5. |
| **Idle** | ~420 × 38 px | Connected device chips, each with battery and link indicator |
| **Active** | ~420 × 88 px | One live thing: transfer progress, media controls, incoming call |
| **Expanded** | ~420 × 320 px | Full fleet, transfer queue, notifications, capability shortcuts |

### Transitions
- Stub → Idle: hover, or the down-arrow click
- Idle → Active: automatic when something is happening
- Idle/Active → Expanded: click
- Any → Stub: the up-arrow, or a configurable auto-collapse timeout
- Expanded → Idle: click outside, or Esc

All transitions use the spring motion from `07-design-system/motion-theory.md` and **must be interruptible** — clicking collapse mid-expansion reverses from the current position and velocity, it does not snap or queue.

### Device dots in the stub
Even collapsed, the stub shows connected devices as small dots — this is the FR-7.5 requirement that the minimised form still indicates connected devices. One dot per device, filled when connected, hollow when not, red tint on an error.

---

## Avoidance and placement

| Situation | Behaviour |
|---|---|
| Fullscreen app (game, video) | **Stays visible (owner decision 2026-12-08: "always on the top most").** It was hidden here before. |
| A window maximised underneath | Stay, but collapsed and click-through |
| Multi-monitor | Follow the monitor containing the cursor, or pin to a user-chosen monitor. Setting, default "follow cursor". |
| DPI change between monitors | Re-layout on `WM_DPICHANGED`. Test this; mixed-DPI setups are where overlay windows look broken. |
| Secondary display disconnected | Move to the primary, do not vanish |

---

## Drag and drop onto the Island

The Island is a drop target: drag files onto it and a device picker appears.

Implement OLE drag-and-drop (`IDropTarget`). On `DragEnter`, expand to show device chips as drop zones; on `Drop`, start the transfer.

⚠️ `focusable = false` and `WS_EX_TRANSPARENT` interact badly with drop targets — the window must temporarily become hit-testable during a drag. Toggle `WS_EX_TRANSPARENT` off when a drag is detected anywhere on the desktop, and restore it afterwards.

---

## Failure modes

| What goes wrong | Behaviour |
|---|---|
| Daemon not running | Island shows a single "Daemon stopped — start" chip. **Does not vanish.** A UI that disappears when the backend dies gives the user nothing to act on. |
| Daemon restarts | Island reconnects to the local API automatically, with backoff |
| No devices paired | Shows "Add a device" rather than an empty bar |
| Island crashes | Daemon is unaffected — separate concerns, separate processes if practical |
| Another always-on-top window above it | Accept it. Do not fight for z-order with a loop; that is how you make something that flickers forever. |

Periodically re-asserting topmost status to beat another app is a well-known pathology. The owner still wants the
Island always on top (2026-12-08), so it re-asserts in a narrow way:

- About once a second it walks the z-order above itself.
- It raises itself only if a visible window there overlaps its rectangle.

An untouched screen therefore sees no `SetWindowPos` calls at all, and two topmost apps that don't overlap never
trade places.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| No title bar or system buttons | manual | FR-7.6 |
| Typing is unaffected while the Island is visible | manual | No focus stealing, no dropped keystrokes |
| Click-through when collapsed | manual | Clicks reach the window behind |
| Collapse to stub showing device dots | manual | FR-7.5 |
| Interruptible animation | manual | Reversing mid-transition is smooth, no snap |
| Fullscreen app | manual | Island stays visible on top |
| Multi-monitor follow | manual | Moves with the cursor |
| Mixed DPI | manual | Correct size and position on both monitors |
| Drop files onto the Island | manual | Picker appears, transfer starts |
| Daemon stopped | manual | Island remains, offers to start it |
| Daemon restart | integration | Reconnects within 5 s |
| No z-order fighting | manual | Observe for 5 min with another topmost app; no flicker |

---

## Agent instructions

**Task:** implement the Island window in Compose Desktop with all four states.

**Acceptance criteria:**
- [ ] All twelve tests pass.
- [ ] `WS_EX_NOACTIVATE` is set and verified by typing in another app while interacting with the Island.
- [ ] Click-through toggles correctly, including the drag-and-drop exception.
- [ ] Every transition is interruptible and reverses from current position and velocity.
- [ ] The collapsed stub shows per-device connection dots.
- [ ] Mixed-DPI multi-monitor verified, or explicitly marked untested with a reason.
- [ ] The Island reaches the daemon only through the local API — the module-boundary check passes.

**Do not:**
- Add window chrome of any kind.
- Let the window take focus.
- Re-assert topmost blindly in a timer loop. Raise only when something above actually overlaps (see above).
- Hide the Island when the daemon stops.
- Use a non-interruptible animation anywhere in this window.
