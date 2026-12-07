# ADR-002 — Shizuku as the default privilege provider on Android

**Status:** ✅ Accepted
**Date:** 2026-11-28
**Satisfies:** FR-3.4, FR-4.1, FR-8.2
**Depends on:** `01-vision/platform-walls.md` Walls 1 and 2

---

## Context

Three headline features need privileges a normal Android app cannot have:

| Feature | Needs |
|---|---|
| Background clipboard read (FR-4.1) | Foreground focus, or shell UID |
| Input injection into other apps (FR-3.4, FR-8.2) | AccessibilityService, shell UID, or root |
| Low-friction screen capture | Nothing extra, but shell UID removes the per-session consent dance |

The accessibility route has been progressively closed: Android 13 may block enabling an accessibility service for an app installed from a raw APK, and in 2026 Advanced Protection Mode gained the ability to disable the Accessibility Service API for apps not declared as accessibility tools.

---

## Options

### Option A — AccessibilityService

**For:** no companion app, survives reboot, user-grantable.
**Against:** blocked for raw-APK sideloads on Android 13+; further restricted under Advanced Protection Mode in 2026; the enabling dialog is frightening and is exactly what banking trojans ask for; Google's direction of travel is toward more restriction, not less. Building the product's core on an API being actively narrowed is a bet against the platform owner.

### Option B — Root

**For:** everything works, no caveats.
**Against:** requires an unlocked bootloader; the Redmi Pad and Narzo in the fleet are not rooted; breaks banking apps and Play Integrity; a security disaster if the app is ever compromised. Support it, don't require it.

### Option C — Shizuku ✅ CHOSEN as default

Shizuku (RikkaW) runs a process as the **shell UID** — started via wireless ADB pairing or root — and exposes privileged system APIs to ordinary apps over Binder. This is the same privilege level `scrcpy` obtains by pushing a server and running it with `app_process`.

**For:**
- Shell UID covers clipboard read, input injection and display capture.
- No accessibility service, so none of Wall 2's restrictions apply.
- Widely used, actively maintained, well understood by the Android power-user community.
- Degrades cleanly: if Shizuku isn't running, the app still works, just with less.

**Against:**
- ⚠️ On most devices Shizuku must be restarted after every reboot via wireless-ADB pairing. This is a real, recurring, user-visible cost.
- A second app to install.
- Non-starter for general distribution.

### Option D — Accept the limitations, ship nothing privileged

**For:** simplest, most distributable.
**Against:** removes three of the headline features. Not what is being built.

---

## Decision

A **`PrivilegeProvider` abstraction with three implementations**, Shizuku as the default and expected mode:

```
NONE    — plain app. Files, notifications, media, sensors, camera, mirror-with-consent.
SHIZUKU — shell UID. Adds background clipboard, input injection, frictionless capture.
ROOT    — adds uinput-level input and anything else, if available.
```

Every feature declares a minimum provider level. **The app must be fully functional and pleasant at `NONE`** — that is the acceptance bar, not an afterthought. Privileged features appear as "unlock with Shizuku" affordances rather than broken buttons.

---

## Consequences

**Accepted:**
- A recurring post-reboot setup step. Mitigation: the Island shows a persistent, non-nagging "privileged features paused — restore" state with a one-tap deep link into Shizuku and a short written procedure. Treat it as a first-class UI state, designed, not an error toast.
- Not distributable to non-technical users. Already accepted in `scope-in-out.md`.
- A dependency on Shizuku's API remaining stable.

**Gained:**
- Does not depend on an API Google is actively restricting.
- Clean degradation story that also makes the codebase testable — `NONE` is the easy path to unit-test.
- Same privilege model as the best-understood project in this space (`scrcpy`).

---

## Revisit if

- Shizuku becomes unmaintained or is blocked by a future Android release, **or**
- Google provides a legitimate companion-device API covering input injection (watch the `CompanionDeviceManager` surface), **or**
- the reboot friction proves intolerable in daily use over a month of real usage.

---

## Agent instructions

**Task:** none from this ADR directly. Implement `05-platform-android/privilege-provider.md`.

**Binding rule for every other task:** when implementing any Android feature, you must implement the `NONE` path first and prove it works before adding the `SHIZUKU` path. A feature that only works at `SHIZUKU` and shows nothing at `NONE` fails review.
