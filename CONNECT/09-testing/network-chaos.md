# Network Chaos Testing

**Phase:** 0 (loopback), 1 (real network)
**Supports:** NFR-6, NFR-7, and every failure table in `04-features/`

---

## Two levels

| Level | Where | Speed | Fidelity |
|---|---|---|---|
| **Loopback impairment** | In-process, `LoopbackTransport` | seconds | Approximate, but deterministic and repeatable |
| **Real-link impairment** | OS-level traffic shaping | minutes | Real radio, real stack, real surprises |

Run loopback constantly in CI; run real-link before each release. Loopback catches logic bugs in your state machines; the real link catches the things you did not model.

---

## Loopback impairment

```kotlin
transport.impair(ImpairmentProfile(
    latencyMs      = 15,
    jitterMs       = 8,         // added as ±, from a normal distribution
    lossRate       = 0.02,
    reorderRate    = 0.01,
    duplicateRate  = 0.001,
    bandwidthBps   = 50_000_000,
    partitionFor   = null       // or a Duration, for a hard disconnect
))
```

### Named profiles — use these rather than ad-hoc numbers

```kotlin
object Profiles {
    val PERFECT      = ImpairmentProfile()                                   // sanity baseline
    val GOOD_WIFI    = ImpairmentProfile(5, 2, 0.001, bandwidthBps = 300_000_000)
    val TYPICAL_WIFI = ImpairmentProfile(15, 8, 0.01,  bandwidthBps = 100_000_000)
    val BAD_WIFI     = ImpairmentProfile(45, 35, 0.05, reorderRate = 0.02,
                                                      bandwidthBps = 20_000_000)
    val CONGESTED    = ImpairmentProfile(80, 60, 0.08, bandwidthBps = 5_000_000)
    val ASYMMETRIC   = ImpairmentProfile(15, 8, 0.01, upBps = 1_000_000,
                                                      downBps = 100_000_000)
}
```

Named profiles mean a test result is comparable across runs and across months. Ad-hoc numbers in individual tests make results incomparable, which quietly destroys the value of the whole suite.

---

## Real-link impairment

### Linux (if a Linux box is in the path)
```bash
sudo tc qdisc add dev wlan0 root netem delay 50ms 20ms loss 5% reorder 2%
sudo tc qdisc del dev wlan0 root        # remove
```

### Windows
Use **clumsy** (a GUI network-impairment tool) or the Windows Filtering Platform. Note the exact tool and settings in the result header.

### Physical methods — underrated
| Method | Simulates |
|---|---|
| Walk to the far end of the house | Real RSSI degradation and rate adaptation |
| Put the phone in a metal tin | Severe attenuation and loss |
| Stream 4K video on another device | Genuine contention |
| Microwave running nearby | 2.4 GHz interference. Crude, effective, and a real-world scenario. |
| Switch the phone from Wi-Fi to mobile data mid-transfer | Connection migration |

> **Physical tests find things software impairment does not.** Traffic shaping models loss as random; real Wi-Fi loses packets in bursts, during rate adaptation, with retries. Walking to the other end of the house is a more honest test than any `netem` setting.

---

## The twelve scenarios

From `09-testing/strategy.md`, with the specific injections:

| # | Scenario | Injection | Assertion |
|---|---|---|---|
| 1 | `FLAKY_WIFI` | `BAD_WIFI` for 5 min | Everything functional; latency degrades, nothing breaks |
| 2 | `BRIEF_DROP` | `partitionFor = 5s` | Reconnect ≤3 s after return; transfer resumes |
| 3 | `LONG_DROP` | `partitionFor = 120s` | Same; manifests intact |
| 4 | `SENDER_DEATH` | Kill process at 50% | Resume on restart; hash matches |
| 5 | `RECEIVER_DEATH` | Kill process at 50% | Resume on restart; hash matches |
| 6 | `SLOW_LINK` | `CONGESTED` | No timeout; progress continues |
| 7 | `ASYMMETRIC` | `ASYMMETRIC` | Clock sync reports a large error; no wrong answers |
| 8 | `REORDER` | `reorderRate = 0.10` | Realtime drops stale; bulk reassembles correctly |
| 9 | `CAP_REVOKED` | Revoke mid-operation | Clean stop; state preserved |
| 10 | `PRIVILEGE_LOST` | Kill Shizuku mid-operation | **Cursor returns home**; clean degradation |
| 11 | `DISK_FULL` | Fill destination | Clean failure; no corruption; `.part` retained |
| 12 | `CLOCK_JUMP` | Move wall clock +1 h | Nothing breaks — we use monotonic time |

---

## The property that must hold under all of them

> **No chaos scenario may leave the system in a state that requires manual repair.**

After any injection, once conditions return to normal, the system must heal itself: reconnect, resume, and arrive at correct data. A scenario that ends with "the user must delete the `.part` file and start again" is a failed test, even if nothing crashed.

Verify healing explicitly — do not just check that nothing threw.

---

## Fuzzing

The replay log format (`latency-harness.md`) doubles as a fuzzing corpus.

```
connect record --out normal.clog
tools/fuzz --input normal.clog --mutations 10000 --out crashes/
```

Mutate recorded envelopes — flip bits, truncate, change lengths, inject oversized fields, invalid types, negative sizes — and replay them.

**The daemon must never crash on malformed input.** It should log, drop the message and continue. A peer sending garbage, whether from a bug or from malice, must not take down the node receiving it.

Target: 10 000 mutations, zero crashes, zero hangs.

---

## Reporting

Same conditions header as every other result (`strategy.md`), with the profile name and the impairment tool recorded:

```
Scenario:    RECEIVER_DEATH
Profile:     TYPICAL_WIFI (loopback)
Cycles:      12 kill/restart at random points
Result:      12/12 resumed, 12/12 hash match
Bytes re-sent after resume: mean 11.4 MB (manifest cadence 32 chunks) 
```

That last line is the kind of detail that justifies a design decision later — it is the evidence that the 32-chunk manifest cadence from `file-transfer.md` costs what it was predicted to cost.

---

## Agent instructions

**Task:** implement `ImpairmentProfile`, the named profiles, the twelve scenarios as reusable JUnit fixtures, and the fuzzing tool.

**Acceptance criteria:**
- [ ] All twelve scenarios implemented and passing in CI in under 5 minutes.
- [ ] Named profiles used everywhere; no ad-hoc impairment numbers in individual tests.
- [ ] The healing property is asserted explicitly in each scenario, not just absence of exceptions.
- [ ] Fuzzing: 10 000 mutations run, zero crashes, zero hangs. Report included.
- [ ] Real-link impairment procedure documented with the exact tool and settings.
- [ ] At least one physical test (distance or contention) run and reported before release.

**Do not:**
- Use ad-hoc impairment values.
- Count "no exception thrown" as a pass — verify the system healed.
- Skip the fuzzing run because the protocol is "internal". A buggy peer is as dangerous as a malicious one.
