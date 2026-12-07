# Platform Walls

**Read this before writing any code.** These are operating-system-level constraints, not design choices. Every one of them has killed a feature in some shipped product. The design in `02-architecture/` exists largely to route around them.

Each wall states: what you want, what blocks it, the evidence, and the chosen workaround.

---

## Wall 1 — Android blocks background clipboard reads

**You want:** copy anything on the phone, it appears on the PC clipboard instantly.

**The wall:** since Android 10 (API 29), an app can only read the clipboard while it holds input focus — i.e. is a visible foreground activity, or is the current IME. A background service calling `ClipboardManager.getPrimaryClip()` gets null or an empty clip. This is a deliberate anti-malware measure and there is no permission that grants it to a normal app.

**Evidence:** KDE Connect, the most mature project in this space, has carried this limitation for years; its Android clipboard plugin requires either an accessibility service or the companion-device route.

**Workarounds, ranked:**

| Option | Works | Cost |
|---|---|---|
| **A. Clipboard-on-edge-cross** ✅ CHOSEN as the universal baseline | Always | The clipboard only syncs at the moment the cursor crosses between devices. This is exactly what Logitech Flow does and users find it natural. No special permission. |
| **B. Shizuku / ADB shell UID** ✅ CHOSEN as the enhancement | When Shizuku is running | Full background read. Needs Shizuku set up (see Wall 2). |
| C. Accessibility service | Mostly | Fragile, see Wall 2's restrictions. Also triggers user suspicion. |
| D. Custom IME | Yes | Forcing the user to switch keyboards is unacceptable UX. |

**Design consequence:** the clipboard plugin declares two modes and reports which one is active in the Island. Never assume background read is available.

---

## Wall 2 — Input injection into other apps is privileged

**You want:** PC mouse and keyboard drive the phone.

**The wall:** injecting touch or key events into *other applications* requires one of:
- An **AccessibilityService** with `canPerformGestures`, or
- the **shell UID** (what ADB has), or
- **root**.

A normal app can only inject into its own windows.

And the accessibility route has been narrowed repeatedly:

- **Android 13+:** when an app is installed from a raw APK file (not via a session-based installer like an app store), the system may block the user from enabling its accessibility service at all — the setting appears as "restricted".
- **2026:** Google tightened this further. Advanced Protection Mode can now disable Accessibility Service API use for apps that are not declared as accessibility tools (`isAccessibilityTool`). Malwarebytes and Help Net Security both reported the change in March 2026.

**Evidence:** Esper's write-up on the Android 13 restriction; Android Authority's reporting on Advanced Protection Mode restricting non-tool accessibility apps.

**Workaround ✅ CHOSEN: Shizuku.**

Shizuku (by RikkaW) starts a Java process running as the **shell UID** via wireless ADB or root, then lets an ordinary app call privileged system APIs through it over Binder. This is the same privilege level scrcpy uses, without requiring a desktop ADB connection to stay attached.

**Design consequence:** the `PrivilegeProvider` abstraction (`05-platform-android/privilege-provider.md`) with three implementations — `NONE`, `SHIZUKU`, `ROOT`. Every feature declares its minimum provider level and degrades gracefully. The app must start, pair, and transfer files perfectly on `NONE`.

⚠️ **Shizuku's real cost:** on most devices Shizuku must be restarted after every reboot via wireless-ADB pairing. Budget UI for this (a persistent "privilege lost, tap to restore" state in the Island) rather than pretending it doesn't happen.

---

## Wall 3 — Screen capture consent is per-session and the token is single-use

**You want:** mirror the phone screen whenever you ask, without friction.

**The wall:** Android `MediaProjection` requires user consent **before each projection session**, obtained by launching an activity from `createScreenCaptureIntent()`. Per Android's own documentation:

- A session is a single call to `createVirtualDisplay()`.
- A `MediaProjection` token must be used only once.
- On Android 14+, `createVirtualDisplay()` throws `SecurityException` if you pass the same intent to `getMediaProjection()` more than once, **or** if you call `createVirtualDisplay()` more than once on the same `MediaProjection` instance.
- Targeting Android 14+ requires declaring the `mediaProjection` foreground service type and `FOREGROUND_SERVICE_MEDIA_PROJECTION`.
- The projection is stopped by the system when the screen locks, when another projection starts, or when the process is killed.

There is also a chicken-and-egg problem: you need to launch an activity to get consent, but background activity starts are restricted since Android 10. `SYSTEM_ALERT_WINDOW` ("draw over other apps") is one documented exception that allows a background activity start.

**Evidence:** Android developer docs on media projection; Google issue tracker 378542616 where developers hit exactly this background-start deadlock.

**Workarounds:**
- Create the virtual display **once** and keep it alive for the whole session. Resize it with `onCapturedContentResize()` rather than recreating.
- Hold `SYSTEM_ALERT_WINDOW` so the consent activity can be launched from the background when mirroring is requested remotely.
- Register `MediaProjection.Callback.onStop()` and surface "mirror ended, tap to resume" in the Island instead of silently dying.
- Apps that set `FLAG_SECURE` (banking, some streaming) render black in the capture. **This cannot be fixed.** Document it as expected behaviour, don't let a user report it as a bug.

---

## Wall 4 — Camera-as-webcam over Wi-Fi needs a PC-side driver

**You want:** phone camera becomes the laptop's camera in Zoom/OBS/anything.

**The wall:** Android's native `DeviceAsWebcam` (Android 14 QPR1+) makes the device appear as a **UVC gadget over USB**. It is a USB function — ConfigFS, `/dev/video*`, `adb shell svc usb setFunctions uvc`. There is no Wi-Fi path in it at all. It is also OEM-gated: it requires `ro.usb.uvc.enabled=true` in the device build, so it exists on Pixels but is absent on many other devices.

**Evidence:** AOSP "Use a device as a webcam" documentation.

**Workaround ✅ CHOSEN:** split the problem.
- **Android side:** ordinary CameraX capture → H.264 hardware encoder → CONNECT transport. No special permission beyond `CAMERA`.
- **PC side:** a **virtual camera** registered with Windows. `MFCreateVirtualCamera` (Windows 11) creates a system-wide virtual camera from **user mode** — no kernel driver, no signing drama. CONNECT decodes the stream and feeds frames into it.

Keep the USB UVC path as a documented alternative for lowest-latency use on devices that support it, but it is not the product.

---

## Wall 5 — A bulk transfer will destroy your input latency

**You want:** "never ever lags" while also moving huge files in the background.

**The wall:** this is not an OS restriction, it is queueing theory, and it is the most commonly missed item in projects like this. If cursor packets and file packets share one TCP connection or one send queue, the cursor packet waits behind however many kilobytes of file data are already buffered. On a congested Wi-Fi link with a large socket buffer, that is easily 200–500 ms of added delay — **bufferbloat**. The same thing happens inside your own app if you have a single outbound queue.

**Workaround ✅ CHOSEN:**
- **QUIC with separate streams per class.** Head-of-line blocking is per-stream in QUIC, unlike TCP where one lost segment stalls everything behind it.
- **Input travels as unreliable datagrams, not a reliable stream.** A mouse position from 80 ms ago is worthless; retransmitting it is actively harmful. Send the newest position, drop the stale one.
- **Bulk is explicitly rate-limited below link capacity**, not left to fill the pipe. Deliberately leaving ~15–20% headroom costs you throughput and buys you the entire premise of the product.
- **Small send buffers on the bulk socket.** Big buffers are where latency hides.

See `03-transport/quic-streams-qos.md` for the full design and `03-transport/latency-budget.md` for where the milliseconds go.

---

## Wall 6 — OEM background killing

**You want:** everything works in the background, always connected.

**The wall:** two layers.
1. **AOSP:** Doze and App Standby suspend network access for idle apps. Android 14+ requires every foreground service to declare a `foregroundServiceType`, and the types are enforced against what the service actually does.
2. **OEM skins:** Xiaomi/HyperOS, Realme UI, Oppo ColorOS and others kill foreground services aggressively regardless of AOSP rules, unless the app is manually exempted in a vendor-specific battery settings screen that is different on every brand. Two of the three Android devices in the reference fleet are affected.

**Workaround:**
- One long-lived foreground service of type `connectedDevice` as the spine; everything else is a module inside it. Do not run six services.
- `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` where available) and `MulticastLock` held while connected — without the multicast lock, mDNS discovery dies when the screen turns off.
- Request `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **Ship an OEM-specific onboarding screen** that deep-links into the vendor's autostart/battery screen with written instructions per brand. This is not optional polish; on a Redmi Pad the app is useless without it. See `05-platform-android/foreground-service.md`.

---

## Wall 7 — Windows kernel drivers need real signatures

**You want:** virtual camera, virtual display, virtual audio device, all just working.

**The wall:** Windows 10/11 x64 will not load an unsigned kernel-mode driver. To get one loaded you need either:
- an **EV code-signing certificate** plus submission to the Microsoft Hardware Developer portal for **attestation signing** — this requires a verifiable business identity and ongoing cost; or
- the machine in **test-signing mode** (`bcdedit /set testsigning on`) with **Secure Boot disabled**.

There is no free third path for kernel-mode.

**Workaround ✅ CHOSEN: stay in user mode wherever possible.**

| Need | Mode | Signing pain |
|---|---|---|
| Virtual camera | **User mode** via `MFCreateVirtualCamera` | None — this is the good news |
| Input injection into Windows | **User mode** via `SendInput` | None |
| Virtual gamepad | Kernel, but **ViGEmBus is already signed and distributable** | None — use the existing signed driver |
| Virtual display (second screen) | **Kernel** — Indirect Display Driver | Full pain. 🔭 Deferred to v2. |
| Virtual audio endpoint | **Kernel** | Full pain. 🔭 Deferred to v2. |

**Design consequence:** v1 ships zero self-signed kernel drivers. The two features that need them are the two features deferred. Every driver document in `06-platform-windows/drivers/` separates a "personal / test-signed" track from a "distributable" track so you always know which one you are on.

---

## Summary table — wall to design response

| Wall | Design response | Document |
|---|---|---|
| 1. Clipboard read | Edge-cross sync baseline + Shizuku enhancement | `04-features/clipboard.md` |
| 2. Input injection | `PrivilegeProvider` abstraction, Shizuku default | `05-platform-android/privilege-provider.md` |
| 3. Projection consent | Single long-lived virtual display, `SYSTEM_ALERT_WINDOW`, resume UX | `04-features/screen-mirror.md` |
| 4. Webcam | PC-side user-mode virtual camera | `06-platform-windows/drivers/virtual-camera.md` |
| 5. Bufferbloat | QUIC stream classes, datagrams for input, bulk rate cap | `03-transport/quic-streams-qos.md` |
| 6. Background kill | One FGS, locks, OEM onboarding | `05-platform-android/foreground-service.md` |
| 7. Driver signing | User mode only in v1 | `06-platform-windows/drivers/signing-and-test-mode.md` |

---

## Sources

- Media projection — Android Developers: https://developer.android.com/media/grow/media-projection
- Use a device as a webcam — AOSP: https://source.android.com/docs/core/camera/webcam
- Android 13 sideloading restriction and accessibility APIs — Esper: https://www.esper.io/blog/android-13-sideloading-restriction-harder-malware-abuse-accessibility-apis
- Advanced Protection Mode restricting Accessibility services — Android Authority, Feb 2026: https://www.androidauthority.com/p-3640742/
- Google limits Android accessibility API — Help Net Security, Mar 2026: https://www.helpnetsecurity.com/2026/03/19/google-android-accessibility-api-restrictions/
- Google issue tracker 378542616 (MediaProjection background-start deadlock): https://issuetracker.google.com/issues/378542616

---

## Agent instructions

This document is **binding constraint information**, not a task.

Before implementing any feature, check whether it touches a wall above. If it does:
1. Implement the stated workaround, not the naive approach.
2. Make the degraded path work first, the privileged path second.
3. Surface the current capability state to the user — never fail silently because a wall was hit.

**Do not** attempt to circumvent Walls 1, 2, 3 or 7 by undocumented means (reflection against hidden APIs, exploiting installer loopholes, disabling signature checks programmatically). Those break on the next Android or Windows update and are indistinguishable from malware techniques.
