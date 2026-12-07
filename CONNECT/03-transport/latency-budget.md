# Latency Budget

NFR-1 says 🔬 ≤25 ms p99 for input. This document breaks that number into pieces so that when you miss it, you know which piece to attack. A single end-to-end number tells you that you failed, not why.

> **Junior note:** "low latency" is not a coding style, it is an accounting exercise. You list every stage a byte passes through, assign each a budget, measure each separately, and attack whichever one is over. Teams that skip the accounting optimise the stage that is easiest to optimise rather than the one that is slow.

---

## The chain for one cursor movement

PC mouse moves → phone's screen updates.

| # | Stage | Budget | Where it actually goes | How to measure |
|---|---|---|---|---|
| 1 | OS delivers mouse event to our hook | 1 ms | Windows raw input / low-level hook | Timestamp on hook entry vs the event's own `dwTime` |
| 2 | Build + serialize envelope | 0.2 ms | CBOR encode of ~30 bytes | JMH microbenchmark |
| 3 | Capability check + dispatch | 0.1 ms | In-memory map lookups | Same |
| 4 | QUIC datagram encrypt + send syscall | 0.5 ms | AEAD + `sendto` | Transport instrumentation |
| 5 | **Wire time** | **2–15 ms** 🔬 | **Wi-Fi. The dominant and least controllable term.** | ICMP/`iperf3` baseline for the link |
| 6 | Receive, decrypt, parse | 0.5 ms | | |
| 7 | Staleness/sequence filter + cap check | 0.1 ms | | |
| 8 | Privilege provider injects event | 1–3 ms 🔬 | Binder round-trip to shell-UID process | Instrument both sides of the Binder call |
| 9 | Android compositor shows the new cursor | 8–16 ms | One or two display frames at 60–120 Hz | Unavoidable; it's the refresh rate |
| | **Total** | **🔬 ~13–36 ms** | | |

**Read the table honestly:** stages 5 and 9 together are 10–31 ms of the budget, and we control neither. Our own code is about 2.4 ms. That is the actual situation and it has three consequences:

1. **Optimising our code below ~2 ms is pointless.** Chasing microseconds in the serializer while a Wi-Fi hop costs 8 ms is misdirected effort.
2. **The network is the product.** Most of the engineering value is in not making stage 5 worse — which is exactly what bufferbloat does, and exactly what the QoS design prevents.
3. **The p99, not the p50, is the user experience.** A p50 of 12 ms with a p99 of 180 ms *feels* broken, because the 1-in-100 stutter is what people notice. Optimise the tail.

---

## Where the tail comes from

The p50 is easy. These five things create the p99 and each has a specific countermeasure.

| Tail source | Typical cost | Countermeasure |
|---|---|---|
| **Bufferbloat from bulk traffic** | 50–500 ms | Separate QUIC streams, datagrams for input, bulk rate-capped below link capacity, small send buffers. `quic-streams-qos.md`. |
| **Wi-Fi retries and rate adaptation** | 10–100 ms, bursty | Mostly unavoidable. Prefer 5 GHz, hold `WIFI_MODE_FULL_LOW_LATENCY`, surface link quality in the HUD so the user knows it's the network. |
| **Android power management** | 50–200 ms | `WifiLock`, foreground service, battery-optimisation exemption. Without these the radio enters a doze state between packets. |
| **JVM GC pause** | 1–50 ms | ZGC, zero allocation on the hot path (ADR-003). Measure pauses in the harness; a pause visible in the p99 is a defect. |
| **Lock contention between hot path and bulk** | 1–20 ms | The realtime dispatcher is single-threaded and shares no lock with bulk code. Enforce by review. |

> **The 1500-byte rule.** Keep every realtime envelope under the path MTU (~1400 bytes safe) so it is one datagram. The instant a realtime message fragments, its loss probability multiplies and its latency becomes the max of several packets instead of one. Cursor and key events are ~30 bytes; this only becomes a trap if someone adds a field carelessly. Enforce with an assertion in debug builds.

---

## Budgets for the other paths

| Path | Target | Dominant term | Notes |
|---|---|---|---|
| Edge crossing (NFR-3) | 🔬 ≤50 ms | Same chain plus a `CONTROL` round-trip to hand over focus | Hide the remainder with animation — see below |
| Clipboard sync | ≤200 ms | Round-trip + possible permission prompt | Not perceptually critical |
| Screen mirror glass-to-glass (NFR-4) | 🔬 ≤120 ms | Encode (10–25 ms) + wire + decode (5–15 ms) + two compositors | Request a keyframe on connect; never wait for the natural GOP |
| File transfer first byte | ≤500 ms | Handshake + accept prompt | |
| Notification appears on PC | ≤300 ms | | |

### The animation trick for edge crossing

Even at 50 ms, a cursor that vanishes and reappears feels broken. The fix is perceptual, not technical: **start the departure animation on the source device the instant the edge is touched**, before the handover is confirmed. The user watches a 60–80 ms animated transition that is doing real work in parallel. This is directly out of Apple's "Designing Fluid Interfaces" thinking — see `07-design-system/motion-theory.md`.

⚠️ Handle the failure case: if handover is not confirmed within 150 ms, animate the cursor back and show a brief "device unreachable" indicator. Never leave the user with no cursor anywhere. This is the single worst bug this feature can have.

---

## Measurement protocol

Numbers are only meaningful with a stated method. All CONNECT latency figures must be produced this way.

1. **Clock-sync first.** Without `clock-sync.md` running, one-way latency measurement is meaningless. Report the sync's own residual error alongside any figure.
2. **Report p50 / p95 / p99 / max, never a mean.** A mean hides exactly the tail that matters.
3. **Minimum 10 000 samples** over at least 60 s.
4. **State the conditions** every time: device pair, 2.4 or 5 GHz, RSSI, other traffic present, screen on/off, battery or mains.
5. **Always measure the idle case and the saturated case** (NFR-1 and NFR-2). An idle-only number is marketing.
6. **Baseline against `iperf3` and ICMP** on the same link at the same moment, so you can separate "our code is slow" from "this Wi-Fi is slow".

---

## What to do when you miss the target

In this order, stopping when fixed:

1. Check the baseline. If ICMP RTT on this link is already 30 ms, the target is unreachable here and the honest action is to record the link quality, not to optimise code.
2. Check for bufferbloat: measure again with no bulk traffic. Large gap → the QoS scheduler is the problem.
3. Check for GC pauses in the JVM log.
4. Check Android power state: screen off, Wi-Fi lock held?
5. Only now profile your own code.

---

## Agent instructions

**Task:** implement `LatencyProbe` in `core` and wire it into the HUD described in `09-testing/latency-harness.md`.

**Acceptance criteria:**
- [ ] A probe envelope (`clock.probe`) traverses the full stack and records a timestamp at each of stages 2, 3, 4, 6, 7, 8 above.
- [ ] Per-stage p50/p95/p99/max are exposed as a `TransportStats` snapshot and over the local API.
- [ ] A test asserts that a realtime envelope never exceeds 1400 bytes serialized; it fails the build if it does.
- [ ] GC pause durations are captured (via `GarbageCollectorMXBean` notifications) and correlated with latency spikes in the output.
- [ ] A CLI command `connect latency --peer <id> --duration 60s` prints the full per-stage table plus the conditions (link, RSSI, screen state) it ran under.
- [ ] The report includes an `iperf3`-equivalent baseline run immediately before or after, on the same link.

**Do not:**
- Report a mean.
- Report any figure without the conditions.
- Add logging to the realtime path to measure it — use pre-allocated ring buffers of timestamps and aggregate off the hot path. Measuring a thing must not change it.
