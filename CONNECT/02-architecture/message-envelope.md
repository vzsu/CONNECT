# The Message Envelope

**This is the most important data structure in the project.** Everything travels in it. Changing it breaks every node that has not been updated. Treat it like a published API from day one.

---

## The structure

```kotlin
@Serializable
data class Envelope(
    val v: Int,                  // protocol version, currently 1
    val id: String,              // ULID — sortable, unique, 26 chars
    val from: NodeId,            // sender's public-key fingerprint (short form)
    val to: NodeId?,             // null = broadcast to all permitted peers
    val type: String,            // "file.chunk", "clip.set", "input.move"
    val cap: String,             // capability required to handle this
    val cls: StreamClass,        // REALTIME | CONTROL | BULK
    val seq: Long,               // per-(sender, type) monotonic sequence
    val ts: Long,                // sender's clock-synced micros since epoch
    val corr: String? = null,    // correlation id, links a reply to a request
    val payload: ByteArray       // opaque to every layer except the plugin
)
```

### Field-by-field reasoning

| Field | Why it exists | What breaks without it |
|---|---|---|
| `v` | Protocol version | A v2 node sends a v1 node something it cannot parse and the v1 node crashes instead of politely ignoring |
| `id` | Unique message identity. ULID not UUID because ULIDs sort by creation time, which makes log reading and replay debugging vastly easier | Cannot deduplicate, cannot correlate logs |
| `from` | Who sent it, cryptographically meaningful (derived from the pairing key) | Cannot enforce capabilities; a device could claim to be another |
| `to` | Routing. `null` means broadcast | Cannot address a specific device in a 4-node mesh |
| `type` | What this is. Namespaced `plugin.action`. | Dispatch is impossible |
| `cap` | **Explicitly carried, not inferred from `type`.** | See the note below — this is a deliberate redundancy |
| `cls` | QoS class | The entire latency design collapses; see Wall 5 |
| `seq` | Ordering and gap detection **within a type from one sender** | Cannot detect a dropped input event, cannot reorder out-of-order datagrams, cannot discard stale cursor positions |
| `ts` | Clock-synced send time | Cannot measure latency, cannot discard stale realtime data, cannot merge clipboard history across devices |
| `corr` | Request/response pairing | Every request/response plugin invents its own scheme |
| `payload` | The actual content, serialized by the plugin | — |

> **Why carry `cap` when you could look it up from `type`?** Defence in depth and auditability. If the mapping lives only in a table, a bug in that table silently grants access. With `cap` on the wire, the session layer checks the declared capability against the grant, *and* the plugin host separately verifies that `cap` is the correct one for `type`. A mismatch is a hard reject and an audit-log entry. It costs ~15 bytes.

---

## Serialization

✅ **DECIDED:** `kotlinx.serialization` with **CBOR**, not JSON.

| Option | Verdict |
|---|---|
| JSON | Human-readable but 2–3× larger and slower to parse. For 1000 cursor events/sec this matters. |
| **CBOR** ✅ | Binary, compact, schema-free like JSON, one annotation in Kotlin, and `kotlinx-serialization-cbor` is first-party. |
| Protobuf | Faster still, but adds a schema compiler and a build step, and schema evolution rules that are stricter than we need. Revisit with an ADR if profiling demands it. |

**Header/payload split:** the envelope header is CBOR; `payload` is raw bytes the plugin interprets. A file chunk's payload is the chunk itself with no further encoding — do not base64 anything, ever.

**Wire framing on reliable streams:** 4-byte big-endian length prefix, then the CBOR envelope. On datagrams, the datagram boundary is the frame.

---

## Versioning rules

These four rules are what make "add and customize anything" possible without breaking your fleet.

1. **Unknown `type` → log at DEBUG, drop, continue.** Never throw. This is what lets you run a new plugin on your laptop before updating the tablet.
2. **Unknown envelope fields → ignore.** CBOR gives this for free with `ignoreUnknownKeys = true`.
3. **Never remove or repurpose a field.** Add new optional fields with defaults. If a field becomes obsolete, leave it and stop writing it.
4. **Bump `v` only for a change that cannot be made backward-compatible.** On a `v` mismatch, both nodes fall back to the lower version if the higher node still supports it, otherwise they connect in a degraded state that permits only `session.*` messages and shows "update required" in the UI.

### Capability negotiation on handshake

Immediately after the Noise handshake, both ends exchange:

```kotlin
@Serializable
data class Hello(
    val protocolVersions: List<Int>,   // e.g. [1, 2]
    val nodeId: NodeId,
    val displayName: String,
    val platform: Platform,            // WINDOWS | ANDROID
    val appVersion: String,
    val plugins: List<PluginDecl>
)

@Serializable
data class PluginDecl(
    val id: String,                    // "files"
    val version: Int,
    val sends: List<String>,           // ["file.offer", "file.chunk"]
    val receives: List<String>,        // ["file.accept", "file.have"]
    val requiresPrivilege: Privilege = Privilege.NONE
)
```

A plugin is **active for this session** only if both ends declare it and the capability is granted. Anything else is inactive and the UI shows why: "not installed on tablet" / "not permitted" / "needs Shizuku on tablet".

> **Why announce `sends` and `receives` separately?** Asymmetric plugins exist. A tablet might accept files but never send them. Declaring both directions lets the UI show an accurate picture without trial and error.

---

## Type naming convention

`<plugin>.<action>` — lowercase, dot-separated, no versions in the name.

| Good | Bad | Why bad |
|---|---|---|
| `file.offer` | `FileOffer` | Inconsistent with the rest |
| `clip.set` | `clipboard_set_v2` | Version belongs in `v` or the plugin version |
| `input.move` | `mouse` | Not namespaced; collides |
| `session.hello` | `hello` | Core messages are namespaced too |

Reserved namespaces: `session.*`, `cap.*`, `clock.*`, `audit.*`. Plugins must not use these.

---

## Sequence numbers and staleness

`seq` is per **(sender, type)** pair, monotonic from 0 at session start.

**Receiver rules:**

| Class | Rule |
|---|---|
| `REALTIME` | If `seq` ≤ the highest seen for this (sender, type), **drop it**. Out-of-order datagrams of position data are stale by definition. Additionally drop if `now - ts > staleness_budget_us` (default 50 000 µs = 50 ms). |
| `CONTROL` | Must be processed in order. Buffer gaps briefly; QUIC guarantees in-order within a stream so a gap means a bug. |
| `BULK` | Order does not matter — chunks carry their own offsets. |

> **The staleness rule is the one people skip and it is the one that makes the cursor feel right.** When Wi-Fi hiccups for 200 ms, the naive implementation then delivers 40 buffered cursor positions in a burst and the cursor visibly skates across the screen replaying history. Dropping anything older than the staleness budget means the cursor simply jumps to where the mouse actually is. Correct and also what the user expects.

---

## Clock and timestamps

`ts` is in **sender's clock-synced microseconds**, not local wall clock. The session layer maintains a per-peer offset (`03-transport/clock-sync.md`). A receiver converts with `localTs = ts + offsetForPeer`.

**Never** use `System.currentTimeMillis()` for `ts`. Never compare a raw `ts` from one peer to one from another peer without applying both offsets.

---

## The in-memory test transport

Because everything is an `Envelope`, you can implement `Transport` as a pair of Kotlin `Channel`s and run two full daemons in one JVM process with no network. Every plugin test uses this.

```kotlin
interface Transport {
    suspend fun send(peer: NodeId, env: Envelope)
    val incoming: Flow<Pair<NodeId, Envelope>>
    fun stats(): TransportStats
}
```

The loopback transport can also inject latency, jitter, loss and reordering, which is how `09-testing/network-chaos.md` works without touching a real network.

> **Why this is the highest-leverage thing in the whole architecture:** it turns "test the file transfer resume logic" from a 20-minute manual exercise with two physical devices into a 50-millisecond unit test you run on every commit.

---

## Worked example — one cursor move

```
PC mouse moves to (1920, 540), which is 1px past the right edge.
  ↓
input plugin builds:
  Envelope(
    v=1, id="01JD...", from="pc-a3f2", to="pixel-9b1c",
    type="input.move", cap="input.inject", cls=REALTIME,
    seq=84213, ts=1764300000123456,
    payload = cbor{ x: 0.0, y: 0.52, rel: false }   // normalized 0..1
  )
  ↓
plugin host: does "input.move" require cap "input.inject"? yes. match.
  ↓
session: is "input.inject" granted to pixel-9b1c? yes, persistent.
  ↓
transport: cls=REALTIME → QUIC datagram, no retransmit, priority 0.
  ↓
[network]
  ↓
pixel: seq 84213 > last seen 84211? yes. age = 8ms < 50ms? yes. accept.
  ↓
session: verify cap on inbound too (a peer may only send what it's allowed).
  ↓
input plugin → PrivilegeProvider.injectMotion(x*screenW, y*screenH)
```

Note the payload uses **normalized 0..1 coordinates**, not pixels. The PC does not know the phone's resolution, DPI or orientation, and should not have to.

---

## Agent instructions

**Task:** implement `core/envelope` — the `Envelope` data class, `StreamClass` enum, CBOR serialization, length-prefixed framing, the `Transport` interface, and a `LoopbackTransport` with configurable latency/jitter/loss/reorder.

**Acceptance criteria:**
- [ ] `Envelope` round-trips through CBOR with byte-identical `payload`.
- [ ] A serialized envelope with an extra unknown field deserializes without error.
- [ ] Framing: a test writes 1000 random-length envelopes to a stream and reads back exactly 1000 identical envelopes, including when the stream delivers them in arbitrary chunk sizes.
- [ ] Header overhead is measured and reported for a typical `input.move` envelope. 🔬 Target < 120 bytes; if exceeded, report rather than silently accept.
- [ ] `LoopbackTransport` can be configured with (meanLatencyMs, jitterMs, lossRate, reorderRate) and a test demonstrates each behaviour.
- [ ] A staleness/sequence filter exists as a reusable `RealtimeFilter` class with unit tests covering: in-order accept, out-of-order drop, duplicate drop, too-old drop.
- [ ] Benchmark: serialize + deserialize 100 000 `input.move` envelopes, report ops/sec. 🔬 No target yet; this becomes the baseline.

**Do not:**
- Use JSON.
- Base64-encode the payload.
- Put a `cap` → `type` mapping anywhere except one single table in the plugin host.
- Add a field without adding a row to the field table in this document.
- Make unknown types throw.
