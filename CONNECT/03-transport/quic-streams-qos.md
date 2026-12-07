# QUIC Streams and QoS

This document is the answer to Wall 5 and the mechanism behind NFR-2. It is the hardest part of the project and the part that differentiates it from every prior-art project.

---

## The problem, stated precisely

You are sending a 10 GB file. Your link does 300 Mbit/s. You also move the mouse.

With one queue, the mouse event arrives at the back of whatever is already buffered. If 2 MB is buffered — trivially achievable with default socket buffers — the mouse event waits:

```
2 MB / (300 Mbit/s ÷ 8) = 2 000 000 / 37 500 000 ≈ 53 ms
```

That is 53 ms added to a 25 ms budget, and that calculation assumes buffering only in your socket. Add the Wi-Fi driver queue and the router queue and it is routinely 200–500 ms. This is **bufferbloat**, named by Jim Gettys, and it is why file transfers make everything else on a network feel broken.

**The fix is not "make the transfer faster". It is "make the transfer politely slower and keep the queues short."**

---

## The three classes

```kotlin
enum class StreamClass {
    REALTIME,  // unreliable datagrams, newest-wins, never queued
    CONTROL,   // one reliable stream, small, prompt
    BULK       // reliable streams, rate-capped, yields to everything
}
```

### REALTIME — QUIC datagrams

- Sent as QUIC DATAGRAM frames (RFC 9221). No retransmission, no ordering, no flow control.
- **Never queued in the application.** If a datagram cannot be sent immediately, the previous unsent one for that `(type)` is *replaced*, not stacked. A "coalescing slot" of depth 1 per realtime type.
- Must fit one packet: assert serialized size ≤ 1400 bytes.
- Loss is handled by the next event, which arrives in ~10 ms anyway.

```kotlin
class RealtimeSlot {
    private val pending = AtomicReference<Envelope?>(null)
    fun offer(env: Envelope) { pending.set(env) }   // overwrite, don't append
    fun take(): Envelope? = pending.getAndSet(null)
}
```

> **Why overwrite rather than queue?** This is the single most important line of code in the latency story. If the radio stalls for 100 ms and you queued, you now deliver 10 stale cursor positions in a burst and the cursor visibly replays history. If you overwrote, you deliver one position: the current one. Correct *and* cheaper.

### CONTROL — one long-lived bidirectional stream

- Opened at session start, lives for the session.
- Reliable, ordered. Clipboard, grants, notifications, transfer handshakes.
- Messages are small; if one exceeds 64 KB it should have been BULK.
- QUIC stream priority: high.

### BULK — one stream per transfer, rate-capped

- A new unidirectional stream per file or per mirror session; closed on completion.
- Multiple concurrent bulk streams share the bulk budget.
- **Explicitly rate-limited by the application**, not left to congestion control alone.

---

## The scheduler

```kotlin
class ClassScheduler(private val conn: QuicConnection) {
    private val realtime = RealtimeSlotSet()
    private val control  = Channel<Envelope>(capacity = 256)
    private val bulk     = BulkPacer()

    suspend fun run() = coroutineScope {
        while (isActive) {
            // 1. Realtime always first, no exceptions.
            realtime.drain { conn.sendDatagram(it.encode()) }

            // 2. Control, bounded work per tick so it cannot starve bulk forever.
            repeat(CONTROL_PER_TICK) {
                control.tryReceive().getOrNull()?.let { conn.controlStream.write(it.encode()) }
                    ?: return@repeat
            }

            // 3. Bulk, only up to the pacer's current allowance.
            bulk.sendAllowance(conn)

            yield()
        }
    }
}
```

Strict priority with a bounded control burst. Realtime cannot be starved; bulk cannot be starved indefinitely because control work per tick is capped.

---

## The bulk pacer — the key mechanism

```kotlin
class BulkPacer {
    private var bandwidthEstimate = 10_000_000L   // bits/s, starts conservative
    private var headroomFraction  = 0.20          // give back 20% of the link

    fun allowanceBytes(elapsedMicros: Long): Long =
        ((bandwidthEstimate * (1 - headroomFraction)) / 8 * elapsedMicros / 1_000_000)

    /** Called on every realtime RTT sample. This is the feedback loop. */
    fun onLatencySample(rttMicros: Long, baselineMicros: Long) {
        val inflation = rttMicros.toDouble() / baselineMicros
        when {
            inflation > 1.5 -> headroomFraction = (headroomFraction * 1.5).coerceAtMost(0.80)
            inflation < 1.1 -> headroomFraction = (headroomFraction * 0.95).coerceAtLeast(0.10)
        }
    }
}
```

**What this does:** continuously measures how much the *realtime* RTT has inflated above its idle baseline, and if the bulk transfer is causing the inflation, backs the bulk transfer off until it stops. The control variable is latency, not throughput.

> **Why this is the right feedback signal.** Standard congestion control (CUBIC, BBR) optimises for throughput and tolerates queue build-up — that is its job. We have a different objective function: keep one specific class of traffic fast, accept lower bulk throughput as payment. You cannot express that to the transport's congestion controller, so you express it above it, as an application-level rate cap driven by your own latency measurement. This is essentially what LEDBAT (RFC 6817) does for background traffic, and the idea is proven.

**Consequence to accept:** bulk throughput will be roughly 10–20% below what an unrestrained transfer achieves (NFR-5 budgets ≥60% of raw iperf3 precisely because of this). That is the price of NFR-2 and it is the right trade. A file arriving 15% later is invisible; a stuttering cursor is not.

---

## Flow control and buffer sizing

| Setting | Value | Why |
|---|---|---|
| QUIC max datagram size | ≤1400 B | Avoid fragmentation |
| Application send buffer per bulk stream | **64 KB** | Small on purpose. Big buffers are where latency hides. |
| Control channel capacity | 256 messages | Backpressure beyond this; if you're over, something is wrong |
| Realtime slot depth | **1 per type** | Non-negotiable |
| QUIC initial stream flow-control window | 256 KB | Enough to keep the pipe busy, small enough to bound queue |
| Chunk read size from disk | 256 KB | Balances syscall overhead against responsiveness |

---

## Mirror video is BULK with a twist

Screen mirror is high-bandwidth but also latency-sensitive — a conflict. Resolution:

- Mirror uses a **separate bulk stream with its own pacer** and a higher priority than file bulk.
- Frames are **droppable**: if a frame cannot be sent within one frame interval, skip it and encode the next one. Never queue video frames; a late frame is worthless, same logic as a late cursor position.
- On a bandwidth drop, reduce **bitrate first, then resolution, then framerate**, in that order. Framerate is what the eye notices; protect it longest.
- Request a keyframe on connect and after any gap, rather than waiting for the natural GOP.

---

## Failure and degradation

| Condition | Behaviour |
|---|---|
| Datagrams unsupported by the peer or path | Fall back to a dedicated realtime *stream* with retransmission disabled where the library allows; log degradation and surface it in the HUD |
| Link estimate collapses (RSSI drop) | Pacer reduces bulk to near zero; realtime and control continue; UI shows "poor link" |
| Bulk stream errors | Transfer pauses, manifest persists, resume on reconnect — see `04-features/file-transfer.md` |
| Control stream errors | Session is considered dead; reconnect |

---

## Agent instructions

**Task:** implement `core/transport/qos` — `StreamClass`, `RealtimeSlot`/`RealtimeSlotSet`, `ClassScheduler`, `BulkPacer`, and the buffer-size configuration above.

**Acceptance criteria:**
- [ ] **The headline test.** Over `LoopbackTransport` configured to a 100 Mbit/s link with 5 ms base latency: run a saturating bulk transfer while sending 500 realtime envelopes/sec for 60 s. Realtime p99 must be ≤ 1.6× the no-bulk p99. Report both numbers. **This test is the product; if it fails, nothing else matters.**
- [ ] Then repeat the same test on real hardware, PC↔Pixel 6a and PC↔Redmi Pad, and report.
- [ ] `RealtimeSlot` under a 200 ms stall delivers exactly one envelope (the newest) when the stall clears, not a burst. Unit test.
- [ ] A realtime envelope > 1400 bytes fails an assertion in debug builds.
- [ ] `BulkPacer` demonstrably reduces its allowance when injected RTT inflation exceeds 1.5×, and recovers when it drops below 1.1×. Unit test with a synthetic latency signal.
- [ ] Control cannot be starved by bulk: with bulk saturating, a control message still completes within 200 ms. Unit test.
- [ ] Bulk cannot be starved indefinitely by control: with control saturated, bulk still makes forward progress. Unit test.
- [ ] Bulk throughput with the pacer is reported as a percentage of throughput with the pacer disabled. 🔬 Expect 80–90%; if it is below 60%, the pacer is too aggressive — report rather than silently accept.

**Do not:**
- Queue realtime messages. Ever. Under any justification.
- Increase socket buffers to "improve throughput". That is the bug, dressed as a fix.
- Rely on QUIC's built-in stream prioritisation alone. Library support varies and it does not implement the latency-feedback pacer, which is the actual mechanism here.
- Share a lock between the realtime path and the bulk path.
