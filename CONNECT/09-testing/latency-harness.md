# Latency Harness and the HUD

**Phase:** 0 — **build this before any feature.**
**Supports:** every NFR, and `03-transport/latency-budget.md`

---

## Why this comes first

You cannot hit a latency target you cannot see. Teams that build the measurement tool at the end spend the whole project guessing, then discover in month five that a design decision from month one made the target unreachable.

Concretely, building this in Phase 0 means:
- ADR-001's QUIC library choice is made on measured data instead of a preference.
- Every subsequent change can be checked for regression in seconds.
- When something feels slow, you find out which stage is slow in one command.

**It is also the most satisfying thing to build first.** A live number on screen that responds to what you do makes the rest of the project feel real.

---

## The HUD

An always-on debug overlay, toggled with a hotkey, showing live numbers:

```
┌─ CONNECT HUD ──────────────────────────────┐
│ PEER   pixel-9b1c        5GHz  -42dBm      │
│                                            │
│ RTT    p50 11.2  p95 19.8  p99 28.4  ms    │
│ CLOCK  offset +412µs   err ±1.8ms          │
│ LOSS   0.4%          REORDER 0.1%          │
│                                            │
│ STAGE                p50     p99           │
│  serialize           0.18    0.41  ms      │
│  dispatch            0.07    0.15  ms      │
│  encrypt+send        0.44    1.10  ms      │
│  wire                9.1    24.2   ms  ←   │
│  parse               0.31    0.80  ms      │
│  inject              2.2     6.4   ms      │
│                                            │
│ BULK   184 Mbit/s   pacer headroom 22%     │
│ GC     3 pauses/min   max 0.4 ms           │
│ RT-SLOT drops 142/s (stale)                │
└────────────────────────────────────────────┘
```

The `←` marks the current bottleneck stage automatically. That one arrow is most of the value — it tells you where to look without reading the table.

**Implementation rules:**
- Pre-allocated ring buffers of timestamps on the hot path. **No logging, no allocation, no locks** in the measured code (`03-transport/latency-budget.md`).
- Aggregation happens off the hot path, once a second.
- The HUD itself must not perturb what it measures — verify by comparing results with the HUD on and off.

---

## The probe

```kotlin
// clock.probe traverses the full stack and is stamped at each boundary.
@Serializable
data class ProbeBody(
    val sentAt: Long,
    val stamps: MutableList<StageStamp> = mutableListOf()
)
```

Probes run continuously at a low rate (5/s) in the background whenever a session is up, so there is always recent data, plus a burst mode for deliberate measurement runs.

---

## The CLI command

```bash
connect latency --peer pixel --duration 60s --load bulk
```

Runs a measurement and emits the full conditions header from `09-testing/strategy.md`, automatically populated: device names, OS versions, band, RSSI, screen state, charging state, clock-sync error, sample count, per-stage percentiles, and an `iperf3` baseline run immediately afterwards.

`--load bulk` starts a saturating transfer during the run, which is how NFR-2 gets measured. Default is idle, so you always get both numbers.

---

## GC correlation

```kotlin
// Subscribe to GC notifications and correlate pauses with latency spikes.
ManagementFactory.getGarbageCollectorMXBeans().forEach { bean ->
    (bean as NotificationEmitter).addNotificationListener({ n, _ ->
        val info = GarbageCollectionNotificationInfo.from(n as CompositeData)
        gcLog.record(info.gcInfo.startTime, info.gcInfo.duration)
    }, null, null)
}
```

When a p99 spike appears, the harness reports whether a GC pause overlapped it. With ZGC configured (ADR-003) pauses should be sub-millisecond; **a GC pause visible in the p99 is a defect to fix, not noise to accept.**

---

## The protocol replay log

A second tool, equally valuable, and cheap once the envelope exists.

```
connect record --out session.clog     # capture every envelope + timing
connect replay session.clog           # feed it back into a daemon
```

- Length-prefixed envelopes plus wall-clock deltas.
- Replay reproduces a bug **without the devices present** — which is the difference between a bug you can fix on a train and one that needs both phones, the right Wi-Fi and the right moment.
- The same format is a fuzzing corpus: mutate a recording, replay it, confirm the daemon does not crash.

⚠️ Recordings contain real user data — clipboard contents, file names, notification text. Store them outside the repo, and make `connect record` print a one-line warning saying so.

---

## Regression tracking

Append every CI run's loopback latency numbers to a CSV in the repo and plot them. Then a change that adds 3 ms is visible on the day it lands, rather than being discovered as "it feels slower than it used to" three months later.

```
date,commit,test,p50,p95,p99,max,conditions
2026-12-04,a3f29e1,cursor_idle_loopback,2.1,3.4,5.2,11.0,loopback-15ms-8jitter
2026-12-04,a3f29e1,cursor_bulk_loopback,2.8,4.9,7.8,22.0,loopback-15ms-8jitter-bulk
```

Loopback numbers are not real-world numbers, but they are **comparable to each other**, which is exactly what regression detection needs.

---

## Testing the harness itself

| Test | Pass condition |
|---|---|
| Known injected latency | Harness reports it within 5% |
| Known injected jitter | Reported distribution matches |
| Observer effect | Results with HUD on and off differ by < 5% |
| Stage stamps sum | Sum of stages ≈ end-to-end, within clock error |
| GC correlation | An induced GC pause appears in the report |
| Replay fidelity | A replayed session produces identical plugin state |
| No hot-path allocation | Allocation profiler shows zero in the measured path over 60 s |

The "known injected latency" test matters: a measurement tool that is itself wrong is worse than no tool, because you will trust it.

---

## Agent instructions

**Task:** build the latency harness, the HUD, `connect latency`, GC correlation, and the record/replay tooling. **This is the first thing built in Phase 0, before the transport is finalised.**

**Acceptance criteria:**
- [ ] All seven harness self-tests pass.
- [ ] The HUD renders live on both Windows and Android, hotkey-toggled.
- [ ] The bottleneck stage is marked automatically.
- [ ] `connect latency` emits the complete conditions header with no manual entry.
- [ ] `--load bulk` produces both the idle and loaded figures in one run.
- [ ] An `iperf3` baseline runs automatically as part of a measurement.
- [ ] Record/replay reproduces a session; the replayed daemon reaches identical plugin state.
- [ ] `connect record` warns that recordings contain personal data.
- [ ] The regression CSV is written by CI and committed.
- [ ] Zero allocations on the measured hot path, proven by a profiler.

**Do not:**
- Log inside the measured path.
- Allocate per measurement.
- Report a latency number without the conditions header.
- Ship the HUD enabled by default in a release build.
- Commit a recording to the repository.
