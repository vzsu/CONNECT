# Windows Drivers — Overview and Decision Table

**Addresses:** Wall 7
**Read this before any other file in this folder.**

---

## The one thing to understand first

Windows 10/11 x64 refuses to load an unsigned kernel-mode driver. There are exactly two ways to get one loaded:

| Path | Requirement | Cost |
|---|---|---|
| **Properly signed** | EV code-signing certificate + submission to the Microsoft Hardware Developer portal for attestation signing | Verifiable business identity, annual certificate cost, a portal account, and a submission cycle per driver build |
| **Test-signed** | `bcdedit /set testsigning on` **and Secure Boot disabled** | Free, but the machine shows a desktop watermark, some DRM and anti-cheat software refuses to run, and disabling Secure Boot weakens the machine |

There is no free third path. Anyone who tells you otherwise is describing a driver someone else already signed.

**Consequence for CONNECT:** v1 ships **zero self-signed kernel drivers.** Everything in v1 is user-mode or uses an already-signed third-party driver.

---

## The decision table

| Need | Mode | Mechanism | Signing | v1? |
|---|---|---|---|---|
| **Virtual camera** | **User** ✅ | `MFCreateVirtualCamera` (Windows 11) | None needed | ✅ Yes |
| **Input injection** | **User** ✅ | `SendInput` via JNA | None needed | ✅ Yes |
| **Input capture** | **User** ✅ | `WH_MOUSE_LL`, `WH_KEYBOARD_LL`, Raw Input | None needed | ✅ Yes |
| **Virtual gamepad** | Kernel | **ViGEmBus — already signed and redistributable** | Someone else's problem | ✅ Yes, if needed |
| **Virtual serial port** | Kernel | `com0com` (test-signed) or a named-pipe shim | Third party / none | ◐ Partial — see below |
| **Virtual display** (second screen) | **Kernel** | Indirect Display Driver (IddCx) | Full EV + attestation | 🔭 v2 |
| **Virtual audio endpoint** (mic/speaker) | **Kernel** | APO / audio driver | Full EV + attestation | 🔭 v2 |

> **Read the pattern.** The two features deferred in `scope-in-out.md` — second display and system-wide virtual microphone — are deferred *because* they are the two that need a signed kernel driver. The scope decision and the signing reality are the same decision, viewed from two sides.

---

## The lucky one: `MFCreateVirtualCamera`

Windows 11 added a Media Foundation API that registers a **system-wide virtual camera from user mode**. It appears in Zoom, Teams, OBS, Chrome, everything that enumerates cameras, and requires no driver and no signing.

This single API is what makes FR-9.1 achievable in v1. Without it, the webcam feature would be deferred alongside the display and audio work.

⚠️ **Windows 11 only.** On Windows 10 the equivalent is a DirectShow filter — user-mode COM, registered per-user, but DirectShow is legacy and not every modern application enumerates DirectShow sources. If Windows 10 support is needed, that is a second implementation, and its limitations should be stated rather than papered over.

---

## The honest path for the deferred two

If the second display or the system microphone become genuinely necessary before v2, the options in order of sanity:

| Option | Notes |
|---|---|
| **Use an existing signed driver** | For audio: an established virtual-audio-cable product the user already installs. For display: recommend spacedesk or similar. Less elegant, zero signing cost, works today. |
| **Test-signing for personal use** | Acceptable for the owner's own machine. Not acceptable to recommend to anyone else. Document the Secure Boot trade-off honestly. |
| **Obtain an EV certificate** | Correct if CONNECT ever becomes a distributed product. A business decision, not an engineering one. |
| **Build it anyway and hope** | Not an option. The driver will not load. |

---

## Rules for all native code in this project

From ADR-003:

1. **Native components are thin shims.** No state, no protocol knowledge, no business logic. If a native component is making a decision, it is doing too much and the decision belongs in Kotlin.
2. **The FFI surface is narrow and documented.** Each native component's header is the contract; write it before the implementation.
3. **Every native component must have a no-op fallback.** If the virtual camera fails to register, the camera plugin reports unavailable; the daemon does not crash and the rest of the app is unaffected.
4. **Native code must never be on the critical path for a non-native feature.** A broken virtual-camera DLL must not stop file transfer working.

---

## Build and distribution

| Item | Approach |
|---|---|
| Toolchain | MSVC via CMake; built separately from the Gradle project |
| Output | DLLs shipped alongside the JRE in the MSI |
| Loading | JNA for simple C APIs; JNI for the COM-heavy virtual camera |
| CI | 🔭 Native builds need a Windows runner. Until one exists, build locally and commit the binaries with a documented reproducible procedure. State that this is a stopgap, not a practice to keep. |

---

## Files in this folder

| File | Covers | Status |
|---|---|---|
| `virtual-camera.md` | `MFCreateVirtualCamera`, user mode | ✅ v1 |
| `input-injection.md` | `SendInput`, hooks, ViGEm | ✅ v1 |
| `virtual-display.md` | IddCx indirect display driver | 🔭 v2 |
| `virtual-audio.md` | Virtual audio endpoint | 🔭 v2 |
| `signing-and-test-mode.md` | The full signing procedure for both tracks | reference |

---

## Agent instructions

**Task:** none. This is a routing and constraint document.

**Binding rules for every task in this folder:**
1. Do not write a kernel-mode driver unless the task explicitly says to and the owner has confirmed the signing path.
2. Prefer a user-mode API over a kernel one even when the kernel one is technically better.
3. Prefer an existing signed third-party driver over writing one.
4. Every native component ships with a fallback and cannot break a non-native feature.
5. If a task appears to require a kernel driver that is not in the v1 column above, **stop and report it** rather than building it.
