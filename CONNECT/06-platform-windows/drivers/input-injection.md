# Input Injection and Virtual Gamepad (Windows)

**Supports:** FR-3.1 – FR-3.3, FR-8.2
**Mode:** User mode ✅ (plus ViGEmBus, which is already signed)
**Phase:** 2
**Signing:** None required

---

## Injection — `SendInput`

Win32, user mode, via JNA. No native build step.

```kotlin
// Absolute coordinates are 0..65535 across the VIRTUAL DESKTOP (all monitors
// combined), not pixels, and not per-monitor. This is the classic mistake.
fun moveAbsolute(xPx: Int, yPx: Int) {
    val vd = virtualDesktopBounds()          // may start at negative coords
    val nx = ((xPx - vd.left) * 65535.0 / vd.width).roundToInt()
    val ny = ((yPx - vd.top)  * 65535.0 / vd.height).roundToInt()
    sendInput(MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK, nx, ny)
}
```

⚠️ A monitor positioned above or to the left of the primary has **negative** pixel coordinates. Forgetting `vd.left`/`vd.top` means the cursor works on the primary monitor and lands in the wrong place on the others — a bug that passes every single-monitor test.

### Keyboard
`KEYEVENTF_SCANCODE` with hardware scan codes, not virtual-key codes, so that the user's keyboard layout is respected and games (which often read scan codes directly) work. Map from `ConnectKeyCode` (`04-features/input-edge-crossing.md`) to scan codes in one table.

### What will not work, by design
| Target | Result | Why |
|---|---|---|
| Elevated (admin) windows | Silently ignored | UIPI. CONNECT runs unelevated on purpose. |
| UAC prompt, lock screen, Ctrl+Alt+Del | Ignored | Secure desktop. Not bypassable from user mode, and should not be. |
| Some anti-cheat-protected games | Ignored | They specifically block synthetic input |

Document all three. Do not request elevation to work around the first — an always-elevated background process with a network listener is a far worse trade than losing input injection into admin windows.

---

## Capture — low-level hooks

`WH_MOUSE_LL` and `WH_KEYBOARD_LL` to observe input, and to **swallow** it (return non-zero) while the cursor is on a remote device.

```kotlin
// This callback is on a strict Windows timer. Do nothing but copy and return.
private val mouseProc = LowLevelMouseProc { nCode, wParam, lParam ->
    if (nCode >= 0 && remoteActive) {
        ringBuffer.offer(lParam)        // pre-allocated, lock-free
        return@LowLevelMouseProc 1      // swallow
    }
    CallNextHookEx(null, nCode, wParam, lParam)
}
```

⚠️ **Windows silently removes a hook whose callback is too slow.** Input sharing then stops with no error and no log entry. Target p99 under 100 µs. No allocation, no logging, no locks, no network calls in the callback — copy a pointer into a ring buffer and return.

### Raw Input for deltas
For relative movement prefer `WM_INPUT` (Raw Input): unaccelerated, higher resolution, unaffected by the pointer-speed slider. Necessary because the target device applies its own acceleration, and applying it twice produces a pointer that feels subtly wrong.

### Cursor confinement
While remote, `ClipCursor` to a 1×1 rectangle so the physical mouse keeps producing deltas while the local pointer does not wander. **Always release it** — on session loss, on privilege loss, on process exit. A `ClipCursor` left set after a crash leaves the user with a mouse trapped in one pixel, which is as bad a bug as this component can produce. Register a shutdown hook and a watchdog.

---

## Virtual gamepad — ViGEmBus

For presenting a phone-held controller to Windows games.

**ViGEmBus is a kernel driver that is already signed and redistributable.** You ship against it; you do not sign anything. This is the model from `00-driver-overview.md` rule 3 — find an existing signed driver rather than writing one.

- Detect whether ViGEmBus is installed; if not, offer a link rather than bundling an installer that needs admin.
- Create a virtual Xbox 360 or DualShock 4 pad, feed it reports.
- 🔭 Lower priority than everything else in Phase 2; implement only if wanted.

---

## Failure modes

| What goes wrong | Detection | Behaviour |
|---|---|---|
| Hook removed by Windows (slow callback) | Periodic hook-validity check | Re-install hook, log loudly — this indicates a performance bug |
| Hook install fails | Return value | Input plugin unavailable, explained |
| `ClipCursor` left set after a crash | Watchdog + shutdown hook | Released on next start |
| Injection into an elevated window | No effect, undetectable | Documented; a one-time hint shown if the foreground window is elevated |
| ViGEmBus absent | Driver query | Gamepad feature unavailable with an install link |
| Monitor layout changes while remote | `WM_DISPLAYCHANGE` | Recompute virtual desktop bounds |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Absolute positioning, single monitor | unit | Pixel-accurate |
| **Absolute positioning, monitor at negative coordinates** | manual | Pixel-accurate. The test that catches the `vd.left` bug. |
| Monitor layout change while remote | manual | Cursor still lands correctly |
| Hook callback duration | perf | p99 < 100 µs over 60 s of continuous movement |
| Hook survives 1 h of use | soak | Still installed; no silent removal |
| Scan-code keyboard with a non-US layout | manual | Characters correct |
| `ClipCursor` released on crash | chaos | Kill the process while remote; mouse is free afterwards |
| Elevated window | manual | Documented behaviour; no crash |
| Raw Input deltas unaccelerated | manual | Changing the Windows pointer-speed slider does not change what is sent |

---

## Agent instructions

**Task:** implement Windows input injection and capture via JNA. ViGEm is optional and last.

**Acceptance criteria:**
- [ ] All nine tests pass.
- [ ] The negative-coordinate monitor test is run on a real multi-monitor setup, or explicitly marked untested with a reason.
- [ ] Hook callback p99 measured and reported, under 100 µs.
- [ ] A hook-validity watchdog re-installs a removed hook and logs it as a defect.
- [ ] `ClipCursor` release is guaranteed by both a shutdown hook and a watchdog, verified by killing the process mid-session.
- [ ] Keyboard uses scan codes, verified with a non-US layout.
- [ ] Raw Input is used for deltas, verified by changing the pointer-speed slider and confirming the wire data is unchanged.

**Do not:**
- Request elevation.
- Allocate, log, lock or call the network inside a hook callback.
- Leave `ClipCursor` set on any exit path.
- Use virtual-key codes where scan codes are specified.
- Bundle a ViGEmBus installer that silently requires admin.
