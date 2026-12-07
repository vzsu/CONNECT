# Virtual Camera (Windows)

**Supports:** FR-9.1
**Mode:** User mode — no driver, no signing ✅
**Phase:** 5
**Addresses:** Wall 4

---

## What this component does

Registers a camera named "CONNECT (Pixel 6a)" that Windows applications see alongside real webcams. CONNECT feeds it decoded frames from the phone.

---

## The API

`MFCreateVirtualCamera`, Media Foundation, Windows 11. It creates a system-wide virtual camera **from user mode**. No kernel driver, no EV certificate, no test signing.

```cpp
// connect_vcam.cpp — the entire native surface is four functions.
extern "C" {
    __declspec(dllexport) HRESULT ConnectVCam_Create(
        const wchar_t* friendlyName, UINT32 width, UINT32 height, UINT32 fps);
    __declspec(dllexport) HRESULT ConnectVCam_SubmitFrame(
        const BYTE* nv12Data, UINT32 length, LONGLONG ptsHns);
    __declspec(dllexport) HRESULT ConnectVCam_Destroy();
    __declspec(dllexport) BOOL    ConnectVCam_HasConsumer();
}
```

Four functions. That is the whole FFI contract, and it honours the thin-shim rule from ADR-003 — no state machine, no protocol, no decisions.

### Lifecycle
1. `MFCreateVirtualCamera` with `MFVirtualCameraType_SoftwareCameraSource`, lifetime `Session` (disappears when the process exits — correct for us) or `System`.
2. `Start()` to register it.
3. Implement an `IMFMediaSource` that serves frames from a queue our Kotlin side fills.
4. `Remove()` and release on shutdown.

### Frame format
NV12 is the format virtually every consumer expects and most hardware decoders output. Converting to RGB and back wastes CPU and quality. Take NV12 from the decoder and submit it directly.

Negotiate resolution with the phone; 1280×720 @30 default, 1920×1080 optional.

---

## `HasConsumer` — why it exists

The phone should not burn battery and generate heat encoding video that nothing is watching.

```
Kotlin polls ConnectVCam_HasConsumer() every 2 s.
  false for 5 s  → send camera.stop to the phone, keep the vcam registered
  true again     → send camera.start
```

This is the mechanism behind the thermal rule in `04-features/hardware-bridge.md`: a user who selects the CONNECT camera in Zoom, then leaves the meeting, must not leave their phone cooking in their pocket.

---

## Placeholder frames

Between the virtual camera being registered and the first real frame arriving — or while the phone is reconnecting — something must be served, or applications show a black screen or an error and some of them give up permanently.

Serve a generated placeholder: dark background, the CONNECT mark, and a status line ("Connecting to Pixel 6a…", "Phone disconnected"). Applications stay happy, and the user learns what is wrong from inside the app they are actually looking at.

---

## Windows 10

`MFCreateVirtualCamera` is Windows 11. The Windows 10 equivalent is a **DirectShow source filter** — still user mode, still no signing, registered per-user via COM.

⚠️ Modern applications increasingly enumerate only Media Foundation sources, so a DirectShow camera appears in OBS but may not appear in a given Electron app or browser.

Decision: implement the Media Foundation path. 🔭 Treat Windows 10 as unsupported for this feature in v1, and say so in the UI rather than shipping something that works in half of applications with no explanation.

---

## Failure modes

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|
| `MFCreateVirtualCamera` unavailable (Windows 10) | HRESULT / version check | Camera plugin reports unavailable | "Virtual camera needs Windows 11" |
| Registration fails | HRESULT | Plugin unavailable, logged with the HRESULT | "Couldn't create virtual camera" |
| Phone disconnects mid-stream | Session down | Serve placeholder frames | Status text inside their video app |
| No consumer | `HasConsumer` false | Stop phone capture | Phone stops encoding |
| Frame queue overrun | Queue depth | **Drop oldest**, never grow | Momentary stutter |
| DLL missing or fails to load | JNI load error | Camera plugin unavailable; **everything else unaffected** | Only the camera feature is marked unavailable |

The last row is rule 4 from the driver overview, made concrete: a broken DLL must not affect file transfer.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Appears in OBS, Zoom, Teams, Chrome `getUserMedia` | manual | Listed and selectable in all four |
| Frame delivery | integration | 30 fps sustained at 720p |
| `HasConsumer` accuracy | manual | true while selected in an app, false within 5 s of closing it |
| Placeholder on disconnect | manual | Status frame shown, application does not error |
| Resolution change | integration | Re-registers cleanly, consumer app recovers |
| Frame queue bounded | unit | Queue never exceeds 3 frames under injected slow consumption |
| **DLL absent** | chaos | Daemon starts, camera marked unavailable, file transfer still works |
| 2-hour session | soak | No handle or memory leak; verified with a handle counter |

---

## Agent instructions

**Task:** implement `connect_vcam.dll` with the four exported functions, plus the Kotlin JNI binding and the camera plugin's PC half.

**Acceptance criteria:**
- [ ] All eight tests pass.
- [ ] The native FFI surface is exactly the four functions above — no more.
- [ ] NV12 is submitted directly from the decoder with no intermediate colour conversion.
- [ ] `HasConsumer` drives phone capture start/stop, verified end to end on a real phone.
- [ ] Placeholder frames are served whenever a real frame is unavailable.
- [ ] The DLL-absent test passes: a missing DLL degrades only the camera feature.
- [ ] A 2-hour soak shows no handle leak.

**Do not:**
- Write a kernel driver.
- Convert frames to RGB and back.
- Let the frame queue grow.
- Let a native failure affect any other plugin.
- Ship a DirectShow fallback without clearly stating its limitations.
