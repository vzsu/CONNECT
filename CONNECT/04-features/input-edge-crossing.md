# Input and Edge Crossing

**Plugin id:** `input`
**Satisfies:** FR-3.1 – FR-3.6
**Minimum privilege:** `NONE` (PC↔PC) / `SHIZUKU` (PC→Android)
**Phase:** 2
**Depends on:** transport REALTIME class, clock sync, Wall 2

The feature that makes the fleet feel like one machine. Also the one with the tightest latency budget.

---

## What the user sees

Push the mouse off the right edge of the laptop screen and it appears on the tablet. Type and it types there. Push back and you are home. Which device sits on which edge is configured by dragging rectangles around a layout canvas. The clipboard comes along for the ride.

---

## Capabilities used

| Capability | Direction | Mode |
|---|---|---|
| `input.inject` | we may drive the peer | persistent |
| `input.capture` | we may take input from the peer's peripherals | persistent |

---

## Message types

| Type | Class | Direction | Payload | Purpose |
|---|---|---|---|---|
| `input.crossRequest` | CONTROL | source→target | edge, entry position | "taking you over" |
| `input.crossAck` | CONTROL | target→source | accepted, screen geometry | "ready" |
| `input.crossEnd` | CONTROL | either | exit edge, position | handing back |
| `input.move` | **REALTIME** | source→target | normalized x, y, relative flag | pointer |
| `input.button` | **REALTIME** | source→target | button, down/up | click |
| `input.scroll` | **REALTIME** | source→target | dx, dy, precise flag | wheel |
| `input.key` | **REALTIME** | source→target | keycode, down/up, modifiers | keyboard |
| `input.dragHint` | CONTROL | source→target | file metadata | drag-and-drop (FR-6) |

---

## Data structures

```kotlin
@Serializable
data class MoveBody(
    val x: Float,          // 0.0..1.0 normalized to target screen width
    val y: Float,
    val relative: Boolean  // true = delta, for games / pointer-locked contexts
)

@Serializable
data class KeyBody(
    val code: Int,         // our OWN keycode space, see below
    val down: Boolean,
    val mods: Int          // bitmask: shift, ctrl, alt, meta
)

// Persisted layout (TOML, user-editable)
data class ScreenLayout(
    val devices: List<DeviceRect>   // x, y, w, h in a shared virtual space
)
data class DeviceRect(
    val nodeId: NodeId, val x: Int, val y: Int, val w: Int, val h: Int
)
```

### Normalized coordinates — not pixels

The PC does not know the phone's resolution, DPI, orientation or current split-screen state, and should not have to. Sending `0.0..1.0` means the target does the conversion with information only it has. Rotation handled entirely on the target.

### A neutral keycode space

Windows virtual-key codes, Android `KeyEvent` codes and Linux evdev codes all differ. Mapping Windows→Android directly means a translation table in the input plugin that grows forever.

**Instead:** define `ConnectKeyCode`, closely modelled on USB HID usage codes (a real, stable, cross-platform standard), and have each platform translate to and from it at its own edge. One table per platform instead of one table per platform *pair* — N tables instead of N².

---

## The screen layout model

Devices occupy rectangles in one shared virtual coordinate space, as in Deskflow.

```
        ┌──────────────┐
        │  Redmi Pad   │
        │  (0,-800)    │
┌───────┼──────────────┼──────────┐
│       │   Laptop     │  Pixel   │
│       │   (0,0)      │ (1920,0) │
└───────┴──────────────┴──────────┘
```

An edge crossing happens when the cursor leaves a rectangle at a point where another rectangle is adjacent. The entry point on the target preserves the **perpendicular** coordinate proportionally, so the cursor appears where you expect rather than always at a corner.

The settings UI is a drag-and-drop canvas of these rectangles (FR-3.2). A list of "left = tablet" dropdowns is the wrong UI because the relationship is spatial.

---

## The crossing sequence

This is where NFR-3 (🔬 ≤50 ms) lives.

```
t=0ms    Cursor hits the edge. Lock the OS cursor at the edge pixel.
         Begin the departure animation immediately. Send input.crossRequest.
t=0ms    Also send clip.set — clipboard travels with the cursor (FR-3.6).
t=~20ms  Target receives, checks input.inject, replies input.crossAck with geometry.
t=~40ms  Source receives ack. Hide the local cursor. Begin streaming input.move.
t=~45ms  Target shows its cursor at the entry point.
t=~80ms  Departure/arrival animation completes. Perceptually seamless.

FAILURE PATH
t=150ms  No ack. Animate the cursor back, unlock it, show "Pixel unreachable".
```

> **Why the animation starts before the ack.** You cannot make 40 ms feel instant, but you can make it feel *intentional*. The user watches a deliberate 80 ms transition that happens to be doing the handshake underneath. This is the core idea from Apple's "Designing Fluid Interfaces" (WWDC 2018): the animation is not decoration over the latency, it is the thing that converts latency into a sense of motion. See `07-design-system/motion-theory.md`.

⚠️ **The worst possible bug in this feature is a cursor that exists nowhere.** The 150 ms timeout and the return animation are not optional polish; implement them in the first version, and write the test for them before the happy path.

---

## Cursor capture — platform mechanics

### Windows (source)
- Low-level mouse hook (`WH_MOUSE_LL`) + `WH_KEYBOARD_LL` to observe and, once crossed, **swallow** events so they do not reach local apps.
- While remote, `ClipCursor` to a 1-pixel rect so the physical mouse keeps producing deltas without the local pointer wandering.
- Prefer **Raw Input** (`WM_INPUT`) for deltas: unaccelerated, higher resolution, unaffected by the OS pointer curve.

⚠️ **Hook callbacks must return in microseconds.** Windows removes a hook that is too slow. Do the minimum in the callback — copy the event into a pre-allocated ring buffer and return. Everything else happens on another thread. This is both a latency requirement and a correctness requirement.

### Android (target, via Shizuku)
Shell UID permits injection through the system input pipeline, the same mechanism `scrcpy` uses. The `PrivilegeProvider` exposes:

```kotlin
suspend fun injectMotion(x: Int, y: Int, action: Int)
suspend fun injectKey(keyCode: Int, down: Boolean, metaState: Int)
suspend fun injectScroll(dx: Float, dy: Float)
```

Touch and injected input coexist: a touch while remote control is active simply works, and the next `input.move` moves the pointer again (FR-3.5).

### Android (source, FR-3.4)
A keyboard/mouse attached to the tablet can drive the PC. Android delivers these as ordinary `InputEvent`s to the foreground activity, so this works **only while the CONNECT activity has focus**. That is a real limitation; state it in the UI rather than letting it look broken.

---

## Scroll and pointer normalization

Different platforms report scroll in different units — lines, pixels, arbitrary detents — and with different signs. Trackpads report high-resolution precise scroll; wheels report detents.

- Normalize to **logical scroll units** at the source (1.0 = one notch), carry a `precise` flag.
- The target applies its own platform scaling and its own natural-scroll preference.
- Per-device inversion and multiplier live in config TOML.

Pointer acceleration: send **unaccelerated** deltas. The target applies its own curve. Applying acceleration twice produces a cursor that feels wrong in a way users cannot articulate but immediately dislike.

---

## Persistence

| What | Where |
|---|---|
| Screen layout | TOML — user-editable, git-trackable (FR-10.4) |
| Per-device scroll/pointer settings | TOML |
| Keymap overrides | TOML |
| Current crossing state | Memory only — always start local on launch |

---

## Failure modes

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|
| No `crossAck` in 150 ms | Timeout | Cursor animates back, unlock | "Pixel 6a unreachable" |
| Session drops while remote | Session down | **Immediately** restore local cursor | "Connection lost — cursor returned" |
| Shizuku dies while remote | Binder death | Restore local cursor, mark input unavailable | "Input control needs Shizuku" |
| `input.inject` revoked while remote | Outbound check | Restore local cursor | Matrix cell updates |
| Target screen rotates | Geometry change event | Target recomputes; normalized coords mean no source change | nothing |
| Target screen off | Device state | Reject cross, or wake first if permitted | "Pixel 6a is asleep" |
| Key held when crossing | Track pressed keys | **Send key-up for every held key to the device being left.** Otherwise a stuck modifier. | nothing |
| Layout has overlapping rects | Validation on save | Reject with an explanation | "Screens overlap" |
| Two sources try to control one target | Target-side lock | First wins; second told "in use" | "Redmi Pad is being controlled by Laptop" |

The stuck-modifier case deserves emphasis: hold Shift, cross, release. Without explicit key-up on departure, the source device believes Shift is still down forever. Maintain a pressed-key set and flush it on every transition.

---

## Latency / resource budget

- **NFR-1:** 🔬 ≤25 ms p99 idle. **NFR-2:** ≤40 ms p99 under bulk load. **NFR-3:** ≤50 ms crossing.
- Zero allocation on the hot path — pre-allocated envelope and buffer pools.
- Coalesce: at most one `input.move` per 8 ms (≈125 Hz). More is wasted; the display cannot show it.
- `RealtimeSlot` overwrite semantics apply — see `03-transport/quic-streams-qos.md`.

---

## Degraded behaviour

| Condition | Behaviour |
|---|---|
| `NONE` on Android | PC→Android crossing **unavailable**. Shown as "needs Shizuku" on that device's edge in the layout canvas, not as a broken feature. |
| PC↔PC | Fully available at `NONE`. |
| Android→PC | Available at `NONE` but only while the CONNECT app is focused. |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Crossing latency | integration | p99 ≤ 50 ms, reported with conditions |
| Input latency idle | integration | NFR-1 |
| Input latency under bulk | integration | NFR-2 |
| **Ack timeout → cursor returns** | chaos | Cursor always visible somewhere. Write this first. |
| Session drop while remote | chaos | Cursor restored within 500 ms |
| Stuck modifier | unit | Key-up sent for all held keys on crossing |
| Rotation during control | manual | Pointer position stays sane |
| Scroll direction | manual | Matches each platform's native feel |
| Hook callback duration | perf | p99 < 100 µs |
| Overlapping layout | unit | Rejected at save |
| Two controllers | integration | Second refused cleanly |

---

## Agent instructions

**Task:** implement the `input` plugin. Order: PC↔PC first and complete, then PC→Android via Shizuku.

**Acceptance criteria:**
- [ ] All eleven tests pass.
- [ ] **Write the "cursor returns on failure" test before the happy path.** State in your report that you did.
- [ ] NFR-1, NFR-2 and NFR-3 measured and reported with full conditions per `03-transport/latency-budget.md`.
- [ ] Windows hook callback p99 duration measured and under 100 µs.
- [ ] Zero allocation on the realtime send path, demonstrated by an allocation profiler over 60 s of continuous movement.
- [ ] `ConnectKeyCode` exists as a single neutral space; per-platform tables translate at the edges. No Windows→Android direct table anywhere.
- [ ] Coordinates on the wire are normalized floats. A test asserts no pixel value is ever sent.
- [ ] Layout canvas saves to readable TOML and reloads correctly.

**Do not:**
- Send pixel coordinates.
- Apply pointer acceleration at the source.
- Do real work inside the Windows hook callback.
- Allocate per input event.
- Queue realtime input messages.
- Ship without the cursor-return failure path.
