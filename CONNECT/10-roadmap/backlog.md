# Backlog

Everything deferred, with the reason and the trigger that would bring it forward. A backlog without reasons becomes a wishlist nobody can prioritise.

---

## Blocked on a signed driver

| Item | Blocker | Alternative today |
|---|---|---|
| Phone/tablet as an extended second display | IddCx kernel driver, EV + attestation signing | Recommend spacedesk; ship "Duplicate to tablet" using the mirror pipeline |
| System-wide virtual microphone | Kernel audio endpoint | Document the virtual-audio-cable workaround |
| PC audio → phone speaker | Same, plus latency makes it marginal | — |

**Trigger to revisit:** a user-mode API appears (as `MFCreateVirtualCamera` did for the camera), or the owner decides to take on Track A signing.

---

## Blocked on scope / threat model

| Item | Reason | Trigger |
|---|---|---|
| Relay through the owner's VPS | Changes "LAN-only" to "LAN-first". Design exists in `discovery-ladder.md`; threat model needs revisiting. | Wanting access from outside the house |
| Dynamic third-party plugin loading | Needs a sandbox and a signing story. Loading arbitrary JARs with daemon privileges is a vulnerability. | Someone other than the owner wants to extend it. The local API covers the owner's own case already. |
| Multi-user / multi-household | One owner, one fleet. Guest TTL covers the visitor case. | Unlikely |

---

## Blocked on platform

| Item | Reason |
|---|---|
| iOS / iPadOS nodes | No background service model, no input injection, no equivalent APIs. Cannot reach parity. |
| Windows ARM | Not in the fleet; doubles native build work |
| Android below API 26 | No devices; each SDK level is a separate behavioural variant to test |

---

## Deferred by priority, not by blocker

These are buildable and simply not worth doing yet.

| Item | Note |
|---|---|
| macOS / Linux daemon | Near-free thanks to Kotlin/JVM. Do it when there is a machine that needs it. |
| USB/IP generic passthrough | MIDI and serial have purpose-built bridges, which are better. This is for everything else. |
| Wi-Fi Aware / Wi-Fi Direct discovery | Phase 4. The home network works without it. |
| Virtual gamepad (ViGEm) | Easy, low demand |
| Continuous folder sync | **Do not build.** Run Syncthing alongside. |
| Universal cross-device search | Interesting, large, no urgency |
| Remote lock PC by phone proximity | Nice, small, needs BLE RSSI hysteresis work to avoid flapping |
| Clipboard image editing / annotation | Feature creep; out of character for the product |
| Per-app notification rules beyond allow/block | Add when the simple version proves insufficient |

---

## Ideas recorded, not committed

Things worth remembering, with no decision attached.

- **Phone as a macro deck** — a grid of user-scriptable buttons firing local-API actions. Cheap once the API exists, and genuinely useful.
- **Phone as trackpad / numpad** — the reverse-direction input case, partially covered by FR-3.4.
- **Watched-folder push** — one-way, not sync. Smaller than full sync and covers "pull my camera roll" neatly. Already half-built by the rules engine example.
- **Automatic USB-mode switching** — detect the cable and transparently move the session to the faster path.
- **Link-quality history** — graph RSSI and latency over time. Would make "is it my app or my Wi-Fi?" answerable without a measurement run.
- **Transfer scheduling** — "send this when I'm on home Wi-Fi", expressible as a rule once the rules engine exists.

---

## How to use this file

When an idea arrives mid-development, it goes here, not into the current phase. Write the reason it is deferred and what would change the decision. Then return to the task in hand.

This file is the mechanism that makes `01-vision/scope-in-out.md` enforceable — scope control fails when there is nowhere for a good idea to go.

---

## Agent instructions

**Task:** none.

**Binding rule:** if during implementation you identify something worth building that is not in the current phase, add it here with a reason and a trigger. Do not implement it, and do not expand the current task to accommodate it.
