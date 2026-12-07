# Clipboard

**Plugin id:** `clipboard`
**Satisfies:** FR-4.1 – FR-4.3
**Minimum privilege:** `NONE` (edge-cross mode) / `SHIZUKU` (always-on mode)
**Phase:** 2
**Depends on:** input plugin (for edge-cross events), Wall 1

---

## What the user sees

Copy on one device, paste on another. On the PC it is instant and automatic. On Android it syncs the moment the cursor crosses between devices — and if Shizuku is running, it syncs instantly too. A searchable history of recent clips is available everywhere.

---

## The two modes — be honest about this in the UI

Wall 1: Android blocks background clipboard reads since API 29.

| Mode | Requires | Behaviour | When |
|---|---|---|---|
| **EDGE_CROSS** (default) | nothing | Clipboard syncs at the moment the cursor crosses between devices, and when the Android app is foregrounded | Always available |
| **ALWAYS** | Shizuku | Syncs on every copy, immediately | When Shizuku is running |

The Island shows which mode each device is in. Never silently behave as EDGE_CROSS while implying ALWAYS.

> **Edge-cross is not a consolation prize.** Logitech Flow ships this as its headline behaviour and users describe it as magic. You copy on machine A, move the mouse to machine B, paste. The clipboard moved exactly when you needed it to. The fact that it is also the only thing Android permits is a happy coincidence, not a compromise to apologise for.

---

## Capabilities used

| Capability | Direction | Mode |
|---|---|---|
| `clip.read` | we may read peer's clipboard | persistent |
| `clip.write` | we may set peer's clipboard | persistent |
| `clip.history` | we may read peer's clipboard history | **per-session** |

`clip.history` is per-session deliberately: a clipboard history is a log of every password, token and private message the user has copied. It is the highest-value target in the whole app.

---

## Message types

| Type | Class | Direction | Payload | Purpose |
|---|---|---|---|---|
| `clip.set` | CONTROL | either | `ClipItem` | here is my current clipboard |
| `clip.request` | CONTROL | either | — | send me your current clipboard |
| `clip.historyReq` | CONTROL | either | `since`, `limit` | history page |
| `clip.historyRes` | CONTROL | either | `List<ClipItem>` | |
| `clip.promote` | CONTROL | either | `FileOffer` | payload too big — handing off to `files` |

---

## Data structures

```kotlin
@Serializable
data class ClipItem(
    val id: String,              // ULID
    val ts: Long,                // clock-synced — essential for merge
    val origin: NodeId,
    val kind: ClipKind,          // TEXT | URL | IMAGE | FILE_REF
    val mime: String,
    val content: ByteArray?,     // null when promoted to a file transfer
    val preview: String,         // ≤120 chars, for UI and history list
    val sizeBytes: Int,
    val sensitive: Boolean       // see below
)
```

### Size thresholds

| Size | Handling |
|---|---|
| ≤ 64 KB | Inline in `clip.set` |
| 64 KB – 4 MB | Inline, but CONTROL class with a low priority so it cannot delay a grant |
| > 4 MB | `clip.promote` → the `files` plugin takes over |

A 30 MB screenshot pasted into the clipboard must not block the control stream. This threshold is the thing that prevents it.

---

## The `sensitive` flag

Password managers mark clipboard content as sensitive so that clipboard-history tools skip it:

- **Android:** `ClipDescription.EXTRA_IS_SENSITIVE` (API 33+).
- **Windows:** the clipboard format `ExcludeClipboardContentFromMonitorProcessing`, and `CanIncludeInClipboardHistory`.

**Rules:**
- Sensitive items **sync** (you copied a password on purpose, you want to paste it) but are **never written to history** and never persisted to disk.
- A sensitive item is held in memory only and cleared after 90 seconds.

> **Honour this flag.** It is the one thing standing between a clipboard-sync tool and being a credential harvester. Ignoring it would make CONNECT behave identically to malware.

---

## Algorithm

### Detecting a copy

| Platform | Mechanism |
|---|---|
| Windows | `AddClipboardFormatListener` → `WM_CLIPBOARDUPDATE`. Event-driven, no polling. |
| Android, ALWAYS mode | `ClipboardManager.OnPrimaryClipChangedListener` via the Shizuku shell-UID process |
| Android, EDGE_CROSS mode | Read on: app foregrounded, and on receipt of `input.crossed` from the input plugin |

⚠️ **Never poll the clipboard.** Polling burns battery and, on Android 12+, triggers the system "App pasted from your clipboard" toast repeatedly, which users correctly find alarming.

### Loop prevention

Naive sync produces an infinite loop: A sets B's clipboard, B's listener fires, B tells A, A's listener fires, forever.

```kotlin
private var suppressUntil = 0L
private var lastSyncedHash: ByteArray? = null

fun onLocalClipboardChanged(item: ClipItem) {
    if (clock.nowMicros() < suppressUntil) return             // we just wrote it
    if (item.contentHash contentEquals lastSyncedHash) return  // identical content
    broadcast(item)
}

fun onRemoteClipSet(item: ClipItem) {
    suppressUntil = clock.nowMicros() + 500_000               // 500 ms
    lastSyncedHash = item.contentHash
    setLocalClipboard(item)
}
```

Both guards are needed. The time window alone fails on a slow device; the hash alone fails when the user genuinely re-copies the same text.

### History merge across devices

Each device keeps its own ring buffer. On request, items from several devices merge by **clock-synced `ts`** — which is why `clock-sync.md` is a dependency, not an optional nicety. Identical content within 2 seconds across devices is deduplicated to one entry attributed to the earliest `origin`.

---

## Persistence

| What | Where | Notes |
|---|---|---|
| History ring | SQLite, default 100 items, configurable | Size-capped in bytes too (default 50 MB) |
| Pinned items | SQLite, exempt from eviction | |
| Sensitive items | **Memory only**, cleared after 90 s | Never written anywhere |
| Current clipboard | Not persisted — it is the OS's | |

---

## Failure modes

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|
| Android background read blocked | Empty clip from a background read | Fall back to EDGE_CROSS, update mode indicator | "Clipboard syncs when you switch devices" |
| Shizuku dies | Binder death callback | Mode → EDGE_CROSS | Mode indicator changes, no error toast |
| Clipboard contains an unsupported format | Format enumeration | Sync the text/plain fallback if present, else skip with a log | nothing |
| Item > 4 MB | Size check | Promote to file transfer | "Large clipboard item sent as a file" |
| History DB corrupt | Open fails | Rebuild empty, log, keep running | "Clipboard history was reset" |
| Loop detected (>10 syncs in 2 s) | Counter | Suspend sync for 30 s, log loudly — **this is a bug, not a user problem** | "Clipboard sync paused" |
| Capability revoked mid-session | Outbound check | Stop syncing to that peer | Matrix cell updates |

---

## Latency / resource budget

Target ≤200 ms end-to-end for a text clip. Not on the critical realtime path; CONTROL class is correct. Clipboard contributes nothing to NFR-1/2 and must not be allowed to — hence the 4 MB promotion threshold.

---

## Platform notes

| Platform | Notes |
|---|---|
| Windows | `WM_CLIPBOARDUPDATE`. Must open the clipboard with retry — other apps hold it briefly and `OpenClipboard` fails; retry 5× with 10 ms backoff. Enumerate formats; prefer `CF_UNICODETEXT`, then `CF_HDROP` (file list), then `CF_DIB`. |
| Android | Wall 1. `EXTRA_IS_SENSITIVE` from API 33. Android 12+ shows a system toast on clipboard read from a non-default app — another reason not to poll. Writing the clipboard from the background is permitted; only reading is restricted. |

---

## Degraded behaviour

| Privilege | Behaviour |
|---|---|
| `NONE` | EDGE_CROSS mode. Write always works; read happens on cross and on foreground. |
| `SHIZUKU` | ALWAYS mode. |
| Input plugin inactive | No cross events, so on Android the only read trigger is foregrounding. Say so in the UI. |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Text round trip PC↔PC | integration | < 200 ms |
| Loop prevention | unit | A↔B syncing the same item settles in ≤2 messages |
| Sensitive flag | integration | Item syncs; history row count unchanged |
| 10 MB image | integration | Promoted to file transfer, arrives intact |
| History merge, 3 devices | unit | Correct chronological order using synced clocks |
| Shizuku death mid-session | chaos | Falls back to EDGE_CROSS without an error dialog |
| Edge-cross trigger | integration | Clipboard arrives before the cursor finishes its transition animation |
| Windows clipboard contention | integration | Survives another app holding the clipboard; retry succeeds |

---

## Agent instructions

**Task:** implement the `clipboard` plugin, EDGE_CROSS mode first and complete, then ALWAYS mode.

**Acceptance criteria:**
- [ ] All eight tests pass.
- [ ] EDGE_CROSS works fully with Shizuku **uninstalled**. Verify by uninstalling it, not by setting a flag.
- [ ] Sensitive items never appear in the history table — verified by querying the DB directly after copying from a password manager.
- [ ] No polling anywhere. Verified by code review and by confirming no "pasted from clipboard" toast appears on an idle Android device over 10 minutes.
- [ ] The Island displays the current mode per device, and the display changes within 2 s of Shizuku stopping.
- [ ] Loop guard: an induced loop is detected and suspended, with a log entry identifying it as a bug.

**Do not:**
- Poll the clipboard.
- Persist sensitive items anywhere, including logs, including crash reports.
- Put clipboard contents in the audit log.
- Claim ALWAYS mode in the UI when running in EDGE_CROSS.
- Sync clipboard items larger than 4 MB inline.
