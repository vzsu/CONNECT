# File Transfer

**Plugin id:** `files`
**Satisfies:** FR-5.1 – FR-5.7, FR-6
**Minimum privilege:** `NONE`
**Phase:** 1
**Depends on:** transport QoS, capability model

The highest daily-value feature and the one with no platform walls. Build it first after the transport.

---

## What the user sees

Pick a file, pick a device, it goes. Huge files move in the background while you keep working. If the Wi-Fi drops, the phone reboots, or the app is killed, the transfer picks up exactly where it stopped rather than starting again. When it lands, one tap opens the folder it is in.

---

## Capabilities used

| Capability | Direction | Mode |
|---|---|---|
| `file.recv` | we may send **to** the peer | persistent |
| `file.send` | peer may send **to** us | ask-first, then persistent |

---

## Message types

| Type | Class | Direction | Payload | Purpose |
|---|---|---|---|---|
| `file.offer` | CONTROL | sender→receiver | `FileOffer` | "I have this file, want it?" |
| `file.accept` | CONTROL | receiver→sender | `transferId`, `destHint` | yes |
| `file.reject` | CONTROL | receiver→sender | `transferId`, `reason` | no |
| `file.have` | CONTROL | receiver→sender | `transferId`, `haveBitmap` | which chunks I already hold — the resume message |
| `file.chunk` | **BULK** | sender→receiver | `ChunkHeader` + raw bytes | the data |
| `file.done` | CONTROL | sender→receiver | `transferId`, `rootHash` | all chunks sent |
| `file.verify` | CONTROL | receiver→sender | `transferId`, `ok`, `missing[]` | result; `missing` triggers a top-up |
| `file.cancel` | CONTROL | either | `transferId` | abort |
| `file.pause` | CONTROL | either | `transferId` | hold |

---

## Data structures

```kotlin
@Serializable
data class FileOffer(
    val transferId: String,      // ULID — stable across reconnects, this is the resume key
    val name: String,            // basename only, NEVER a path (see security note)
    val size: Long,
    val mime: String?,
    val rootHash: String,        // BLAKE3 of the whole file
    val chunkHashes: List<String>, // BLAKE3 per chunk, in order
    val chunkBoundaries: List<Long>, // byte offset of each chunk start
    val modifiedAt: Long
)

@Serializable
data class ChunkHeader(
    val transferId: String,
    val index: Int,
    val offset: Long,
    val length: Int,
    val hash: String             // BLAKE3 of this chunk; verified on arrival
)

// Receiver-side persisted state. THIS is what makes resume work.
@Serializable
data class TransferManifest(
    val transferId: String,
    val offer: FileOffer,
    val destPath: String,        // the .part file
    val received: BitSet,        // one bit per chunk
    val startedAt: Long,
    val lastActivityAt: Long,
    val state: TransferState     // OFFERED PENDING ACTIVE PAUSED COMPLETE FAILED CANCELLED
)
```

---

## Chunking

✅ **DECIDED: FastCDC content-defined chunking**, target 1 MB, min 256 KB, max 4 MB.

| Option | Why not / why |
|---|---|
| Fixed-size chunks (Syncthing's approach) | Simple and fast. But inserting one byte at the start of a file shifts every subsequent boundary, so every chunk hash changes and nothing can be reused. |
| **FastCDC** ✅ | Boundaries are determined by a rolling hash of the content, so an insertion only changes the chunks around it. Re-sending a modified file re-sends only the changed region. Xia et al., USENIX ATC 2016. |

> **Honest trade-off:** for a one-shot send of a file the receiver has never seen, CDC gains nothing over fixed chunks and costs a rolling-hash pass over the file. It pays off for re-sends of modified files, watched-folder pushes, and sending a file you previously sent to a different device. 🔬 If profiling shows the hashing pass is a bottleneck on the Narzo, consider fixed-size chunks for files below some threshold and CDC above it — but measure before adding that complexity.

**Hash:** BLAKE3. Fast, parallelisable, and its tree structure means you can verify a partial file without rehashing from the start.

---

## Algorithm

### Send
1. User picks file + device. Check `file.recv` for that peer.
2. **Index the file:** stream it, compute CDC boundaries and per-chunk BLAKE3, and the root hash. Cache the index keyed by (path, size, mtime) so re-sending the same file is instant.
3. Send `file.offer`.
4. On `file.accept`, wait for `file.have`.
5. Send only the chunks whose bits are clear in `haveBitmap`, as `file.chunk` on a new BULK stream, paced by `BulkPacer`.
6. Send `file.done`.
7. On `file.verify` with `missing` non-empty, resend those chunks and repeat.

### Receive
1. `file.offer` arrives. Capability check. If `ask-once`, prompt.
2. **Look up `transferId` in the manifest store.** If present, this is a resume: load `received`, reopen the `.part` file.
3. If new: create `<dest>/<name>.part`, pre-allocate `size` bytes if the filesystem supports it, create the manifest, `received` all clear.
4. **Dedup check:** if `rootHash` matches a file already on disk, reply `file.have` with all bits set. The transfer completes in one round trip and zero bytes.
5. Send `file.accept` then `file.have`.
6. For each `file.chunk`: verify the chunk hash → **if mismatch, discard and do not set the bit** → write at `offset` → set bit → persist the manifest **batched** (see below) → emit a progress event, rate-limited to ~4/sec.
7. On `file.done`: if all bits set, verify `rootHash`, rename `.part` → final name, mark `COMPLETE`, reply `file.verify(ok=true)`. If bits are missing, reply with the missing list.

### Manifest persistence cadence

Writing the manifest on every chunk is an fsync per megabyte and will dominate your I/O. Writing it only at the end means a crash loses everything.

**Compromise:** persist every **32 chunks or 2 seconds, whichever first**. On resume, re-verify the hashes of the last 32 chunks' worth of data against the file to find the true high-water mark. Worst case you re-transfer 32 MB; typical case you re-transfer nothing.

> **This is the receiver-is-authority principle from tus.** The sender never tracks progress. It asks, via `file.have`, and the receiver — the only party that knows what actually hit the disk — answers.

---

## Security: the filename

⚠️ **`FileOffer.name` is attacker-controlled input.** A malicious or buggy peer can send `../../../../Windows/System32/evil.dll` or `C:\Users\x\.ssh\authorized_keys`.

```kotlin
fun sanitize(name: String): String = name
    .substringAfterLast('/').substringAfterLast('\\')   // strip any path
    .replace(Regex("""[\x00-\x1f<>:"|?*]"""), "_")      // illegal chars
    .let { if (it.isBlank() || it == "." || it == "..") "unnamed" else it }
    .take(200)
    .let { if (it.uppercase().substringBefore('.') in WINDOWS_RESERVED) "_$it" else it }
    // WINDOWS_RESERVED = CON, PRN, AUX, NUL, COM1-9, LPT1-9
```

Then resolve against the destination directory and **assert the result is still inside it**. Collisions get ` (1)`, ` (2)` suffixes.

---

## Persistence

| What | Where | Survives restart |
|---|---|---|
| Manifests | SQLite, receiver | ✅ — this is the resume mechanism |
| `.part` files | Destination directory | ✅ |
| Sender-side file index cache | SQLite, keyed (path,size,mtime) | ✅, invalidated on mtime change |
| Queue order | SQLite | ✅ |
| Incomplete manifests | Swept after 7 days idle; `.part` deleted | Configurable |

---

## Failure modes

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|
| Peer disappears mid-transfer | Session down | State → `PAUSED`, manifest kept, auto-resume on reconnect | "Paused — waiting for Redmi Pad" |
| App killed mid-transfer | Manifest exists on startup | Re-verify tail, auto-resume | Transfer continues |
| Disk full | Write fails / pre-check | State → `FAILED`, `.part` kept | "Not enough space — 2.1 GB needed" |
| Chunk hash mismatch | Verify on arrival | Discard chunk, bit stays clear, it gets re-requested | nothing; self-heals |
| Root hash mismatch after all chunks | Final verify | Clear all bits, request full resend, log loudly — **this indicates a real bug** | "Verification failed, retrying" |
| Capability revoked mid-transfer | Outbound check | Transfer stops, manifest kept | "Permission removed" |
| Source file modified mid-send | mtime/size changed | Abort, re-index, new `transferId` | "File changed, restarting" |
| Destination unwritable (Android SAF revoked) | Write fails | `FAILED`, prompt to re-pick folder | "Choose a folder again" |
| Same file offered twice concurrently | `transferId` already active | Second offer rejected with a pointer to the first | "Already transferring" |

---

## Latency / resource budget

- **NFR-5:** ≥60% of iperf3 baseline.
- **NFR-2 is the binding constraint:** this feature is the thing that threatens cursor latency. It must use BULK class and respect `BulkPacer` unconditionally.
- Memory: stream everything. Peak heap for a transfer of any size ≤ 8 MB. A 10 GB file must never be read into memory; a test must prove it.
- Progress events rate-limited to 4/sec per transfer — a 60 fps progress bar is pointless and the event spam is real cost.

---

## Platform notes

| Platform | Notes |
|---|---|
| Windows | Destination defaults to a configurable folder. Shell context-menu "Send to → device" (`06-platform-windows`). Pre-allocate with `SetFileValidData` where permitted, else sparse. "Open containing folder" = `explorer /select,<path>`. |
| Android | **Scoped storage.** Use SAF: user picks a destination tree once, persist the URI with `takePersistableUriPermission`. Write via `ContentResolver`. ⚠️ A persisted URI can be revoked by the user or by an OS update — handle it. Register as an `ACTION_SEND` share target. "Open folder" = `ACTION_VIEW` on the tree URI; on some OEM file managers this fails — fall back to an in-app file list. |

---

## Degraded behaviour

Works fully at `NONE`. No degradation. This is why it is Phase 1.

---

## Drag and drop (FR-6)

1. Windows drag begins; shell gives us the file paths.
2. Cursor approaches a configured edge → send `input.dragHint` (CONTROL) with name, size, icon.
3. Target device shows a translucent drop overlay (`SYSTEM_ALERT_WINDOW` on Android).
4. Drop → normal `file.offer` flow, pre-accepted.
5. On completion, target reveals the file.

⚠️ If the drag is cancelled or the cursor returns without dropping, the overlay must disappear within 200 ms. A stuck full-screen overlay on a phone is a bad bug — add a 10 s hard timeout as a backstop.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| 10 GB transfer | integration | Completes; peak heap < 8 MB |
| Kill receiver at 50%, restart | chaos | Resumes; final BLAKE3 matches source |
| Kill **sender** at 50%, restart | chaos | Resumes; hash matches |
| Drop Wi-Fi 30 s at 50% | chaos | Auto-resumes within 3 s of return |
| Corrupt one chunk in flight | chaos | Detected, re-requested, final hash correct |
| Path traversal: `../../etc/passwd` | security | Written inside destination as a sanitised name |
| Windows reserved name `CON.txt` | security | Written with a safe name |
| Dedup: send a file the receiver already has | integration | Completes with 0 bulk bytes |
| **Concurrent with cursor movement** | integration | NFR-2 holds. The critical one. |
| 1000 small files queued | integration | All complete; queue order respected |
| Disk fills mid-transfer | chaos | Clean `FAILED`, no corruption, `.part` retained |

---

## Agent instructions

**Task:** implement the `files` plugin per this document.

**Acceptance criteria:**
- [ ] All twelve tests in the table pass.
- [ ] Resume is proven by hash equality, not by "it looked like it worked".
- [ ] A 10 GB transfer's peak heap is measured and reported.
- [ ] Throughput reported as a percentage of an `iperf3` baseline on the same link.
- [ ] Cursor p99 during a saturating transfer reported against the idle p99 (NFR-2).
- [ ] Manifest persistence cadence is 32 chunks / 2 s, and resume correctly re-verifies the tail.
- [ ] `connect send <path> --to <device>` works from the CLI, including progress output.

**Do not:**
- Read a whole file into memory, at any size, for any reason.
- Trust `FileOffer.name`.
- Track progress on the sender side as the source of truth.
- Write the manifest on every chunk.
- Bypass `BulkPacer` to improve a throughput number.
- Delete a `.part` file on failure. It is the resume state.
