# Prior Art — What to Read Before Writing Code

Every problem in CONNECT has been solved before, usually badly in at least one dimension. Reading these first is not optional; it is the cheapest week of engineering in the project.

> **Why this matters to a junior engineer:** the instinct is to start from a blank file because reading someone else's codebase is slow and unglamorous. But protocols like this fail on edge cases that take months to discover by yourself — NAT on a guest network, a phone that changes IP mid-transfer, a router that drops multicast when the screen sleeps. Mature projects have already paid for those lessons. Read the lesson, don't re-buy it.

---

## The six projects that matter

### 1. KDE Connect — the closest overall analogue

- **What it is:** cross-device integration (clipboard, notifications, file send, remote input, media control) between Linux/Windows/macOS and Android.
- **Read for:** the **plugin architecture** and the **capability negotiation handshake**. Each plugin declares which packet types it sends and which it receives; on connection, both ends exchange these lists and only enable mutually supported plugins. This is almost exactly what `02-architecture/message-envelope.md` specifies, and KDE Connect arrived at it the hard way.
- **Also read for:** their device pairing flow, and their long-standing documentation of the Android clipboard limitation (Wall 1).
- **Where it's weaker than our target:** transport is TLS-over-TCP with JSON packets. No QoS classes, no datagram path for input, no resumable transfer. Our latency requirement is stricter than theirs.
- **Licence caution:** GPL. Read it for design, do not copy code into a differently-licensed project.

### 2. scrcpy (Romain Vimont / rom1v, Genymobile) — the mirroring and injection reference

- **What it is:** display and control an Android device from a desktop, over USB or TCP/IP, with no app installed on the phone.
- **Read for:** **how to inject input without an accessibility service.** scrcpy pushes a server JAR to the device and runs it with `app_process` under the shell UID, which can call hidden system APIs for input injection and display capture. This is the same privilege model Shizuku provides, and it is the single most important technique to understand for FR-8.2.
- **Also read for:** their low-latency video pipeline — hardware H.264 encode on device, decode with FFmpeg on desktop, and their explicit handling of the first-frame and keyframe-request cases.
- **Latency claim:** the project's own README states roughly 35–70 ms. 🔬 Treat as the author's measurement on their hardware, not a guarantee for ours.
- **Where it's weaker:** single-purpose. No file transfer, no clipboard history, no multi-device.

### 3. Deskflow (formerly Barrier, formerly Synergy) — cursor edge crossing

- **What it is:** share one keyboard and mouse between multiple computers; move the cursor off a screen edge and it appears on the next machine.
- **Read for:** the **screen-layout model** (how machines are arranged relative to each other and how an edge maps to a neighbour), **cursor warping and the jump-back problem**, and **clipboard-follows-cursor**.
- **Related forks:** Input Leap is another active fork of Barrier. Mouse Without Borders (Truong Do, Microsoft Garage) solves the same problem Windows-only and is worth looking at for its drag-and-drop-across-screens behaviour, which is close to FR-6.
- **Where it's weaker:** desktop-only, no mobile, no mobile touch reconciliation.

### 4. Syncthing — resumable, verified, trustless file movement

- **What it is:** continuous peer-to-peer file synchronisation with no server.
- **Read for:** the **Block Exchange Protocol**. Files are split into blocks, each hashed; a peer announces the blocks it has, and only missing blocks are transferred. This is the mechanism behind FR-5.3 (resume) and the dedup design in `04-features/file-transfer.md`.
- **Also read for:** their **device discovery** design (local multicast + optional global discovery), and their use of the **Noise-like** TLS setup with device IDs derived from public keys.
- **Where it differs from our need:** Syncthing uses fixed-size blocks sized by file size. We specify content-defined chunking (FastCDC) instead, which handles insertions better — see `04-features/file-transfer.md` for the trade-off discussion.
- **Explicit recommendation:** do **not** rebuild continuous folder sync. Run Syncthing alongside CONNECT for that job. See `01-vision/scope-in-out.md`.

### 5. LocalSend — the simple, correct LAN transfer UX

- **What it is:** AirDrop-style local file sending across all platforms.
- **Read for:** the **protocol document**. It is short, readable, and shows a minimal viable LAN transfer protocol: mDNS announce, HTTPS with self-signed certs, a prepare-upload handshake, then chunked PUT.
- **Also read for:** the device-picker UX, which is close to what FR-5.4 describes.
- **Where it's weaker:** no resume across restarts, no QoS, no capability model. Built in Flutter (which we are not using), but the *protocol* is language-agnostic and that's what you're reading it for.

### 6. tus — the resumable upload protocol

- **What it is:** an open protocol for resumable file uploads over HTTP.
- **Read for:** the **offset negotiation pattern**. The receiver is the authority on how much it has; the sender asks "where are you?" and continues from there. This inverts the naive design where the sender tracks progress, and it is the correct inversion — the receiver is the only party that actually knows what hit the disk.
- **Apply to:** FR-5.3. Even though we are not using HTTP, the state-machine logic is directly transferable.

---

## Secondary references, for specific sub-problems

| Problem | Reference | What to take |
|---|---|---|
| Transport | **QUIC (RFC 9000)** and an implementation such as `quic-go`, `quinn`, or `kwik`/Netty's QUIC for JVM | Stream multiplexing, connection migration via connection IDs, unreliable datagram extension (RFC 9221) |
| Pairing crypto | **Noise Protocol Framework** (Trevor Perrin) | The `IK`/`XX` handshake patterns. WireGuard and Syncthing both build on this. Don't invent a handshake. |
| Discovery | **mDNS / DNS-SD (RFC 6762, 6763)**, originally driven by Stuart Cheshire at Apple | Service type naming, TTL behaviour, conflict resolution |
| Chunking | **FastCDC** — Wen Xia et al., USENIX ATC 2016 | Content-defined chunk boundaries, fast rolling hash |
| Hashing | **BLAKE3** | Fast, parallelisable, tree-structured — lets you verify partial files |
| MIDI over network | **RTP-MIDI, RFC 6295** | A real standard, interoperable with Apple's network MIDI. Don't invent a MIDI wire format. |
| Virtual camera on Windows | **`MFCreateVirtualCamera`** docs; OBS Virtual Camera source | User-mode virtual camera registration |
| Virtual gamepad | **ViGEmBus** | Already-signed kernel driver you can ship against |
| Motion design | **"Designing Fluid Interfaces," WWDC 2018** — Chan Karunamuni, Marcos Alonso, Apple | Interruptible animations, spring physics, velocity handoff. See `07-design-system/motion-theory.md` |
| Visual language | **Nothing OS** design system — dot-matrix grid, Ndot typeface, monochrome with a single red accent | See `07-design-system/visual-language-and-tokens.md` |
| Desktop notch UI | macOS projects **NotchNook** and the open-source **Boring Notch** | Behavioural reference for an always-present top-centre island. Windows has no notch, so this is behaviour inspiration only. |

---

## What we are doing that none of them do

Worth being explicit, because it is where the real engineering is:

1. **Unified QoS across feature classes.** KDE Connect, LocalSend and Syncthing each do one traffic type. Deskflow does input only. Nobody in this list runs latency-critical input and bulk transfer over one negotiated link with priority classes. That is the differentiating piece and also the riskiest.
2. **A capability matrix as a first-class admin surface.** The others have pairing (binary trust) or per-plugin toggles. A signed, expiring, per-device capability grant with an audit log is a step beyond.
3. **A scriptable local API over everything.** None of the above are designed to be driven by an external agent. FR-10.2/10.3 is a genuine addition.

---

## Agent instructions

Before implementing a document in `03-transport/` or `04-features/`, you may fetch and read the corresponding reference above for design guidance.

**Rules:**
1. **Do not copy source code** from any GPL-licensed project (KDE Connect, scrcpy, Deskflow, Syncthing are all copyleft). Read for design, implement independently.
2. When a reference solves a problem differently from this specification, **report the discrepancy** rather than silently following the reference. The spec may be wrong, or it may be deliberately different — the owner decides.
3. Cite the specific reference in a code comment when you implement a non-obvious technique learned from it.
