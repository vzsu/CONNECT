# Virtual Display — Phone/Tablet as a Second Screen

**Status:** 🔭 **DEFERRED to v2.** Not in v1 scope.
**Would support:** a feature not in the FR list — see `01-vision/scope-in-out.md`
**Mode:** Kernel — Indirect Display Driver (IddCx)
**Signing:** Full EV + attestation required ⚠️

This document exists so the decision is recorded and so that if it is revisited, the work starts from knowledge rather than optimism.

---

## What it would do

The Redmi Pad appears in Windows Display Settings as a real second monitor. You extend your desktop onto it, drag windows there, and it behaves like a monitor rather than a mirror.

This is genuinely different from screen mirroring, which shows the phone's screen on the PC. This is the opposite direction and it needs the PC to believe a display exists.

---

## Why it is hard

Windows has no user-mode way to add a display. The supported mechanism is the **Indirect Display Driver** model (IddCx), which is kernel-adjacent: a UMDF driver paired with the IddCx class extension, delivered as a driver package, subject to full driver signing.

| Requirement | Reality |
|---|---|
| Driver package | `.inf`, `.dll`, `.cat` built with the WDK |
| Signing | EV certificate + Microsoft attestation (`signing-and-test-mode.md` Track A) |
| Iteration | Each build needs re-signing for distribution |
| Scope | This is a product in its own right — spacedesk and Deskreen exist because it is a whole thing |

---

## What it would involve, for estimation

1. IddCx driver: swap-chain handling, monitor mode enumeration, EDID synthesis.
2. A user-mode service that pulls frames from the driver's swap chain.
3. Hardware H.264 encode of those frames — a second encode pipeline, distinct from the mirror plugin's.
4. Android side: a decode-and-display surface with touch input mapped back as a Windows digitiser or mouse.
5. Handling DPI, resolution changes, hot-plug, and sleep/resume.
6. Latency work — a second display that lags is unusable in a different and more annoying way than a laggy mirror, because you are reading text on it.

🔬 No time estimate is given here, deliberately. Any number would be invented, and the honest statement is: this is comparable in size to the rest of v1's video work combined.

---

## The alternatives, in order

| Alternative | Verdict |
|---|---|
| **Recommend spacedesk or Deskreen** | ✅ Best answer today. They already solved it, they are signed, they work. Integrate by detecting them and linking to them, not by competing. |
| Use the existing mirror plugin in reverse | ✗ Fundamentally different. Mirroring the PC's primary display to the tablet is possible and much easier, but it is a duplicate screen, not an extended desktop. Worth offering as "Duplicate to tablet" — it is cheap and some users want exactly that. |
| Wait for a user-mode API | 🔬 Microsoft added `MFCreateVirtualCamera` for the camera case; whether a display equivalent appears is unknown. Re-check before starting. |
| Build it | Only with a deliberate decision to take on Track A signing |

---

## What v1 should do instead

Ship **"Duplicate screen to tablet"** — mirror the PC's primary display to an Android device using the existing mirror plugin's pipeline in reverse. It is a small addition to work already being done, it covers a real use case (showing something to someone across the table, following a reference while working), and it requires no driver at all.

Be clear in the UI that this is duplication, not an extended desktop, and point to spacedesk for the latter. Users respect a tool that tells them where its edge is.

---

## Agent instructions

**Task:** **Do not implement this.** If a task appears to require a virtual display, stop and report it.

If the owner explicitly decides to revisit:
1. First re-check whether a user-mode display API has appeared since this document was written.
2. Then confirm the signing track with the owner before writing any code.
3. Then produce a spike that proves frame delivery and latency before building the full feature.

**Do not:**
- Build an IddCx driver without explicit instruction and a confirmed signing path.
- Tell a user to enable test signing in order to use a display feature.
- Describe "Duplicate screen to tablet" as an extended desktop.
