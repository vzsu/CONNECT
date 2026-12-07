# CONNECT — Start Here

**Project:** CONNECT — a LAN-only device ecosystem layer for Windows PCs and Android devices.
**Owner:** Aaws
**Status:** Specification. No code written yet.
**Doc version:** 1.0

---

## What this document set is

This is a complete architectural specification, written so that two different readers can both use it:

1. **A coding agent** (Claude Code, Hermes, or similar). Every document ends with an `## Agent instructions` block containing a build task, explicit acceptance criteria, and a "do not do this" list. An agent should be handed **one document at a time**, never the whole folder.
2. **A junior engineer who can code but has never architected a real-time distributed system.** Every non-obvious decision has a `> **Why:**` callout explaining the reasoning, what the naive alternative is, and what breaks if you take the naive path.

If you only read one other file, read `02-architecture/overview.md`.

---

## Read order

Do not read these alphabetically. Read in this order:

| Order | File | What you get |
|---|---|---|
| 1 | `01-vision/goal.md` | What we are building and the hard requirements |
| 2 | `01-vision/scope-in-out.md` | What v1 deliberately does not do |
| 3 | `01-vision/platform-walls.md` | **Critical.** The 7 OS-level walls that shape everything |
| 4 | `01-vision/prior-art.md` | Existing projects to study before writing a line |
| 5 | `02-architecture/overview.md` | The layer model |
| 6 | `02-architecture/message-envelope.md` | The single most important data structure in the project |
| 7 | `02-architecture/capability-model.md` | How permissions work |
| 8 | `03-transport/latency-budget.md` | Why "never lags" is an engineering budget, not a wish |
| 9 | `10-roadmap/phases.md` | What to build first |
| 10 | Everything else, as needed |

---

## Folder map

```
00-START-HERE.md       this file
01-vision/             what and why
02-architecture/       the shape of the system
03-transport/          networking, the hardest part
04-features/           one spec per plugin
05-platform-android/   Kotlin / Android specifics
06-platform-windows/   PC daemon, island UI, drivers
07-design-system/      motion + visual language
08-dev-process/        environment, git, agent workflow
09-testing/            how we prove it works
10-roadmap/            build order and backlog
```

---

## Full file index

| File | What it covers |
|---|---|
| `01-vision/goal.md` | FR and NFR register — every requirement with an ID |
| `01-vision/scope-in-out.md` | What v1 does not do, and the scope-creep tripwires |
| `01-vision/platform-walls.md` | **The 7 OS-level walls** and the chosen workaround for each |
| `01-vision/prior-art.md` | KDE Connect, scrcpy, Deskflow, Syncthing, LocalSend, tus |
| `02-architecture/overview.md` | Layer model, Gradle modules, dependency rules, threading |
| `02-architecture/message-envelope.md` | **The single most important data structure** |
| `02-architecture/capability-model.md` | Signed grants, the permission matrix, audit log |
| `02-architecture/plugin-sdk.md` | The Plugin interface and the rules every plugin obeys |
| `02-architecture/adr/ADR-001-quic-transport.md` | Why QUIC, and what would make us change |
| `02-architecture/adr/ADR-002-shizuku-privilege.md` | Why Shizuku over AccessibilityService |
| `02-architecture/adr/ADR-003-kotlin-everywhere.md` | One protocol implementation, native only where forced |
| `02-architecture/adr/ADR-004-tcp-udp-transport.md` | Why the built transport is TCP + UDP + Noise, not QUIC (provisional, supersedes ADR-001 in part) |
| `03-transport/latency-budget.md` | Where every millisecond goes; how to measure |
| `03-transport/quic-streams-qos.md` | **The QoS scheduler and bulk pacer** — the heart of NFR-2 |
| `03-transport/discovery-ladder.md` | mDNS → Wi-Fi Direct → BLE → USB, and AP-isolation diagnosis |
| `03-transport/pairing-crypto.md` | Noise handshakes, SAS confirmation, key storage, threat model |
| `03-transport/clock-sync.md` | Why synced clocks are load-bearing, and the minimum-RTT rule |
| `04-features/TEMPLATE.md` | Copy this for any new feature |
| `04-features/file-transfer.md` | Chunking, resume, dedup, path-traversal safety |
| `04-features/clipboard.md` | Two modes, loop prevention, the sensitive flag |
| `04-features/input-edge-crossing.md` | Screen layout, the crossing sequence, stuck modifiers |
| `04-features/screen-mirror.md` | Wall 3 compliance, encoder settings, frame dropping |
| `04-features/notifications-media-calls.md` | Three continuity plugins and their privacy rules |
| `04-features/hardware-bridge.md` | Camera, mic, sensors, MIDI, serial — and the RC safety block |
| `04-features/fleet-handoff-rules.md` | Dashboard, continuity beacons, automation engine |
| `04-features/local-api-cli.md` | The scriptable surface; how an agent drives the fleet |
| `05-platform-android/privilege-provider.md` | NONE / SHIZUKU / ROOT, and the reboot problem |
| `05-platform-android/foreground-service.md` | Locks, Doze, and the OEM-killing onboarding |
| `05-platform-android/kotlin-setup-and-storage.md` | Toolchain, scoped storage, SAF, in-context permissions |
| `06-platform-windows/daemon-and-shell.md` | Packaging, SendInput, hooks, clipboard, firewall |
| `06-platform-windows/island-window.md` | The borderless floating window and its four states |
| `06-platform-windows/drivers/00-driver-overview.md` | **Read before any driver work** — the decision table |
| `06-platform-windows/drivers/virtual-camera.md` | MFCreateVirtualCamera, user mode, no signing ✅ |
| `06-platform-windows/drivers/input-injection.md` | SendInput, low-level hooks, ViGEm |
| `06-platform-windows/drivers/virtual-display.md` | 🔭 Deferred — why, and what to recommend instead |
| `06-platform-windows/drivers/virtual-audio.md` | 🔭 Partially deferred — what v1 ships |
| `06-platform-windows/drivers/signing-and-test-mode.md` | The honest cost of both signing tracks |
| `07-design-system/motion-theory.md` | The four properties that make motion feel right |
| `07-design-system/visual-language-and-tokens.md` | Apple physics, Nothing pixels — tokens and components |
| `08-dev-process/environment-and-workflow.md` | Setup, git, definition of done, **how to drive an agent** |
| `09-testing/strategy.md` | Five test layers and the one test that defines the product |
| `09-testing/latency-harness.md` | The HUD and record/replay — **built first** |
| `09-testing/network-chaos.md` | Twelve chaos scenarios and fuzzing |
| `09-testing/device-matrix.md` | Manual checklists and OEM settings per brand |
| `10-roadmap/phases.md` | Six phases with exit criteria, plus the risk register |
| `10-roadmap/backlog.md` | Everything deferred, with reasons and triggers |

---

## Glossary

Learn these eleven terms before reading further. They are used everywhere without re-explanation.

| Term | Meaning in this project |
|---|---|
| **Node** | Any device running CONNECT. A laptop, a phone, a tablet. There is no "server" and no "client" — all nodes run the same core. |
| **Daemon / Core** | The headless engine on each node. Holds transport, session state, plugins. Has zero UI dependencies. |
| **Island** | The floating UI on the PC, pinned top-centre. Also the Android equivalent surface. Purely a view onto the daemon. |
| **Envelope** | The single message format every piece of data travels in. See `02-architecture/message-envelope.md`. |
| **Plugin** | A feature module (file transfer, clipboard, cursor). Declares which capabilities it needs and which message types it handles. |
| **Capability (cap)** | A named permission, e.g. `file.recv`, `clip.read`, `input.inject`. The unit of the admin access-control model. |
| **Pairing** | One-time cryptographic trust establishment between two nodes. Produces long-term keys. |
| **Session** | A live authenticated connection between two paired nodes. |
| **Stream class** | A QoS priority tier on the transport: `realtime`, `control`, `bulk`. |
| **Privilege provider** | The abstraction over how much power we have on Android: `NONE`, `SHIZUKU`, or `ROOT`. |
| **Edge crossing** | The cursor leaving one screen's edge and appearing on another device. |

---

## The three rules that keep this project buildable

Written here because they are violated by default, and each violation costs weeks.

**Rule 1 — One bus, one envelope.**
Cursor movement, a clipboard string, a 4 GB file chunk, and a notification all travel as the same `Envelope` type with different payloads. The moment you add a second "special" transport path for one feature, versioning and capability enforcement break. If a new feature seems to need its own socket, it does not; it needs a new stream class.

**Rule 2 — The core must compile and run with no UI.**
Enforced mechanically: `core` is a Gradle module that is forbidden from depending on `ui-android` or `ui-desktop`. If you can't run the whole system headless from a CLI, you cannot test it, script it, or drive it from an agent.

**Rule 3 — Measure before optimising, and build the measuring tool first.**
The latency HUD (`09-testing/latency-harness.md`) is Phase 0 work, not Phase 5 work. Every claim in this spec about speed is a budget to be verified on real hardware, not a fact.

---

## How to hand these docs to an agent

See `08-dev-process/environment-and-workflow.md` for the full procedure. Short version:

1. Give the agent `00-START-HERE.md` + `02-architecture/overview.md` + `02-architecture/message-envelope.md` as permanent context.
2. Give it exactly **one** feature or component doc as the task.
3. Require it to output the acceptance-criteria checklist with evidence before you accept the work.
4. Never let an agent modify `02-architecture/message-envelope.md` without you reviewing the diff by hand.

---

## Status key used in these docs

| Marker | Meaning |
|---|---|
| ✅ DECIDED | Settled. Do not re-litigate without an ADR. |
| ⚠️ RISK | Known hazard, mitigation stated. |
| 🔬 UNVERIFIED | A number or behaviour that must be measured on real hardware before being trusted. |
| 🔭 DEFERRED | Out of v1 scope, parked in `10-roadmap/backlog.md`. |
