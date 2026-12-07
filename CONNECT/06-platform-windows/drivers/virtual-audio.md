# Virtual Audio Endpoint

**Status:** 🔭 **DEFERRED to v2** for the system-wide case. Partial in v1.
**Would support:** FR-9.2 (phone mic as PC mic), and PC audio → phone speaker
**Mode:** Kernel — audio driver / APO
**Signing:** Full EV + attestation ⚠️

---

## What works in v1 and what does not

| Capability | v1 | Why |
|---|---|---|
| Phone mic captured, encoded, delivered to CONNECT | ✅ | Pure application code |
| Phone mic audio recorded to a file | ✅ | |
| Phone mic usable **inside CONNECT's own UI** | ✅ | |
| Phone mic appears as a **system microphone** in Zoom, Discord, OBS | 🔭 v2 | Needs a kernel audio endpoint |
| PC audio routed to phone speaker | 🔭 v2 | Needs a kernel audio endpoint, plus latency makes it marginal |

**Say this plainly in the UI.** Shipping a "use your phone as a microphone" feature that only works inside our own app, without saying so, is the kind of thing that makes users distrust everything else in the product.

---

## Why there is no user-mode escape here

The camera case got lucky: `MFCreateVirtualCamera` is a user-mode API that registers a system-wide camera. Audio has no equivalent. Presenting a capture or render endpoint to the Windows audio engine means an audio driver, which means kernel mode, which means Track A signing (`signing-and-test-mode.md`).

🔬 Re-check this before starting v2 work — it is exactly the kind of gap Microsoft has filled before.

---

## The documented workaround for v1

Virtual audio cable products already exist, are already signed, and are widely installed:

> If you already use a virtual audio cable, select it as CONNECT's audio output in Settings, and select it as your microphone in Zoom. CONNECT will route your phone's microphone into it.

This costs an afternoon of integration, requires no driver work, and gives the user a working feature today. Detect common virtual cables and offer them in a dropdown.

---

## Technical notes for whenever v2 happens

### Latency budget
| Stage | 🔬 Estimate |
|---|---|
| `AudioRecord` capture (20 ms frames) | 20 ms |
| Opus encode | 2–5 ms |
| Wire | 2–15 ms |
| Jitter buffer | 20–60 ms |
| Opus decode | 1–3 ms |
| Windows audio engine | 10–30 ms |
| **Total** | **55–133 ms** |

Acceptable for voice calls and recording. **Not acceptable for music monitoring or anything where you hear yourself.** Say so.

### The jitter buffer exception
Audio is the one place in this project where buffering is correct. A dropped video frame is invisible; a gap in audio is an audible click. Use a small adaptive buffer (20–60 ms), sized from measured jitter. Everywhere else in CONNECT, buffering is the enemy — here it is the fix. Know why the exception exists before applying it anywhere else.

### Codec
Opus, 48 kHz, mono for voice, 24–32 kbps. Designed for exactly this, handles loss gracefully, and is the standard for a reason.

### Echo cancellation
If PC audio ever plays to the phone while the phone's mic is also captured, there is a feedback loop. Android's `AcousticEchoCanceler` helps but is not sufficient across devices. 🔭 Treat full-duplex audio as a separate problem, not a free consequence of having both halves.

---

## Agent instructions

**Task for v1:** implement the Android capture half and the in-app path only. Implement virtual-cable detection and routing as the documented workaround.

**Acceptance criteria (v1):**
- [ ] Phone mic captured at 48 kHz mono, Opus-encoded in 20 ms frames, delivered over `REALTIME` class.
- [ ] Adaptive jitter buffer, 20–60 ms, sized from measured jitter.
- [ ] No audible gaps at 5% injected packet loss.
- [ ] Audio is usable inside CONNECT and recordable to a file.
- [ ] Common virtual audio cables detected and offered as an output target.
- [ ] **The UI states clearly that a system-wide virtual microphone is not available in v1** and explains the virtual-cable workaround.
- [ ] Measured end-to-end latency reported with conditions.

**Do not:**
- Build an audio driver.
- Imply the phone appears as a system microphone.
- Omit the jitter buffer because "buffering adds latency" — read the exception above.
- Enable full-duplex audio without addressing echo.
