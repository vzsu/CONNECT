# Clock Synchronisation

A small component that an astonishing number of features silently depend on. Build it in Phase 0, not when something breaks.

---

## Why you cannot skip this

| Feature | What breaks without synced clocks |
|---|---|
| Realtime staleness filter | "Is this cursor event older than 50 ms?" is unanswerable. You either drop fresh events or accept stale ones. |
| Latency measurement | One-way latency is meaningless. You can only measure round trips, which hides asymmetry. |
| Clipboard history merge | Two devices copy at nearly the same moment. Which is newer? Without sync, whichever device's clock happens to be ahead wins, regardless of reality. |
| Log correlation | Debugging a cross-device issue means interleaving two logs. With unsynced clocks the events appear in the wrong order and you chase a phantom. |
| Grant expiry | A device with a slow clock honours an expired grant. |
| Transfer rate calculation | Throughput over a window needs agreement on the window. |

**Typical uncorrected drift between two consumer devices is tens to hundreds of milliseconds, sometimes seconds.** That is larger than the entire latency budget being measured.

---

## The algorithm

Standard four-timestamp exchange, the same idea as NTP and PTP.

```
Node A                                Node B
  │                                     │
  │── probe (t1 = A's clock) ──────────▶│  t2 = B's clock on receive
  │                                     │
  │◀─ reply (t1, t2, t3) ───────────────│  t3 = B's clock on send
  │  t4 = A's clock on receive          │
```

```kotlin
val roundTrip = (t4 - t1) - (t3 - t2)
val offset    = ((t2 - t1) + (t3 - t4)) / 2     // add to A's clock to get B's
```

`offset` is what A adds to its own clock to express a time in B's frame; `roundTrip` is the RTT excluding B's processing time.

**The core assumption:** the path is symmetric — the trip out takes as long as the trip back. On a LAN this is usually close to true. It is *not* true if the link is asymmetric or one direction is congested, and that is exactly what happens during a bulk transfer. Hence the sampling strategy below.

---

## Sampling strategy

Naive implementations take one sample and trust it. Do this instead:

```kotlin
class ClockSync(private val peer: NodeId) {
    private val samples = ArrayDeque<Sample>(32)

    suspend fun probe() {
        repeat(8) {
            samples.addLast(exchangeProbe())
            delay(50)
        }
        recompute()
    }

    private fun recompute() {
        // The sample with the SMALLEST round trip is the most trustworthy:
        // it had the least queueing, so the symmetry assumption holds best.
        val best = samples.minByOrNull { it.roundTrip } ?: return
        currentOffset = best.offset
        currentError  = best.roundTrip / 2      // worst-case residual error
    }
}
```

> **Why the minimum round trip wins, not the average.** Queueing delay is strictly additive and always positive — it can only make a round trip longer, never shorter. So the shortest round trip you observed is the one closest to the true propagation delay, and therefore the one where the symmetry assumption is least violated. Averaging mixes in every congested sample and systematically biases the result. NTP uses exactly this reasoning; it is one of the most useful ideas in the whole field and it generalises to any latency measurement.

---

## Schedule

| When | Why |
|---|---|
| Immediately after session establishment, 8 samples | Need an offset before anything else works |
| Every 60 s, 4 samples | Crystal drift on consumer hardware is typically tens of ppm — tens of ms per hour |
| After any network change | Path changed, previous samples invalid |
| After device wake from sleep | Clocks drift more while suspended |
| **Never during a saturating bulk transfer** if avoidable | Queueing destroys symmetry. If a probe must run, mark the sample low-confidence and do not let it replace a better one. |

---

## The API

```kotlin
interface SyncedClock {
    /** Monotonic local micros. Use for measuring durations. */
    fun nowMicros(): Long

    /** This instant expressed in `peer`'s clock. Use for the `ts` field. */
    fun nowInPeerFrame(peer: NodeId): Long

    /** A peer's timestamp converted to local. Use for staleness checks. */
    fun toLocal(peer: NodeId, peerTs: Long): Long

    /** Worst-case residual error in micros. Report it with every measurement. */
    fun errorMicros(peer: NodeId): Long

    fun isSynced(peer: NodeId): Boolean
}
```

**Rules:**
- `nowMicros()` must come from a **monotonic** source (`System.nanoTime()` / `SystemClock.elapsedRealtimeNanos()`), never wall clock. Wall clock jumps when NTP corrects it or the user changes the time zone, and a jump backwards during a transfer produces negative durations and nonsense rates.
- Never compare raw timestamps from two different peers. Convert both to local first.
- **Always report `errorMicros` alongside any latency figure.** A measurement of "12 ms ± 4 ms" is a measurement. "12 ms" with unstated error is a claim.

---

## Behaviour before sync

The first messages arrive before the first probe completes. Handle it:

| Situation | Behaviour |
|---|---|
| Not yet synced | Staleness filter is **disabled** — accept everything. Better to accept a slightly stale cursor event than to drop all input for the first two seconds. |
| `errorMicros` > staleness budget | Staleness filter disabled, warning logged, HUD shows "clock sync poor". |
| Sync lost (peer stopped responding to probes) | Keep using the last offset, flag it stale after 5 minutes. |

---

## Agent instructions

**Task:** implement `core/session/clock` — `SyncedClock`, the probe exchange (message types `clock.probe` / `clock.reply`, class `CONTROL`), minimum-RTT sample selection, the schedule above, and error reporting.

**Acceptance criteria:**
- [ ] Two daemons over `LoopbackTransport` with an **injected 500 ms clock skew** converge to an offset within 2 ms of the true skew. The test must inject a known skew so correctness is checkable, not just consistency.
- [ ] With injected asymmetric latency (20 ms out, 60 ms back), the reported `errorMicros` is large enough to cover the actual error. Being wrong is acceptable here; claiming precision you do not have is not.
- [ ] Minimum-RTT selection is proven superior: a test with 8 samples where 7 are congested and 1 is clean selects the clean one.
- [ ] `nowMicros()` is monotonic across a simulated wall-clock change (verify the implementation uses a monotonic source).
- [ ] Before first sync, the staleness filter is inactive and no input events are dropped.
- [ ] Re-sync is triggered on network change and on wake.
- [ ] `connect clock --peer <id>` prints offset, error, last sync time and sample count.

**Do not:**
- Use `System.currentTimeMillis()` for durations or for `nowMicros()`.
- Average the samples.
- Report an offset without an error figure.
- Let a probe taken during saturating bulk traffic replace a lower-RTT sample.
