# Roadmap — Build Order

Six phases. Each ends with something that works, not with a layer that is waiting for the next layer.

> **The ordering principle:** build the thing that would invalidate everything else first. If QUIC cannot hit the latency targets on your actual router, that changes the entire project — so find out in week one, not month four. Then build in order of (daily value ÷ platform risk), so the thing you use most arrives soonest with the fewest unknowns.

---

## Phase 0 — Measure before building

**Goal: know whether the premise is achievable.**

| Build | Document |
|---|---|
| Gradle skeleton, module boundaries | `02-architecture/overview.md` |
| `Envelope`, CBOR, framing, `LoopbackTransport` | `02-architecture/message-envelope.md` |
| **Latency harness, HUD, record/replay** | `09-testing/latency-harness.md` |
| Clock sync | `03-transport/clock-sync.md` |
| **QUIC library spike and benchmark** | `02-architecture/adr/ADR-001` |
| Chaos fixtures, CI | `09-testing/strategy.md` |

**Exit criteria — all must be answered with numbers:**
- [ ] Two QUIC libraries benchmarked on PC↔Pixel and PC↔Redmi; one chosen with reasons
- [ ] 🔬 Measured idle RTT p99 on the real home network
- [ ] 🔬 Measured RTT p99 under a saturating transfer
- [ ] **A clear statement of whether NFR-1 and NFR-2 look achievable**
- [ ] QUIC CPU cost on Android measured

⚠️ **This is the phase where the project can legitimately change shape.** If the numbers are bad, adjust the targets or the design now, while nothing is built on top of them. Finishing Phase 0 with "it seems fine" instead of numbers defeats the point.

---

## Phase 1 — Files

**Goal: something genuinely useful every day.**

| Build | Document |
|---|---|
| Transport with QoS classes and the pacer | `03-transport/quic-streams-qos.md` |
| Pairing, SAS, identity, key storage | `03-transport/pairing-crypto.md` |
| Discovery (mDNS, cached, USB, manual) | `03-transport/discovery-ladder.md` |
| Capability model, grants, audit | `02-architecture/capability-model.md` |
| Plugin host | `02-architecture/plugin-sdk.md` |
| **File transfer with resume** | `04-features/file-transfer.md` |
| Android foreground service + OEM onboarding | `05-platform-android/foreground-service.md` |
| Android storage / SAF | `05-platform-android/kotlin-setup-and-storage.md` |
| Windows daemon + Send To | `06-platform-windows/daemon-and-shell.md` |
| Local API + CLI, basic | `04-features/local-api-cli.md` |

**Exit criteria:**
- [ ] `connect send bigfile.zip --to pixel` works end to end
- [ ] 10 GB transfer completes; resume proven by hash across kill/restart
- [ ] **Redmi Pad stays connected with the screen off for 2 h** after OEM onboarding
- [ ] Pairing requires SAS confirmation; the MITM test passes
- [ ] All twelve chaos scenarios pass

**At the end of Phase 1 you have a real tool you use daily.** Everything after this is addition, not foundation.

---

## Phase 2 — Input and clipboard

**Goal: the fleet starts feeling like one machine.**

| Build | Document |
|---|---|
| `PrivilegeProvider`, Shizuku | `05-platform-android/privilege-provider.md` |
| Windows injection and capture | `06-platform-windows/drivers/input-injection.md` |
| Edge crossing, layout model | `04-features/input-edge-crossing.md` |
| Clipboard, both modes | `04-features/clipboard.md` |
| Drag and drop | `04-features/file-transfer.md` §FR-6 |

**Exit criteria:**
- [ ] PC↔PC crossing works at `NONE` privilege
- [ ] PC→Android crossing works with Shizuku
- [ ] **NFR-1, NFR-2, NFR-3 measured on hardware and met, or the shortfall documented**
- [ ] The cursor-returns-on-failure test passes
- [ ] Clipboard works fully with Shizuku **uninstalled**
- [ ] Stuck-modifier test passes

---

## Phase 3 — The Island

**Goal: it stops being a CLI tool and becomes a product.**

| Build | Document |
|---|---|
| Design tokens and components | `07-design-system/visual-language-and-tokens.md` |
| Motion system | `07-design-system/motion-theory.md` |
| Island window, four states | `06-platform-windows/island-window.md` |
| Android UI | `05-platform-android/kotlin-setup-and-storage.md` |
| Notifications, media, calls | `04-features/notifications-media-calls.md` |
| Fleet dashboard, handoff | `04-features/fleet-handoff-rules.md` |
| Capability matrix UI | `02-architecture/capability-model.md` |

**Exit criteria:**
- [ ] Island: no chrome, no focus stealing, collapses to a stub with device dots
- [ ] Every animation interruptible; rapid expand/collapse is smooth
- [ ] Notification inline reply works
- [ ] Media control works in both directions
- [ ] Capability matrix is editable from the Island
- [ ] 60 fps on the Redmi Pad

---

## Phase 4 — The dev-nerd layer

**Goal: it becomes yours, and your agent can drive it.**

| Build | Document |
|---|---|
| Complete local API + OpenAPI | `04-features/local-api-cli.md` |
| Full CLI with `--json` and exit codes | same |
| Automation rules engine | `04-features/fleet-handoff-rules.md` |
| TOML config across the board | `02-architecture/overview.md` |
| Headless daemon mode | same |
| Wi-Fi Direct / BLE discovery | `03-transport/discovery-ladder.md` |

**Exit criteria:**
- [ ] Daemon runs headless with no UI installed
- [ ] Every UI action is reachable from the CLI
- [ ] An external script drives a full workflow via the API
- [ ] Rules engine fires on real events and cannot exceed granted capabilities
- [ ] All config is diffable TOML in a git repo

---

## Phase 5 — Hardware and mirror

**Goal: the remaining headline features.**

| Build | Document |
|---|---|
| Screen mirror | `04-features/screen-mirror.md` |
| Virtual camera (native) | `06-platform-windows/drivers/virtual-camera.md` |
| Camera, sensors, MIDI, serial | `04-features/hardware-bridge.md` |
| Mic (Android half + workaround) | `06-platform-windows/drivers/virtual-audio.md` |

**Exit criteria:**
- [ ] Mirror: single `createVirtualDisplay` per session, glass-to-glass measured
- [ ] Virtual camera appears in Zoom, OBS, Teams and Chrome
- [ ] GPS feeds a virtual COM port that Mission Planner parses
- [ ] MIDI via RTP-MIDI, latency measured and reported honestly
- [ ] **The CRSF safety block is tested and working**
- [ ] 2-hour camera soak: thermal mitigation fires, no leaks

---

## 🔭 v2 and beyond

| Item | Blocked on |
|---|---|
| Phone as a second display | Signed kernel driver (`drivers/virtual-display.md`) |
| System-wide virtual microphone | Signed kernel driver (`drivers/virtual-audio.md`) |
| PC audio → phone speaker | Same, plus latency |
| Relay via VPS | Design exists; threat model changes |
| macOS / Linux daemon | Near-free given Kotlin/JVM |
| USB/IP generic passthrough | |
| Dynamic third-party plugins | Needs a sandbox and a signing story |

---

## Risk register

| Risk | Impact | Mitigation | Found out by |
|---|---|---|---|
| QUIC cannot hit NFR-2 on real Wi-Fi | Project premise fails | Phase 0 spike; fallback to multi-TCP with manual pacing | **End of Phase 0** |
| OEM killing defeats background operation on Redmi/Narzo | Two of three devices unusable | OEM onboarding, watchdog, measured | End of Phase 1 |
| Shizuku reboot friction proves intolerable | Input and clipboard degrade daily | `NONE` path is fully functional; re-evaluate after a month of real use | During Phase 2 |
| Android restricts Shizuku's approach further | Input injection lost | `PrivilegeProvider` abstraction isolates the blast radius | Ongoing |
| QUIC CPU cost hurts battery | NFR-8 missed | Measured in Phase 0; ADR-001 has a revisit trigger | End of Phase 0 |
| Scope creep | Never ships | `01-vision/scope-in-out.md` and its tripwire list | Ongoing |

---

## Agent instructions

**Task:** none. This is the plan.

**Binding rules:**
1. Do not begin a phase until the previous phase's exit criteria are met **with evidence**.
2. Phase 0 must end with real numbers from real devices, never estimates.
3. If a Phase 0 measurement shows NFR-1 or NFR-2 is unachievable, **stop and report it to the owner** rather than continuing and hoping. That finding is the most valuable possible output of Phase 0.
4. Within a phase, implement one document at a time (`08-dev-process/environment-and-workflow.md`).
