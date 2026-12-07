# ADR-001 — QUIC as the transport

**Status:** ✅ Accepted
**Date:** 2026-11-28
**Satisfies:** NFR-1, NFR-2, NFR-5, NFR-7

---

## What an ADR is

An Architecture Decision Record captures *one* decision: the context, the options, the choice, and the consequences you are accepting. It exists so that in six months, when the choice looks wrong, you can see whether the reasoning was wrong or whether the circumstances changed. Those need different fixes.

Rules: one decision per file, never edit an accepted ADR (write a new one that supersedes it), always list the option you rejected and why.

---

## Context

CONNECT must carry three traffic types over one LAN link between a PC and Android devices:

1. Input events — tiny, 100–1000/sec, latency-critical, worthless if late (NFR-1: 🔬 ≤25 ms p99)
2. Control messages — small, infrequent, must arrive
3. Bulk data — files and video, want maximum throughput

Hard constraint: bulk traffic must not degrade input latency beyond 1.6× (NFR-2). Also needed: survive the phone changing networks mid-session (NFR-7).

---

## Options considered

### Option A — Multiple TCP connections, one per class

**How:** three TCP sockets, prioritise in userspace.

**Against:**
- **Head-of-line blocking.** One lost segment on the bulk socket stalls everything behind it on that socket — acceptable — but the kernel scheduling between the three sockets is not under our control, and a full bulk send buffer still delays the OS from servicing other sockets under load.
- **Bufferbloat is invisible to us.** Once bytes are in the kernel socket buffer we cannot reprioritise or drop them. By the time we notice latency, 200 ms of file data is already queued.
- **Input over TCP is semantically wrong.** TCP retransmits a lost cursor position. Nobody wants a cursor position from 80 ms ago. Retransmission here actively harms the user.
- Three connections mean three handshakes, three TLS sessions, three reconnect state machines.
- **No connection migration.** Phone changes IP → all three die.

### Option B — Raw UDP, custom reliability

**How:** build our own protocol on UDP.

**Against:**
- You are writing congestion control, loss recovery, flow control, path MTU discovery and crypto. Each is a multi-month subject with decades of subtle failure modes. This is how projects die.
- 🔬 Our own congestion control would be worse than a mature one in every scenario we have not personally tested, which is most of them.

**For:** total control, lowest theoretical overhead. Not worth it.

### Option C — QUIC ✅ CHOSEN

**How:** one QUIC connection; streams per class; the datagram extension (RFC 9221) for input.

**For:**
- **Per-stream head-of-line blocking.** A lost bulk packet does not stall the control stream. This is QUIC's headline property and it is exactly our problem.
- **Unreliable datagrams** (RFC 9221) give us a correct channel for input: no retransmit, no ordering, newest wins.
- **Connection migration.** A QUIC connection is identified by a connection ID, not an IP/port 4-tuple. The phone moving from Wi-Fi to hotspot keeps the session alive. This delivers most of NFR-7 and a good part of FR-5.3 essentially free.
- **TLS 1.3 built in.** No separate crypto layer to get wrong. Handshake is 1-RTT, 0-RTT on resume.
- **Stream priorities** are part of the protocol; the implementation's scheduler does the work.
- Mature, standardised (RFC 9000), implementations exist on JVM and Android.

**Against (accepted costs):**
- Larger dependency than a TCP socket.
- Userspace implementation means higher CPU per byte than kernel TCP. 🔬 Must be measured on the Pixel 6a; if CPU cost is prohibitive on mobile this decision needs revisiting (see "Revisit if" below).
- Some consumer routers and corporate networks throttle or block UDP. Mitigated by the fallback ladder in `discovery-ladder.md`.
- Fewer engineers understand it; debugging requires `qlog`/Wireshark QUIC dissection rather than familiar `tcpdump` reading.

### Option D — WebRTC data channels

**For:** solves NAT traversal, has SCTP-over-DTLS with both reliable and unreliable modes, battle-tested.

**Against:**
- Enormous dependency (the full WebRTC stack) for the 5% of it we need.
- Designed around signalling servers and ICE; we are LAN-first and don't want that machinery.
- Harder to get fine-grained control over the scheduler.
- Would be the right answer if internet traversal were the primary case. It is not.

---

## Decision

**QUIC**, one connection per peer, with:

| Class | QUIC mechanism | Priority |
|---|---|---|
| `REALTIME` | Datagram frames (RFC 9221) | highest |
| `CONTROL` | One bidirectional stream, long-lived | high |
| `BULK` | One stream per transfer, application-rate-capped | lowest |

Noise-derived keys feed the TLS layer; see ADR-002.

**Implementation:** 🔬 to be chosen in Phase 0 after benchmarking on real devices. Candidates on JVM/Android include Netty's incubating QUIC codec (over Quiche) and `kwik`. The `Transport` interface in `core` means the choice is swappable; **no plugin or session code may reference the QUIC library directly.**

---

## Consequences

**Accepted:**
- We depend on a QUIC library's quality and maintenance.
- CPU per byte is higher than TCP. Must measure on the weakest device (Narzo) not the strongest.
- Debugging needs new tooling. Budget time for it; enable `qlog` output behind a flag from day one.
- UDP-hostile networks degrade us to the fallback ladder.

**Gained:**
- NFR-2 becomes achievable rather than a hope.
- NFR-7 is largely free.
- One connection, one handshake, one reconnect state machine.
- Encryption is not a separate project.

---

## Revisit if

- Measured QUIC CPU cost on the Pixel 6a exceeds ~15% of one core at target bulk throughput, **or**
- measured idle battery cost (NFR-8) exceeds 2%/8h and profiling attributes it to the transport, **or**
- the chosen library proves unmaintained.

In any of those cases, write ADR-00N superseding this one. The likely fallback is Option A with aggressive manual pacing and `TCP_NODELAY`, accepting a worse NFR-2.

---

## Agent instructions

**Task:** Phase 0 spike. Do not build the production transport yet.

1. Implement `Transport` over two candidate QUIC libraries behind the same interface.
2. Benchmark each on the reference fleet: PC↔Pixel 6a, PC↔Redmi Pad.
3. Measure and report, per library:
   - Handshake time, cold and 0-RTT resume
   - Datagram RTT p50/p99, idle network
   - Datagram RTT p50/p99 **with a bulk stream saturating the link**
   - Bulk throughput vs an `iperf3` baseline on the same link
   - CPU% on the Android device during sustained bulk transfer
   - Behaviour when the phone switches Wi-Fi networks mid-connection

**Acceptance criteria:**
- [ ] A written comparison table with real measured numbers, one row per library.
- [ ] A recommendation with reasoning.
- [ ] `qlog` capture enabled and one sample capture attached.
- [ ] Explicit statement of whether NFR-1 and NFR-2 appear achievable. **If they do not, say so loudly** — that changes the whole project, and finding out in Phase 0 is the entire reason this spike exists.

**Do not:** pick a library on GitHub stars, skip the Redmi Pad, or benchmark only on an idle network.
