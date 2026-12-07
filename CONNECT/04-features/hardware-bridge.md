# Hardware Bridge — Camera, Microphone, Sensors, MIDI, Serial

**Plugin ids:** `camera`, `mic`, `sensors`, `midi`, `serial`
**Satisfies:** FR-9.1 – FR-9.6
**Minimum privilege:** `NONE`
**Phase:** 5
**Depends on:** `06-platform-windows/drivers/virtual-camera.md`, Wall 4

Five plugins that expose phone-attached hardware to the PC. Grouped because they share a shape: capture a stream on Android, carry it, present it to Windows as something a normal application recognises.

---

## 1. Camera (`camera`) — FR-9.1

### What the user sees
"Pixel 6a" appears in the camera list of Zoom, OBS, Teams, anything. Pick it; the phone's camera is your webcam.

### Why not the built-in Android feature
Wall 4: AOSP's `DeviceAsWebcam` (Android 14 QPR1+) presents the device as a **UVC gadget over USB** — ConfigFS, `/dev/video*`, `svc usb setFunctions uvc`. There is no Wi-Fi path, and it is OEM-gated behind `ro.usb.uvc.enabled`.

So we build both halves ourselves:

```
Android: CameraX → MediaCodec H.264 hardware encode → BULK stream
PC:      decode → MFCreateVirtualCamera (user mode, Windows 11)
```

`MFCreateVirtualCamera` is the important discovery here: it registers a system-wide virtual camera from **user mode**, so none of Wall 7's driver-signing pain applies.

### Capabilities
| Capability | Mode |
|---|---|
| `camera.use` | **per-session** |

Per-session, always. A persistent grant to use someone's camera is the definition of a surveillance tool. The phone must also show an unmissable indicator while the camera is live — Android's own privacy dot helps, but add our own banner.

### Message types
| Type | Class | Payload |
|---|---|---|
| `camera.list` / `camera.listRes` | CONTROL | available cameras, resolutions, FPS |
| `camera.start` | CONTROL | cameraId, resolution, fps, bitrate |
| `camera.ready` | CONTROL | actual params, codec config |
| `camera.frame` | **BULK** | `FrameHeader` + encoded bytes |
| `camera.control` | CONTROL | zoom, focus point, torch, switch front/back |
| `camera.stop` | CONTROL | reason |

### Settings
| Setting | Default | Note |
|---|---|---|
| Resolution | 1280×720 | 1080p available; bandwidth and thermal cost |
| FPS | 30 | |
| Codec | H.264, no B-frames, large I-interval, keyframe on request | Same reasoning as mirror |
| Bitrate | 4 Mbps @720p | Pacer-adapted |

### ⚠️ Thermal
AOSP's own webcam documentation warns that webcam use means the camera may be on for hours and advises measures to keep power and thermals in check. A phone encoding video continuously gets hot and throttles.

Mitigations: prefer 720p over 1080p by default; stop capture the moment the virtual camera has no consumer; surface device temperature in the Island and warn at a threshold; suggest the phone be on a charger and not in a case for long sessions.

### USB alternative
On devices that support it, native UVC over USB gives lower latency and zero CPU on our side. Detect `ro.usb.uvc.enabled` and offer it as "USB mode (lower latency)" with instructions. It is not the product, but it is free to point at.

---

## 2. Microphone (`mic`) — FR-9.2

```
Android: AudioRecord 48 kHz mono → Opus encode (20 ms frames) → REALTIME datagrams
PC:      decode → virtual audio input
```

### Capability
`mic.use`, **per-session**.

### Why Opus and 20 ms frames
Opus is the standard for low-latency speech, handles packet loss gracefully, and 20 ms is the sweet spot — shorter frames multiply per-packet overhead, longer frames add directly to latency. Audio is `REALTIME` class: a late audio frame is as useless as a late cursor position, and concealment beats retransmission.

### ⚠️ The Windows side is the blocker
Presenting a virtual **microphone** to Windows needs a virtual audio endpoint, which is kernel-mode (Wall 7). Unlike the camera, there is no user-mode equivalent of `MFCreateVirtualCamera` for audio input.

**Therefore v1 ships:**
- Audio captured and delivered to CONNECT's own UI and to files (recording works).
- 🔭 System-wide virtual microphone deferred to v2 alongside the other driver work.
- A documented workaround: route through an existing signed virtual-audio-cable product if the user already has one.

State this plainly in the UI rather than shipping a mic feature that only works inside our own app without saying so.

### Jitter buffer — the one place we want one
Unlike video and cursor, audio **does** need a small adaptive jitter buffer, because a gap in audio is audible as a click while a dropped video frame is not. Target 20–60 ms, adaptive to measured jitter. This is the single exception to the no-buffering rule, and the reason is perceptual, not technical.

---

## 3. Sensors (`sensors`) — FR-9.3

### What the user sees
The phone's GPS, accelerometer, gyroscope and compass appear on the PC — as a virtual serial port emitting NMEA for GPS, and as a JSON/UDP feed for everything else.

This is the quiet one that turns out to be the most useful for ground-station and robotics work: any desktop application that can read a GPS COM port now reads the phone's GPS.

### Capability
`sensor.read`, **per-session**. GPS is location data; treat it with the same seriousness as the camera.

### Message types
| Type | Class | Payload |
|---|---|---|
| `sensor.subscribe` | CONTROL | sensor types, rate |
| `sensor.sample` | **REALTIME** | batched `SensorSample` |
| `sensor.unsubscribe` | CONTROL | |

```kotlin
@Serializable
data class SensorSample(
    val type: SensorType,    // GPS | ACCEL | GYRO | MAG | BARO | ORIENTATION
    val ts: Long,            // clock-synced
    val values: FloatArray,
    val accuracy: Int
)
```

**Batching:** IMU at 100 Hz as individual envelopes is 100 packets/sec of mostly header. Batch 10 samples per envelope (10 Hz of packets), each carrying its own timestamp. Latency cost is 100 ms at 100 Hz, which is acceptable for logging and telemetry and should be configurable down for anything tighter.

### PC presentation
| Sensor | Presented as |
|---|---|
| GPS | NMEA 0183 sentences on a virtual COM port (`com0com` or similar) — understood by Mission Planner, QGroundControl, u-center, OpenCPN |
| IMU / orientation | JSON lines over a local UDP socket and over the local API WebSocket |

---

## 4. MIDI (`midi`) — FR-9.4

### What the user sees
A MIDI keyboard plugged into the phone appears as a MIDI device on the PC.

### ✅ Use RTP-MIDI, do not invent a format
**RFC 6295** defines MIDI over RTP. It is a real standard, it is what Apple's Network MIDI implements, and using it means the PC side may interoperate with existing tools rather than needing a bespoke driver.

```
Android: android.media.midi (API 23+) reads the USB/BLE MIDI device
         → RTP-MIDI packets → REALTIME datagrams
PC:      RTP-MIDI session → virtual MIDI port
```

### Capability
`midi.use`, persistent. Low risk.

### Latency
MIDI is extremely latency-sensitive to a player — the usual guidance is that under ~10 ms feels immediate and above ~20 ms is perceptible as a delay. 🔬 Over Wi-Fi this is **unlikely to be met**; measure it and report honestly. If the measured latency makes live playing unpleasant, document the feature as suitable for sequencing, control surfaces and recording rather than live performance, and recommend USB for playing.

Do not claim a latency figure you have not measured.

### Background operation (FR-9.6)
Runs inside the existing foreground service. No CONNECT window needs to be open — which is the explicit requirement.

---

## 5. Serial (`serial`) — FR-9.5

### What the user sees
A USB-serial device attached to the phone appears as a COM port on the PC.

### ⚠️ Scope limit — read `scope-in-out.md`
**Configuration and telemetry only.** Explicitly not for real-time control links.

A radio control link (ELRS/CRSF and similar) runs a control loop that tolerates single-digit-millisecond jitter. Wi-Fi delivers tens of milliseconds, unpredictably, and can stall for hundreds. Putting a Wi-Fi hop inside that loop is a flyaway and a crash.

**Enforce it in software, not just in documentation:**

```kotlin
// Known control-protocol signatures. Refuse to act as a transparent bridge
// for these; permit configuration-mode traffic only.
private val BLOCKED_REALTIME_PROTOCOLS = setOf(
    "CRSF_RC_CHANNELS",   // 0x16 frame type
    "SBUS", "PPM", "IBUS"
)
```

Detect the frame signature; if a blocked real-time control frame type is seen, stop bridging and show: *"This looks like a live control link. CONNECT won't relay flight control over Wi-Fi — latency makes it unsafe. Configuration and telemetry still work."*

A user who really wants this can bypass it with their own code; the product should not hand it to them as a feature.

### Safe uses
Flight-controller configuration (Betaflight, INAV), ELRS parameter changes, blackbox log download, telemetry display, firmware flashing (with a large warning about interruption), Arduino serial monitor, GPS module config.

### Capability
`serial.use`, **per-session**.

### Platform
| Platform | Mechanism |
|---|---|
| Android | USB host API + `UsbManager` permission, or the `usb-serial-for-android` library for FTDI/CP210x/CH340 |
| Windows | Virtual COM port pair (`com0com`) or a named pipe exposed as a port |

---

## Shared failure modes

| What goes wrong | Behaviour | User sees |
|---|---|---|
| Permission denied on Android | Clean abort | Specific message naming the permission |
| Hardware unplugged mid-session | Stop, notify | "MIDI device disconnected" |
| Phone overheats | Reduce quality, then stop | "Pixel 6a is hot — camera quality reduced" |
| Virtual device registration fails on PC | Report, offer the USB alternative | "Couldn't create virtual camera" |
| Per-session grant expires | Stop the stream | "Session ended" |
| Bandwidth insufficient for camera + file transfer | Pacer degrades camera | Quality drops |
| Serial: blocked protocol detected | **Stop bridging** | Safety message above |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Virtual camera appears in Zoom/OBS | manual | Listed and selectable |
| Camera latency | manual | 🔬 measured and reported |
| 2-hour camera session | soak | No crash; thermal warning fires; quality degrades gracefully |
| Camera stops when no consumer | integration | Capture ends within 5 s of the last consumer closing |
| Mic Opus round trip | integration | Intelligible; latency measured |
| Audio jitter buffer | integration | No audible gaps at 5% injected loss |
| GPS → NMEA | manual | u-center or Mission Planner parses it |
| IMU batching | unit | 100 Hz samples → 10 packets/sec, timestamps preserved |
| MIDI note latency | manual | 🔬 measured; reported honestly |
| Serial loopback | integration | Bytes round-trip intact |
| **Serial blocks CRSF RC frames** | security/safety | Bridging stops; message shown. Write this test. |
| Per-session expiry stops the stream | integration | Verified for camera, mic and sensors |

---

## Agent instructions

**Task:** implement the five hardware plugins. Order: `sensors` (easiest, no PC driver), then `camera`, then `midi`, then `serial`, then `mic` (blocked on the PC side — implement the Android half and the in-app path only).

**Acceptance criteria:**
- [ ] All twelve tests pass.
- [ ] **The CRSF safety test is written and passing before any serial bridging is enabled.** State in your report that you did this first.
- [ ] Camera, mic and sensor grants are `PER_SESSION` and expiry actually stops the stream, verified.
- [ ] A visible indicator is shown on the Android device while camera or mic is active, in addition to the OS privacy indicator.
- [ ] Thermal monitoring implemented for the camera with a configurable threshold.
- [ ] MIDI uses RFC 6295 RTP-MIDI framing, not a bespoke format.
- [ ] The mic UI states clearly that system-wide virtual microphone is not available in v1.
- [ ] All latency figures reported are measured, with conditions, never estimated.

**Do not:**
- Bridge real-time RC control protocols. Not behind a flag, not behind an "advanced" toggle, not with a warning dialog.
- Make camera or mic a persistent capability.
- Invent a MIDI wire format.
- Claim a MIDI or camera latency number without measuring it.
- Leave the camera capturing when nothing is consuming it.
