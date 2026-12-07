# Screen Mirror and Remote Control

**Plugin id:** `mirror`
**Satisfies:** FR-8.1, FR-8.2
**Minimum privilege:** `NONE` (view, with consent) / `SHIZUKU` (frictionless + control)
**Phase:** 5
**Depends on:** Wall 3, input plugin, BULK class

---

## What the user sees

The phone's screen in a window on the laptop. With permission granted, clicking and typing in that window drives the phone.

---

## Capabilities used

| Capability | Direction | Mode |
|---|---|---|
| `screen.view` | we may see the peer's screen | **per-session** |
| `input.inject` | we may control it | persistent |

`screen.view` is per-session because a persistently granted screen view is indistinguishable from spyware.

---

## Message types

| Type | Class | Direction | Payload | Purpose |
|---|---|---|---|---|
| `mirror.start` | CONTROL | viewer→source | requested size, bitrate, codec prefs | begin |
| `mirror.ready` | CONTROL | source→viewer | actual size, codec, SPS/PPS | parameters |
| `mirror.frame` | **BULK** (mirror sub-class) | source→viewer | `FrameHeader` + encoded bytes | video |
| `mirror.keyframeReq` | CONTROL | viewer→source | — | I need an IDR |
| `mirror.resize` | CONTROL | either | new dimensions | rotation or window resize |
| `mirror.stop` | CONTROL | either | reason | end |

```kotlin
@Serializable
data class FrameHeader(
    val seq: Long,
    val ptsMicros: Long,     // clock-synced capture time — needed for latency measurement
    val keyframe: Boolean,
    val width: Int, val height: Int
)
```

---

## The capture pipeline (Android)

```
MediaProjection → VirtualDisplay → Surface
        → MediaCodec (hardware H.264 encoder)
        → BULK stream → PC → MediaCodec/FFmpeg decode → Compose canvas
```

### Wall 3 compliance — read this carefully

From `01-vision/platform-walls.md`:

- Consent is required **before each projection session**, obtained from an activity launched via `createScreenCaptureIntent()`.
- A `MediaProjection` token is **single-use**. Passing the same intent to `getMediaProjection()` twice throws `SecurityException` on Android 14+.
- Calling `createVirtualDisplay()` more than once on the same `MediaProjection` instance also throws.
- A `mediaProjection` foreground service type and `FOREGROUND_SERVICE_MEDIA_PROJECTION` are required when targeting Android 14+.
- The system stops the projection when the screen locks, when another projection starts, or when the process dies.
- Background activity starts are restricted since Android 10; holding `SYSTEM_ALERT_WINDOW` is a documented exception that lets the consent activity be launched from the background.

**Therefore:**

1. Create the `VirtualDisplay` **exactly once** per projection session and keep it alive for the whole session.
2. On rotation or resize, use `MediaProjection.Callback.onCapturedContentResize()` and resize the existing display and surface — **never** recreate.
3. Hold `SYSTEM_ALERT_WINDOW` so a remote mirror request can raise the consent activity.
4. Register `onStop()` and emit a `mirror.stop` with reason `SYSTEM_REVOKED`; the PC shows a resume affordance rather than a frozen last frame.
5. ⚠️ **`FLAG_SECURE` windows render black.** Banking apps, some streaming apps, the password field in some keyboards. This is enforced by the OS and **cannot be worked around**. Document it in the UI as expected, so it is never filed as a bug.

---

## Encoder settings

| Setting | Value | Why |
|---|---|---|
| Codec | **H.264 Baseline/Main** | Widest hardware encoder support; lowest encode latency. H.265/AV1 compress better but encode slower and decode support is patchier. 🔭 Revisit with an ADR. |
| Rate control | CBR | Predictable bandwidth for the pacer |
| **I-frame interval** | **very large (e.g. 10 s), with explicit keyframe requests** | Periodic keyframes cause a bitrate spike every interval, which the pacer sees as congestion. Request IDR on demand instead. |
| Latency mode | `KEY_LOW_LATENCY` / `PRIORITY_REALTIME` where supported | |
| B-frames | **none** | B-frames require reordering, which requires buffering future frames. Buffering future frames is latency. |
| Initial bitrate | 8 Mbps at 1080p | Adapted downward by the pacer |

> **Why no B-frames and no periodic keyframes.** Both are compression wins that cost latency, and this pipeline is latency-first. A mirror that looks slightly worse but responds instantly is better than the reverse — the user is interacting with it, not watching a film.

---

## Frame dropping

Video is BULK with a twist (`03-transport/quic-streams-qos.md`): **frames are droppable**.

```kotlin
// A late frame is worthless, exactly like a late cursor position.
if (pendingFrames.size > 2) {
    pendingFrames.removeNonKeyframes()   // never drop a keyframe
    stats.droppedFrames++
}
```

Never build a queue of video frames. If the link cannot carry them, send fewer, do not send them later.

**Degradation order under bandwidth pressure: bitrate → resolution → framerate.** Framerate is what the eye registers as "laggy"; protect it longest.

---

## Decode and display (PC)

- Hardware decode where available (`MediaFoundation` / `DXVA`), FFmpeg software fallback.
- **Request a keyframe on connect and after any gap.** Do not wait for one to arrive naturally — that is why the I-frame interval is large.
- Render to a Compose canvas via an interop surface.
- ⚠️ **Do not buffer for smoothness.** A jitter buffer trades latency for smoothness; this is an interactive surface, so take the jitter. (If mirroring for passive viewing becomes a use case, that is a separate mode with a separate setting.)

---

## Remote control

Reuses the `input` plugin. The mirror window maps a click at window coordinates to normalized `0..1` and sends `input.move` + `input.button`. No new input path.

**The local-echo problem:** click → wire → inject → render → encode → wire → decode → display. That is the full NFR-4 round trip, perhaps 120 ms, and it feels sluggish compared with touching the phone.

**Mitigation:** draw a small local touch indicator at the click point immediately, before the remote frame arrives. The user sees instant acknowledgement of their input while the real result catches up. Same principle as the edge-crossing animation.

---

## Failure modes

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|
| Consent denied | Activity result | Clean abort | "Screen sharing declined on Pixel 6a" |
| Consent activity cannot launch from background | `SYSTEM_ALERT_WINDOW` missing | Abort with a specific message | "Allow 'display over other apps' on Pixel 6a" |
| Screen locks | `onStop()` | `mirror.stop(SYSTEM_REVOKED)` | "Mirror ended — phone locked. Resume?" |
| Another app starts a projection | `onStop()` | Same | "Another app took over screen sharing" |
| `FLAG_SECURE` content | Black frames | **Overlay an explanatory label on the black region** | "This app blocks screen capture" |
| Hardware encoder unavailable/busy | `MediaCodec` configure fails | Fall back to software encode at reduced resolution, warn | "Reduced quality" |
| Bandwidth collapse | Pacer | Degrade bitrate → resolution → framerate | Quality drops, no stall |
| Decoder error on PC | Decode exception | Request keyframe; after 3 failures, restart the session | brief freeze then recovery |
| Rotation | `onCapturedContentResize` | Resize in place, send `mirror.resize` | Window adapts |
| Process killed on Android | Session down | Projection is dead; a new consent is required on resume | "Tap to restart mirroring" |

---

## Latency / resource budget

**NFR-4: 🔬 ≤120 ms glass-to-glass.** Rough allocation:

| Stage | Budget |
|---|---|
| Capture → encoder input | 8–16 ms (one frame) |
| Hardware encode | 10–25 ms 🔬 |
| Wire | 2–15 ms |
| Decode | 5–15 ms |
| Compose render | 8–16 ms |
| **Total** | **33–87 ms**, with headroom to 120 ms |

Measure by displaying a millisecond timer on the phone and photographing both screens at once with a high-speed camera, or by using the `ptsMicros` field with synced clocks for an approximation that excludes the two display pipelines.

---

## Degraded behaviour

| Privilege | Behaviour |
|---|---|
| `NONE` | View works, with a consent prompt on the phone every session. Control unavailable. |
| `SHIZUKU` | Control available. Consent is still required by the OS for `MediaProjection` — Shizuku does not remove that. |

Be accurate about this in the UI: Shizuku buys you input injection, not consent-free capture.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Glass-to-glass latency | manual, instrumented | NFR-4, method documented |
| Single `createVirtualDisplay` call | unit | Asserted; a second call in a session fails the test |
| Rotation mid-session | manual | Resizes without recreating; no `SecurityException` |
| Screen lock mid-session | integration | Clean stop + resume affordance, no crash |
| `FLAG_SECURE` app | manual | Black region with explanatory overlay |
| Frame dropping under constriction | integration | Framerate falls; **no growing queue**; latency stays bounded |
| Keyframe on connect | integration | First frame renders in < 500 ms |
| Concurrent with file transfer | integration | NFR-2 still holds for cursor |
| Remote control round trip | manual | Local touch indicator appears in < 30 ms |

---

## Agent instructions

**Task:** implement the `mirror` plugin, view-only first, then control.

**Acceptance criteria:**
- [ ] All nine tests pass.
- [ ] **Wall 3 compliance is explicitly demonstrated:** a test or log proves `createVirtualDisplay` is called exactly once per session and that resize uses `onCapturedContentResize`.
- [ ] `SYSTEM_ALERT_WINDOW` is requested and the background consent launch is verified by initiating a mirror from the PC while the phone's screen is off and the app is backgrounded.
- [ ] Glass-to-glass latency measured with a documented method and the raw evidence (photo or timer capture) retained.
- [ ] Under injected bandwidth constriction, the pending-frame queue never exceeds 2. Asserted.
- [ ] `FLAG_SECURE` behaviour verified against a real app and the explanatory overlay confirmed.
- [ ] Encoder configured with no B-frames and a large I-frame interval; verified by inspecting the stream.

**Do not:**
- Recreate the `VirtualDisplay` on rotation.
- Reuse a `MediaProjection` token.
- Add a jitter buffer.
- Queue frames.
- Attempt to capture `FLAG_SECURE` content by any means.
- Claim Shizuku removes the consent prompt.
