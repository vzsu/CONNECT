# ADR-004 — TCP + UDP socket transport instead of QUIC; vendored noise-kotlin

**Status:** ✅ Accepted — **provisional**: it rests on simulated-link measurements only. The Phase 0 hardware
numbers that ADR-001's spike asks for have not been taken yet (see "Revisit if").
**Date:** 2026-12-07
**Supersedes:** ADR-001 (QUIC as the transport), in part — the traffic classes, priorities and pacer stay; the
wire mechanism changes.
**Satisfies:** NFR-1, NFR-2 (on the simulated link); NFR-7 only partially (see Consequences)

---

## Context

ADR-001 chose QUIC and made the choice conditional on a Phase 0 spike: two JVM/Android QUIC libraries, benchmarked on
PC ↔ Pixel 6a and PC ↔ Redmi Pad. It also named the fallback if QUIC failed that gate: "Option A with aggressive
manual pacing and `TCP_NODELAY`, accepting a worse NFR-2".

The first implementation was built without access to the reference hardware, so the spike could not be run as
written. The two candidates ADR-001 lists also carry costs that are visible without a benchmark:

- Netty's incubating QUIC codec wraps quiche through JNI: a native library per OS and per ABI, and the Android ABIs
  would be ours to build and ship.
- `kwik` is pure Java but brings its own TLS 1.3 stack. The pairing design (`03-transport/pairing-crypto.md`, option A)
  needs raw-public-key or pinned-certificate TLS keyed to the Noise identity, which is more of that stack to adapt.

Neither cost was measured. They were weighed against building ADR-001's named fallback, which needs nothing but the
JDK and runs identically in `core` on both sides (ADR-003).

`pairing-crypto.md` also assumed TLS would carry the session ("Noise keys feed the QUIC connection's crypto"). Without
QUIC there is no TLS layer, so Noise has to carry the session itself.

---

## Options considered

### Option A — QUIC as in ADR-001, after the spike

**For:** per-stream head-of-line isolation, RFC 9221 datagrams, connection migration (NFR-7), mature congestion
control.
**Against right now:** it cannot be chosen honestly until the spike runs on hardware; a native dependency per ABI;
TLS identity plumbing for the Noise keys.

### Option B — Separate TCP connections per class + UDP for realtime, Noise end to end ✅ CHOSEN

ADR-001's fallback, with the two weaknesses ADR-001 raised against plain TCP addressed directly:

| ADR-001 objection to TCP | What this implementation does |
|---|---|
| Head-of-line blocking between classes | CONTROL and BULK are **separate TCP connections**; no bulk byte can sit in front of a control message. |
| Bufferbloat is invisible once bytes are in the kernel | BULK uses a deliberately **small send buffer**, fed in slices by a LEDBAT-style delay-based **`BulkPacer`** (`core/.../transport/qos/Qos.kt`), so the queue lives in our process where it can be measured and drained. |
| Input over TCP retransmits stale positions | REALTIME goes over **UDP datagrams**, depth-1 newest-wins slot per type, never retransmitted, with the 50 ms staleness filter. If UDP is blocked, it falls back to the control stream, newest only. |
| Three handshakes, three reconnect state machines | One Noise handshake per link (XX on first pairing with a 6-digit SAS, IK on every reconnect); CONTROL, BULK and UDP keys are separated per channel and direction with HKDF. One link state machine owns all three. |
| No connection migration | **Not solved** — see Consequences. |

### Option C — Raw UDP with our own reliability

Rejected for ADR-001's reasons: writing congestion control and loss recovery ourselves.

---

## Decision

`NetTransport` (`core/src/main/kotlin/dev/connect/core/transport/net/NetTransport.kt`):

| Class | Mechanism | Priority |
|---|---|---|
| `REALTIME` | UDP datagram, `[recvTag:8][counter:8][ciphertext]`, newest wins | highest |
| `CONTROL` | TCP connection 1, `TCP_NODELAY`, encrypted records | high |
| `BULK` | TCP connection 2, small send buffer, paced by `BulkPacer` | lowest |

The `Transport` interface is unchanged, so QUIC can still replace this without touching plugin or session code.
`LoopbackTransport` models the same three classes for tests (per-class FIFO, shared bandwidth queue, jitter, loss,
reorder, outages).

**Cryptography:** Noise, vendored as `third-party/noise-kotlin` (MIT, from `nl.sanderdijkhuis:noise-kotlin:1.0.1`).
It is vendored rather than a Maven dependency because the published library only accepts a remote static key that is
already trusted, so it cannot run `XX` pairing, which learns the peer key during the handshake. There are five marked
patches (`CONNECT PATCH (n/5)`): a `trustAnyStaticKey` flag used only for `XX` pairing, and access to the
authenticated remote static key. No primitive, token sequence or key schedule was changed. The primitives (X25519,
ChaCha20-Poly1305, SHA-256) come from BouncyCastle.

---

## Evidence (simulated link only)

| Measurement | Result | Source |
|---|---|---|
| NFR-2: realtime p99 while bulk saturates the link | ≈ 10.7 ms (budget 40 ms) | `core` `QosTest` |
| Bulk throughput with the pacer vs unpaced | 63–73 % (spec expects 80–90 %) | `QosTest` |
| Pacer across seven link profiles (quiet to 1 Mbit/s congested) | utilisation 69–84 %, p95 queue 2.5–66 ms, all within the test's thresholds | `core` `PacerSimTest` |
| Reconnect after a 120 s outage | session back 42 ms after the link returns; the transfer resumes from held data | `ChaosTest` LONG_DROP, `-Dconnect.chaos.longDropMs=120000` |
| Chaos suite (reorder, loss, jitter, asymmetric, drop, clock jump, cap revoke, disk full, slow link) | 9/9 pass | `plugins/files` `ChaosTest` |

None of these numbers come from Wi-Fi or a phone.

---

## Consequences

**Accepted:**
- **NFR-7 is not free any more.** A phone changing networks breaks both TCP connections. Recovery is a fresh IK
  handshake (one round trip) plus receiver-authoritative file resume, which is reconnect rather than migration. An
  in-flight realtime gesture is lost across the change.
- **Bulk throughput is below the spec's 80–90 % target** on the simulated link. The pacer trades throughput for the
  realtime budget. Revisit on hardware before tuning further.
- **Kernel TCP congestion control sits under our pacer.** On a lossy link, TCP's own backoff and our delay-based
  pacer interact. The chaos suite covers 8 % loss with ±60 ms jitter; real Wi-Fi may differ.
- **No `qlog`.** Protocol debugging uses Wireshark's TCP/UDP dissectors on ciphertext plus the daemon's own link
  stats (`transport.stats()`: pacer rate, headroom, RTT, baseline, jitter).
- **We own a fork** of noise-kotlin (five small patches) and must follow upstream for fixes.

**Gained:**
- No native dependency on any platform; `core` is the same bytes on Windows and Android (ADR-003).
- Kernel TCP's CPU cost per byte, not a userspace stack's. This was ADR-001's main measured risk on the Narzo.
- The pacer and the scheduler are ours and fully testable on `LoopbackTransport`.

---

## Revisit if

- On real hardware, NFR-1 (≤ 25 ms p99 idle) or NFR-2 (≤ 40 ms p99 under bulk) misses on PC ↔ Pixel 6a or
  PC ↔ Redmi Pad, **or**
- network changes (Wi-Fi ↔ hotspot) prove frequent enough that reconnect instead of migration is user-visible, **or**
- bulk throughput on hardware stays under 60 % of an `iperf3` baseline.

In any of these cases, run ADR-001's spike as written and compare QUIC against this transport's measured numbers. The
`Transport` interface keeps the swap local to `core/transport`.
