# Scope — In and Out for v1

A specification without an exclusion list is a wish. This file is what stops the project from becoming infinite.

---

## In scope for v1

Ordered by phase. See `10-roadmap/phases.md` for sequencing.

| Area | In v1 |
|---|---|
| Transport | QUIC over LAN, mDNS discovery, Noise pairing, three QoS classes, clock sync |
| Access | Capability matrix, admin node, per-session prompts, guest TTL, audit log, panic revoke |
| Files | Resumable chunked transfer, dedup, queue, shell integration both ways |
| Clipboard | Text + URL + small image, history buffer, clipboard-on-edge-cross |
| Input | PC↔PC edge crossing, PC→Android edge crossing via privilege provider |
| Island | Devices, transfers, media, notifications, calls, collapse/expand |
| Mirror | Android→PC screen mirror, optional interactive |
| Hardware | Camera-as-webcam, mic, sensors (GPS/IMU) |
| Extensibility | Plugin SDK, local API, CLI, headless mode, TOML config |
| Tooling | Latency HUD, protocol replay log, chaos test harness |

---

## Out of scope for v1 — and why

| Excluded | Reason | Where it goes |
|---|---|---|
| **iOS / iPadOS nodes** | No background service model, no input injection, no usable equivalent APIs. Supporting it would mean a crippled second-class node that poisons the protocol design with lowest-common-denominator thinking. | Never |
| **macOS / Linux desktop nodes** | Not in the owner's fleet. The daemon is written to be portable (Kotlin/JVM) so this is additive later, not a rewrite. | 🔭 v2 |
| **Real-time RC/flight control passthrough** | ⚠️ **Safety exclusion.** An ExpressLRS/CRSF control link tolerates single-digit millisecond jitter. Wi-Fi delivers tens of milliseconds, spikily, and can stall for hundreds. Routing stick inputs through a laptop over Wi-Fi to a transmitter is a flyaway and a crash into something or someone. Configuration (Betaflight/ELRS settings), telemetry readback, and blackbox log pull are fine — they are not in a control loop. | Never, by policy |
| **Phone/tablet as a second PC display** | Requires a Windows **indirect display driver** (kernel-mode, signed). Genuinely large: it's a whole separate product (see spacedesk, Deskreen). | 🔭 v2, see `06-platform-windows/drivers/virtual-display.md` |
| **PC audio output → phone speaker** | Latency makes it useless for anything but passive listening, and the Windows side needs a virtual audio endpoint driver. Mic direction (phone→PC) is in scope and is the easier half. | 🔭 v2 |
| **Generic USB passthrough (USB/IP)** | Works acceptably for HID and serial, badly for anything isochronous or bandwidth-heavy, and needs a Windows USB/IP client. MIDI and serial get purpose-built bridges instead, which are better anyway. | 🔭 v2 |
| **Folder sync (continuous two-way)** | One-shot transfer and watched-folder push are in v1. Full bidirectional sync with conflict resolution is Syncthing's entire product. Don't rebuild it — run it alongside. | Never; recommend Syncthing |
| **Internet relay as default** | LAN-first is the premise. An opt-in relay through the owner's own VPS is designed for but not built in v1. | 🔭 v2, design in `03-transport/discovery-ladder.md` |
| **Multi-user / multi-household** | One owner, one fleet. Guest access with TTL covers the "friend's phone" case. | Never |
| **Play Store distribution** | Sideload + Shizuku is the chosen path. Play Store would force giving up accessibility/injection capabilities entirely. | Never for the full build; a crippled "lite" variant is conceivable but not planned |
| **End-to-end encrypted backup / sync of settings** | Config is plain TOML in a git repo the owner controls. That is the backup. | Never |
| **Windows ARM** | Not in fleet. Driver work would double. | 🔭 later |

---

## Explicitly deferred decisions

Decisions that must be made but not yet, with the trigger that forces them:

| Decision | Decide when | Default if not decided |
|---|---|---|
| Desktop UI framework (Compose Multiplatform vs WinUI 3 vs Avalonia) | Start of Phase 3 | Compose Multiplatform Desktop, for token/component reuse with Android |
| Whether to ship signed drivers or test-signed only | Start of Phase 5 | Test-signed, Secure Boot off, personal use only |
| Database for local state (SQLite vs flat files) | Start of Phase 1 | SQLite via SQLDelight — shared schema across platforms |
| Video codec for mirror (H.264 vs H.265 vs AV1) | Start of Phase 5 | H.264 baseline — widest hardware encoder support, lowest encode latency |

---

## The scope creep tripwires

If you find yourself about to do any of these, stop and re-read this file:

1. **"While I'm here I'll add a settings sync server."** No. Config is files.
2. **"The mirror would be better with audio."** Audio over the mirror is a different pipeline with different latency requirements. Separate plugin, separate phase.
3. **"Let's make the plugin SDK support JavaScript plugins too."** One language. Kotlin. A second runtime doubles the security surface and the debugging surface.
4. **"We should support pairing over the internet so I can use it from a café."** That is the relay, it is v2, and it changes the threat model.
5. **"The Island should also show my calendar / email / weather."** The Island shows device state. The moment it becomes a general dashboard, every design decision gets harder.

---

## Agent instructions

Before implementing anything, check this file. If the task you have been given includes something in the "Out of scope" table, **stop and report it** — do not implement it, and do not implement a partial version of it.

If a task seems to require an out-of-scope capability to work at all, that is a specification bug. Report it with the specific FR ID and the specific exclusion that conflicts.

**Do not** silently expand scope because something "would be easy to add while I'm in this file".
