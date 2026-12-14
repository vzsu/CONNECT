# Phase 0 results — measured on hardware

Run: 2026-12-08, build `3c98f7e` (debug APK), PC ↔ Redmi Pad SE only. The Pixel 6a has not been run yet, so
nothing below covers it (`09-testing/device-matrix.md`: a result covers only the device it ran on).
Raw run sheet: `docs/test-results/2026-12-08-hardware.md`.

## Setup

| | |
|---|---|
| PC | Ryzen 3 7320U, Windows 11 Home 10.0.26300, MediaTek Wi-Fi 6E MT7902, 5 GHz ch 44, 802.11ax, 432/216 Mbit/s |
| Tablet | Redmi Pad SE (23073RPBFG), Android 15 / HyperOS 2.0, **2.4 GHz** (2412 MHz) 802.11n, RSSI −55 dBm, link 72–96 Mbit/s, on AC power |
| Transport | TCP + UDP + Noise (ADR-004). No QUIC library was benchmarked (see below). |
| Tool | `connect latency --peer "Redmi Pad SE" --count N`: CONTROL-class envelope round trip through both daemons, clock-synced |

## Exit criteria

| Criterion | Answer |
|---|---|
| Two QUIC libraries benchmarked on PC↔Pixel and PC↔Redmi; one chosen | **Not done, and not doable as written.** ADR-004 replaced QUIC with TCP+UDP before the spike was run. The numbers below are for that transport; they are what ADR-004's "Revisit if" asks for. |
| Idle RTT p99 on the real home network | **125.4 ms** application round trip (500 samples, 0 lost; p50 30.6, p95 88.6, max 163.1). Transport probe RTT 6.7 ms. Other idle runs: 184.8 ms p99 (200 samples, screen on, first run after pairing), 87.7 ms p99 (50 samples, forced Doze). |
| RTT p99 under a saturating transfer | **63.6 ms** application round trip (200 samples, 0 lost; p50 37.7, p95 57.0, max 95.8) while a 500 MB PC→tablet transfer ran at 6.8 MB/s. Transport probe RTT 8.5 ms. |
| Do NFR-1 / NFR-2 look achievable? | See below. **NFR-2 looks achievable; NFR-1 is not met on this network today, for reasons that are mostly identifiable.** |
| QUIC/transport CPU cost on Android | **Not measured.** |

## NFR-1 / NFR-2 statement

NFR-1 is ≤ 25 ms p99 one-way for a cursor event, idle network; NFR-2 is ≤ 40 ms p99 and ≤ 1.6× idle, under a
saturating transfer. `connect latency` measures a CONTROL round trip, not cursor-to-injection (that harness is Phase 2),
so the figures below halve the round trip as an estimate.

- **Under load, est. one-way p99 ≈ 32 ms**: inside NFR-2's 40 ms. The pacer kept realtime traffic flowing; nothing was lost.
- **Idle, est. one-way p99 ≈ 63 ms**: about 2.5× over NFR-1. Idle is *worse* than loaded, which is the opposite of
  queueing. It points at the tablet radio's power save: on a quiet link the 2.4 GHz client sleeps between beacons, and
  a single probe every few ms is not enough traffic to keep it awake. A live cursor stream is continuous traffic, so the
  real NFR-1 figure is likely closer to the loaded number. That is a hypothesis until the Phase 2 input harness measures it.
- **The application path adds ~24 ms at p50** over the transport (30.6 ms vs 6.7 ms probe RTT). The network is not
  the main cost. Unexplained so far. Suspects: the debug (non-R8, debuggable) APK, and Android-side dispatch
  scheduling. A release build is needed to tell them apart.
- The tablet is on 2.4 GHz 802.11n. Throughput tops out at 4.3–6.8 MB/s (34–54 Mbit/s) against a 72–96 Mbit/s
  link. This is the network, not CONNECT. A 5 GHz run is needed before the targets are judged.

**Verdict:** the premise is not falsified. NFR-2 is met on this link. NFR-1 needs three measurements before
the design or the target changes: a release build, a 5 GHz run, and a continuous-stream measurement. None of these
needs a design change yet.

## Still missing for Phase 0

- Pixel 6a runs (all rows).
- Android CPU cost of the transport during a bulk transfer.
- Release-build latency.
- 5 GHz latency on the tablet.
