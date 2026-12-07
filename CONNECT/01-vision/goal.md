# Goal and Requirements

## One-sentence goal

A self-hosted, LAN-first continuity layer that makes a Windows laptop and a set of Android devices behave as one machine: shared cursor, shared clipboard, resumable file transfer, mirrored notifications, and hardware passthrough — with an owner-controlled permission matrix and no cloud dependency.

---

## The devices in scope (reference fleet)

| Device | Role | Notes |
|---|---|---|
| Windows 11 laptop | Admin node, primary | Runs the daemon + Island UI. Issues capability grants. |
| Pixel 6a (Android) | Phone node | Primary test target. Clean AOSP-ish behaviour. |
| Redmi Pad (Android) | Tablet node | MIUI/HyperOS — aggressive background killing. The hard case. |
| Realme Narzo (Android) | Secondary phone | Realme UI — also aggressive background killing. |

> **Why name the real fleet:** OEM Android skins differ enormously in how they treat background services. Xiaomi and Realme are the two worst offenders for killing foreground services. Designing against a Pixel only and then testing on a Redmi at the end is a classic way to lose a month. See `09-testing/device-matrix.md`.

---

## Functional requirements

Each has an ID. Feature docs reference these IDs so traceability is possible.

### FR-1 Discovery and pairing
- **FR-1.1** Nodes on the same LAN discover each other automatically, with no IP entry.
- **FR-1.2** Pairing is explicit, mutual, and shows a short code on both screens to confirm.
- **FR-1.3** Once paired, nodes reconnect automatically whenever both are on the network.
- **FR-1.4** Pairing survives IP changes, router reboots, and app restarts.

### FR-2 Access control (the "admin toggle")
- **FR-2.1** One node is designated **admin**. It grants and revokes capabilities for every other node.
- **FR-2.2** Capabilities are granular: a device can be allowed to receive files but not read the clipboard.
- **FR-2.3** Some capabilities are per-session (require a fresh prompt each use), some are persistent.
- **FR-2.4** A device can be granted time-limited guest access that auto-expires.
- **FR-2.5** One action on the admin node revokes everything and rotates keys ("panic").
- **FR-2.6** An audit log records every capability use, viewable locally.

### FR-3 Cursor and keyboard sharing
- **FR-3.1** Moving the mouse off a configured screen edge transfers control to the assigned device.
- **FR-3.2** The edge→device mapping is user-configurable in a visual 2D layout editor, not a list.
- **FR-3.3** Keyboard input follows the cursor.
- **FR-3.4** On an Android node with a physical keyboard/mouse attached, the reverse direction also works.
- **FR-3.5** On an Android node without peripherals, touch continues to work normally and PC input is injected on top.
- **FR-3.6** Clipboard contents travel with the cursor at the moment of edge crossing.

### FR-4 Clipboard
- **FR-4.1** Copying on one node makes the content available on all permitted nodes.
- **FR-4.2** A clipboard **history** of the last N items is kept and is searchable.
- **FR-4.3** Text, URLs and small images are supported. Large payloads are promoted to a file transfer.

### FR-5 File transfer
- **FR-5.1** Arbitrarily large files transfer without loading into memory.
- **FR-5.2** Transfers run in the background; the app need not be in the foreground.
- **FR-5.3** If the connection drops mid-transfer, it resumes from the exact point, not from zero — including across an app restart or device reboot.
- **FR-5.4** Selecting a file offers a device picker; the receiving device shows an accept prompt (unless pre-authorised).
- **FR-5.5** On completion, the receiver can open the containing folder directly.
- **FR-5.6** A visible transfer queue supports pause, resume, reorder and cancel.
- **FR-5.7** Transfers must not starve cursor or clipboard traffic. **This is a hard requirement, see NFR-1.**

### FR-6 Drag and drop
- **FR-6.1** Dragging a file from the PC toward an assigned screen edge shows a drop-target overlay on the target device.
- **FR-6.2** Releasing the drag transfers the file and reveals it in the target's file browser.

### FR-7 Continuity surface (the Island)
- **FR-7.1** Incoming phone call on a paired phone surfaces on the PC Island with accept/reject.
- **FR-7.2** Active navigation surfaces as a live location/next-turn element.
- **FR-7.3** Media playing on any node surfaces with transport controls, in both directions.
- **FR-7.4** Notifications mirror to the PC, with working actions (reply, dismiss) and two-way dismissal sync.
- **FR-7.5** The Island collapses on an up-arrow tap to a minimal dark grey down-arrow stub that still indicates connected devices.
- **FR-7.6** The Island window has no title bar and no minimise/maximise/close chrome.

### FR-8 Screen mirror and remote control
- **FR-8.1** An Android node's screen can be mirrored to the PC.
- **FR-8.2** With `input.inject` granted, the mirror is interactive from PC keyboard and mouse.

### FR-9 Hardware bridge
- **FR-9.1** A phone camera can act as the PC's camera in any application.
- **FR-9.2** A phone microphone can act as the PC's microphone.
- **FR-9.3** Phone sensors (GPS, IMU, magnetometer) can be streamed to the PC as a standard feed.
- **FR-9.4** A MIDI device attached to the phone is usable from PC software.
- **FR-9.5** Serial devices attached to the phone are reachable from the PC for **configuration and telemetry only**. ⚠️ See `01-vision/scope-in-out.md` for the real-time control exclusion.
- **FR-9.6** Hardware bridging works with the CONNECT app in the background; no foreground window required.

### FR-10 Extensibility ("the dev-nerd layer")
- **FR-10.1** Every feature is a plugin against a documented SDK.
- **FR-10.2** A local HTTP/WebSocket API exposes every capability for scripting.
- **FR-10.3** A CLI wraps that API (`connect send file.zip --to pixel`).
- **FR-10.4** Configuration lives in plain text files that can be version-controlled.
- **FR-10.5** The daemon runs headless, with no UI installed.
- **FR-10.6** An automation rule engine supports event → condition → action.

---

## Non-functional requirements

These are the ones that make or break the project. Each has a measurable target and a verification method. All targets are marked 🔬 UNVERIFIED until measured per `09-testing/latency-harness.md`.

| ID | Requirement | Target | How measured |
|---|---|---|---|
| **NFR-1** | Cursor input latency, idle network | 🔬 target ≤ 25 ms p99 node-to-node | Timestamped input event vs injection, clock-synced |
| **NFR-2** | Cursor latency **during a saturating file transfer** | 🔬 target ≤ 40 ms p99 (max 1.6× the idle figure) | Same, with a bulk transfer running |
| **NFR-3** | Edge-crossing handoff | 🔬 target ≤ 50 ms from edge touch to cursor visible on target | Instrumented, both ends |
| **NFR-4** | Screen mirror glass-to-glass | 🔬 target ≤ 120 ms | High-speed camera or on-screen timer photographed |
| **NFR-5** | File transfer throughput | 🔬 target ≥ 60% of iperf3 raw TCP on same link | Compare against iperf3 baseline |
| **NFR-6** | Resume correctness | 100%, zero tolerance | Chaos test: kill process / drop Wi-Fi mid-transfer, hash-verify result |
| **NFR-7** | Reconnect after network loss | ≤ 3 s once network returns | Chaos test |
| **NFR-8** | Idle battery cost on phone | 🔬 target ≤ 2% per 8 h idle-connected | Battery Historian over an 8 h run |
| **NFR-9** | Daemon idle RAM | 🔬 target ≤ 150 MB PC, ≤ 80 MB Android | Task Manager / `dumpsys meminfo` |
| **NFR-10** | Zero data leaves the LAN by default | Absolute | Wireshark capture at the router during a full feature sweep |

> **Why targets are marked UNVERIFIED:** numbers in specs are frequently copied from marketing material and then treated as facts. Every figure above is a design budget chosen to be plausible, not a measurement. The first thing Phase 0 does is replace these with real numbers from your actual router and devices. If the measured figure is worse, you change the design or you change the target — you do not pretend.

---

## Anti-requirements

Things that sound desirable and are deliberately rejected:

| Rejected | Reason |
|---|---|
| Cloud account / login | The entire value proposition is local control. Cloud adds auth, privacy surface, outage dependency. |
| iOS support | Apple provides no equivalent of Android's background services, accessibility injection, or UVC gadget. Not possible at parity. |
| Cross-platform UI framework (React Native, Flutter) | Explicit owner constraint. Native Kotlin on Android. |
| Internet relay as the default path | LAN-first. A relay is an opt-in fallback only (see `03-transport/discovery-ladder.md`). |
| Real-time flight-control passthrough | Safety. See `scope-in-out.md`. |

---

## Agent instructions

Do not implement anything from this file. This file is the requirements register.

When implementing any other document:
1. Find the FR/NFR IDs that document claims to satisfy.
2. On completion, state which IDs are now satisfied and which remain partial.
3. If an implementation makes an FR impossible, stop and report it rather than silently dropping the requirement.

**Do not** add requirements to this file. New requirements come from the owner only.
