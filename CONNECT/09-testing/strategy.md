# Testing Strategy

**Phase:** 0 onward — the harness is built before the features.

---

## The five layers

| Layer | Runs | Speed | Catches |
|---|---|---|---|
| **1. Unit** | Every commit, CI | ms | Logic errors |
| **2. Integration (loopback)** | Every commit, CI | seconds | Protocol errors, state machines |
| **3. Chaos (loopback + impairment)** | Every commit, CI | seconds | Resume, reconnect, failure handling |
| **4. Hardware** | Before each merge to main | minutes | Platform walls, real latency |
| **5. Soak** | Weekly and before a release | hours | Leaks, battery, OEM killing |

Layers 1–3 are the ones you can afford to run constantly, and `LoopbackTransport` is what makes layer 3 cheap. This is the payoff of the architecture decision in `02-architecture/message-envelope.md`: a feature whose failure modes can only be exercised with two physical devices and a router is a feature that gets tested twice and then never again.

---

## Layer 2 — Two daemons in one JVM

```kotlin
class TwoNodeTest {
    private lateinit var alice: Daemon
    private lateinit var bob: Daemon

    @BeforeEach fun setup() {
        val (aT, bT) = LoopbackTransport.pair()
        alice = Daemon(TestConfig("alice"), aT).also { it.start() }
        bob   = Daemon(TestConfig("bob"),   bT).also { it.start() }
        pairNodes(alice, bob)
    }

    @Test fun `file transfer completes and verifies`() = runTest {
        val src = tempFile(sizeMb = 50)
        val id = alice.files.send(src, to = bob.nodeId)
        bob.awaitTransfer(id, timeout = 30.seconds)
        assertEquals(blake3(src), blake3(bob.received(id)))
    }
}
```

Fast enough to run on every save. The entire protocol surface is exercised without a network.

---

## Layer 3 — Chaos

```kotlin
transport.impair(
    latencyMs   = 15,
    jitterMs    = 8,
    lossRate    = 0.02,
    reorderRate = 0.01,
    bandwidthBps = 50_000_000
)
```

### The standard chaos scenarios

Every feature with persistent state must pass all of these.

| Scenario | Injection | Must hold |
|---|---|---|
| `FLAKY_WIFI` | 5% loss, 30 ms jitter | Everything still works, latency degrades gracefully |
| `BRIEF_DROP` | Full disconnect 5 s | Auto-reconnect, transfers resume |
| `LONG_DROP` | Full disconnect 120 s | Reconnect on return, state intact |
| `SENDER_DEATH` | Kill the sender process mid-transfer | Resume on restart, hash matches |
| `RECEIVER_DEATH` | Kill the receiver process mid-transfer | Resume on restart, hash matches |
| `SLOW_LINK` | 1 Mbit/s | No timeout, progress continues |
| `ASYMMETRIC` | 100 down / 1 up | Clock sync reports a large error; no wrong answers |
| `REORDER` | 10% reordered | Realtime drops stale, bulk reassembles correctly |
| `CAP_REVOKED` | Revoke mid-operation | Clean stop, state preserved, clear message |
| `PRIVILEGE_LOST` | Kill Shizuku mid-operation | Cursor returns home, clean degradation |
| `DISK_FULL` | Fill the destination | Clean failure, no corruption, `.part` kept |
| `CLOCK_JUMP` | Move wall clock 1 h mid-session | Nothing breaks (we use monotonic time) |

Run these in CI. They take seconds on loopback, and they are the tests that find the bugs that would otherwise surface only at the worst moment.

---

## Layer 4 — Hardware matrix

| Pair | Tests | Frequency |
|---|---|---|
| PC ↔ Pixel 6a | Everything | Every merge |
| PC ↔ **Redmi Pad** | Background survival, battery, OEM killing | Every merge for anything touching background |
| PC ↔ Realme Narzo | Background survival | Weekly |
| Pixel ↔ Redmi | Phone-to-phone | Weekly |
| 3 devices + PC | Mesh, multi-peer | Before a release |
| Over USB | Latency and throughput baseline | Before a release |

### Conditions to vary
| Variable | Values |
|---|---|
| Band | 2.4 GHz, 5 GHz |
| Distance | Same room, through a wall |
| Screen | On, off |
| Power | Battery, charging |
| Other traffic | Idle network, and someone streaming video |

**Always record conditions with a result.** A latency figure without conditions is not a measurement.

---

## Layer 5 — Soak

| Test | Duration | Watching |
|---|---|---|
| Idle connected | 8 h overnight | Battery (NFR-8), memory, still connected |
| **Redmi Pad idle connected** | 8 h | Does it survive? The decisive test for Wall 6. |
| Continuous transfers | 4 h | Memory, handles, throughput stability |
| Mirror session | 2 h | Thermal, memory, no degradation |
| Camera as webcam | 2 h | Thermal (`hardware-bridge.md`), handle leaks |
| Repeated connect/disconnect | 1000 cycles | No leak, no state corruption |

---

## The one test that defines the product

From `03-transport/quic-streams-qos.md`:

> **Run a saturating file transfer while moving the cursor. Realtime p99 must stay within 1.6× of its idle p99.**

Run it at every layer: loopback (CI, every commit), hardware (every merge), and across all three device pairs before a release. If this regresses, stop and fix it before doing anything else. Everything else in the product is replaceable; this property is the reason it exists.

---

## What not to test

Discipline about this keeps the suite fast and trustworthy.

| Skip | Why |
|---|---|
| Third-party library internals | Trust QUIC, Noise, SQLDelight. Test your use of them. |
| Exhaustive UI pixel snapshots | Brittle, high-maintenance, low-value. A preview gallery and manual review is better here. |
| Every permutation of every setting | Test the defaults and the boundaries. |
| Getters and setters | |
| Things only reproducible on a device you do not own | Mark as untested, state it honestly, do not fake it. |

---

## Test data

| Need | Fixture |
|---|---|
| Large file | Generated, not committed. 10 GB of deterministic pseudo-random bytes from a seed. |
| Many files | 1000 generated files, varied sizes |
| Pathological names | `../../etc/passwd`, `CON.txt`, emoji, 250-char names, RTL text |
| Clipboard | Text, URL, 10 MB image, a sensitive-flagged item |
| Notifications | Captured and anonymised real-world samples |

**Never commit a large binary fixture.** Generate from a seed; it is reproducible and keeps the repo small.

---

## Reporting

Every performance result must state:

```
Test:        Cursor latency under bulk load
Date:        2026-12-04
Build:       a3f29e1
Devices:     ThinkPad X1 (Win 11) ↔ Pixel 6a (Android 16)
Network:     5 GHz, same room, RSSI -42 dBm
Conditions:  screen on, phone charging, 10 GB transfer running
Clock sync:  offset 412 µs, residual error ±1.8 ms
Samples:     18,420 over 60 s
Result:      p50 14 ms · p95 26 ms · p99 34 ms · max 112 ms
Baseline:    p99 22 ms idle → inflation 1.55× (target ≤1.6×) PASS
iperf3:      287 Mbit/s on the same link, measured immediately after
```

A result without this header is not a result. The habit is what lets you compare a measurement in month six against one from month one and know whether anything actually changed.

---

## Agent instructions

**Task:** build the test infrastructure — `LoopbackTransport` impairment, the twelve chaos scenarios as reusable fixtures, test-data generators, and the result-reporting format as a helper that produces the block above automatically.

**Acceptance criteria:**
- [ ] `TwoNodeTest` base class exists; a full file transfer test runs in under 10 s.
- [ ] All twelve chaos scenarios are implemented as named, reusable fixtures.
- [ ] Chaos tests run in CI in under 5 minutes total.
- [ ] Test-data generators produce the fixtures above from seeds; no binary fixture is committed.
- [ ] A reporting helper emits the full conditions header for any performance test.
- [ ] The hardware test matrix exists as a written manual checklist in the repo.

**Do not:**
- Commit large binary test files.
- Report a performance number without the conditions header.
- Mark a test as passing on hardware you did not run it on.
- Skip the Redmi Pad in the background-behaviour matrix.
