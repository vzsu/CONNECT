# ADR-003 — Kotlin/JVM for the desktop daemon, native only where forced

**Status:** ✅ Accepted
**Date:** 2026-11-28
**Satisfies:** FR-10.5, and the owner's "native Kotlin, not React Native/Flutter" constraint

---

## Context

The Android side is fixed: native Kotlin. The PC side is open. The two sides must implement an identical protocol — envelope, framing, crypto, capability model, chunking, resume state machine. Any divergence between the two implementations is a bug that only appears across devices, which is the most expensive kind to find.

---

## Options

### Option A — Rust daemon on PC

**For:** best performance, best for the native driver work, excellent QUIC libraries (`quinn`).
**Against:** the protocol gets implemented twice, in two languages, by one person. Every envelope change is two changes. Every subtle serialization difference is a cross-device bug. The owner's stated stack is Kotlin.

### Option B — C++ daemon on PC

**For:** same process as the Windows native work.
**Against:** all of A's duplication plus a worse development experience.

### Option C — Kotlin/JVM daemon ✅ CHOSEN

**For:**
- **`core` compiles once and runs on both sides.** The envelope, crypto, capability and chunking code is literally the same bytes. This eliminates the entire class of cross-implementation protocol bugs, which is worth more than any performance difference at these data rates.
- Coroutines are an excellent fit for a many-concurrent-streams daemon.
- `kotlinx.serialization`, SQLDelight and Ktor work identically on both.
- Compose Multiplatform lets the design tokens and several components be shared between the Island and the Android UI.
- One language for the owner to maintain.

**Against (accepted):**
- JVM startup time — irrelevant for a daemon that runs for days.
- ~100–150 MB RSS baseline (NFR-9 budgets for it).
- 🔬 GC pauses are the real risk on the realtime path. Mitigation below.
- Cannot write Windows drivers in it. Handled by Option D's hybrid.

### Option D — Hybrid: Kotlin daemon + thin native shims ✅ CHOSEN as the complete answer

Kotlin for everything, with small C++ components called over JNA/JNI only where Windows demands native code:

| Component | Language | Why |
|---|---|---|
| Daemon, protocol, plugins | Kotlin/JVM | shared with Android |
| `SendInput` injection | Kotlin + JNA | JNA is enough; no compilation needed |
| Virtual camera (`MFCreateVirtualCamera`) | C++ | Media Foundation COM, user-mode |
| Shell context menu | C++ | COM shell extension |
| Drivers (v2) | C++ | kernel-mode, unavoidable |

Native pieces are **small, dumb and stateless**. All logic stays in Kotlin.

---

## Decision

Kotlin/JVM daemon. Native C++ only for the four components above. The native boundary is a narrow, documented FFI surface, never a place where business logic lives.

---

## Consequences

**Accepted:**
- RAM baseline higher than a native daemon.
- GC on the realtime path is a genuine risk that must be actively managed:
  - Use **ZGC or Shenandoah**, not the default G1, for sub-millisecond pauses.
  - **Zero allocation on the realtime hot path** — pre-allocated buffer pools for input envelopes.
  - Measure pause times in the latency harness; a GC pause showing up in the p99 is a bug to fix, not noise to accept.
- JRE must be bundled with the Windows installer (jlink/jpackage).

**Gained:**
- One protocol implementation. This is the whole reason.
- Faster iteration, one toolchain, one test suite.
- A macOS or Linux daemon later is near-free (`scope-in-out.md` 🔭 v2).

---

## Revisit if

Measured GC pauses contribute more than 5 ms to the input-latency p99 after the mitigations above. Fallback would be moving only the realtime input path to a small native component, keeping everything else in Kotlin.

---

## Agent instructions

**Task:** none directly. This constrains every other task.

**Binding rules:**
1. Protocol logic goes in `core`, never duplicated in a platform module.
2. Native code must be a thin shim: no state, no protocol knowledge, no business logic. If a native component needs to make a decision, it is doing too much.
3. Any allocation inside the realtime send/receive path must be justified in a code comment or removed.
4. Configure ZGC in the daemon launch arguments from the first commit, not later.
