# Notifications, Media and Calls

**Plugin ids:** `notif`, `media`, `calls`
**Satisfies:** FR-7.1 – FR-7.4
**Minimum privilege:** `NONE`
**Phase:** 3
**Depends on:** Island UI

Three small plugins grouped because they share a surface and a shape: watch an OS-level stream of events, mirror it, allow actions back.

---

## 1. Notifications (`notif`)

### What the user sees
Phone notifications appear in the laptop's Island. Reply to a message, dismiss it, and the dismissal happens on the phone too.

### Capabilities
| Capability | Mode |
|---|---|
| `notif.read` | persistent |
| `notif.act` | persistent |

### Message types
| Type | Class | Direction | Payload |
|---|---|---|---|
| `notif.posted` | CONTROL | phone→PC | `NotifItem` |
| `notif.removed` | CONTROL | phone→PC | `key`, reason |
| `notif.action` | CONTROL | PC→phone | `key`, actionIndex, replyText? |
| `notif.dismiss` | CONTROL | PC→phone | `key` |
| `notif.sync` | CONTROL | PC→phone | — (send me everything active) |

```kotlin
@Serializable
data class NotifItem(
    val key: String,            // the platform's stable key
    val appPackage: String,
    val appLabel: String,
    val title: String?,
    val text: String?,
    val subText: String?,
    val whenMs: Long,
    val category: String?,      // msg, call, alarm, progress...
    val isOngoing: Boolean,
    val isClearable: Boolean,
    val actions: List<NotifAction>,
    val smallIconPng: ByteArray?,  // ≤8 KB, cached by package
    val largeIconPng: ByteArray?   // ≤32 KB, only for messages with an avatar
)

@Serializable
data class NotifAction(
    val index: Int,
    val title: String,
    val isReply: Boolean,       // from RemoteInput
    val replyHint: String?
)
```

### How it works (Android)
`NotificationListenerService`. The user grants access in system settings — a one-time step, **not** blocked for sideloaded apps the way accessibility is (Wall 2 does not apply here).

Inline reply works through `RemoteInput`: the action carries a `RemoteInput` key; fill a bundle and fire the `PendingIntent`. This is the same mechanism Wear OS and Android Auto use, and it is the thing that makes notification mirroring genuinely useful rather than a read-only curiosity.

### What to filter — important for usability
Mirroring everything makes the Island useless within an hour.

| Filter | Default |
|---|---|
| Ongoing/foreground-service notifications | **Hidden** — these are "App is running" permanent entries |
| Low-importance (`IMPORTANCE_MIN`/`LOW`) | Hidden |
| Group summaries where children are also sent | Hidden, to avoid duplicates |
| Per-app allow/block list | User-configurable in TOML |
| Media notifications | Routed to the `media` plugin, not shown as a notification |

Ship with a sensible default block list and make it one tap to block an app from the Island itself.

### Icon handling
Icons are the bulk of the payload. Cache by `appPackage` on the receiver; send `smallIconPng` only when the receiver signals it does not have that package cached. Saves most of the bytes for repeat notifications from the same app.

### Failure modes
| What goes wrong | Behaviour | User sees |
|---|---|---|
| Listener access revoked | Plugin → `Degraded` | "Notification access was turned off — re-enable" with a deep link |
| Reply `PendingIntent` canceled (app updated) | Error back to PC | "Couldn't send — open on phone" |
| Notification flood (>20/s) | Rate-limit, coalesce per app | "12 more from WhatsApp" |
| Two-way dismissal loop | Same suppression pattern as clipboard | nothing |

---

## 2. Media (`media`)

### What the user sees
Whatever is playing on any device, with transport controls, in the Island. Works in both directions.

### Capabilities
| Capability | Mode |
|---|---|
| `media.read` | persistent |
| `media.control` | persistent |

### Message types
| Type | Class | Payload |
|---|---|---|
| `media.state` | CONTROL | `MediaState` |
| `media.command` | CONTROL | play / pause / next / prev / seek / setVolume |

```kotlin
@Serializable
data class MediaState(
    val sessionId: String,
    val app: String,
    val title: String?, val artist: String?, val album: String?,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val positionUpdatedAt: Long,   // clock-synced: lets the receiver extrapolate
    val artworkPng: ByteArray?,    // ≤64 KB, hash-cached
    val canSeek: Boolean, val canNext: Boolean, val canPrev: Boolean
)
```

> **`positionUpdatedAt` matters.** Sending `positionMs` every second is wasteful and still jitters. Send position plus the synced timestamp it was true at, and the receiver extrapolates a smooth progress bar locally. Update only on state change or every ~10 s. This is how a progress bar stays smooth over a lossy link.

### Platform sources
| Platform | API |
|---|---|
| Android | `MediaSessionManager.getActiveSessions()` — **requires the same notification-listener permission**, so grant them together |
| Windows | `GlobalSystemMediaTransportControlsSessionManager` (SMTC) |
| 🔭 Linux later | MPRIS over D-Bus |

All three normalise to `MediaState`. One internal model, three adapters.

### Multiple sessions
Several apps may claim a media session. Pick the most recently active playing one; expose the full list in an expanded Island view. Do not guess silently and do not show six players at once.

---

## 3. Calls (`calls`)

### What the user sees
The phone rings; the laptop Island shows who is calling with answer and reject.

### Capabilities
| Capability | Mode |
|---|---|
| `call.read` | persistent |
| `call.act` | persistent |

### Message types
| Type | Class | Payload |
|---|---|---|
| `call.state` | CONTROL | `CallState` |
| `call.command` | CONTROL | answer / reject / mute / hangup |

```kotlin
@Serializable
data class CallState(
    val id: String,
    val direction: Direction,   // INCOMING | OUTGOING | ACTIVE | ENDED
    val number: String?,        // may be withheld
    val contactName: String?,
    val contactPhotoPng: ByteArray?,
    val startedAt: Long
)
```

### Platform notes (Android)
- `READ_PHONE_STATE` + a `PhoneStateListener`/`TelephonyCallback` for state.
- `READ_CONTACTS` to resolve a name. ⚠️ Optional — without it, show the number. Do not make contacts a hard requirement for the feature to function.
- Answering requires `ANSWER_PHONE_CALLS` (API 26+); rejecting likewise.
- ⚠️ **Audio stays on the phone.** Answering from the laptop answers the call; it does not route audio to the laptop. Routing call audio needs a virtual audio device (deferred, `scope-in-out.md`). **Say this in the UI** — a user who answers on the laptop and then cannot hear anything will consider the feature broken rather than partial.

### Failure modes
| What goes wrong | Behaviour | User sees |
|---|---|---|
| `ANSWER_PHONE_CALLS` not granted | Hide answer/reject, show info only | "Answer on phone" |
| Call ends while the Island shows it | `ENDED` state | Island collapses the card |
| Contacts permission absent | Show the number | number, no name |
| OEM dialer does not honour the answer intent | Timeout | "Couldn't answer from here" |

---

## Shared concerns

### Privacy
These three plugins carry the most personal data in the product: message contents, who is calling, what you listen to.

- **Never log payload contents.** Not in the audit log, not in debug logs, not in crash reports. The audit log records that a `notif.posted` occurred, never what it said.
- All three are persistent-mode capabilities but should be **off by default for a newly paired device**. Pairing a friend's phone must not start streaming their notifications to your laptop.
- A per-app notification block list is a privacy feature, not just a noise filter.

### Icon and artwork caching
All three send images. One shared cache keyed by content hash, in `PluginStorage`, size-capped. The sender asks "do you have hash X?" before sending the bytes.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Notification appears on PC | integration | < 300 ms |
| Inline reply | manual | Message actually sent from the phone's app |
| Dismiss sync both directions | integration | No loop; settles in ≤2 messages |
| Ongoing notifications filtered | unit | Not mirrored |
| Notification flood 50/s | chaos | Coalesced, UI responsive |
| Media position extrapolation | unit | Progress bar within 500 ms of truth after 60 s with no updates |
| Media control both directions | manual | Works on Android and Windows |
| Call card appears | manual | Before the second ring |
| Answer without `ANSWER_PHONE_CALLS` | unit | Controls hidden, not broken |
| Icon cache | integration | Second notification from same app sends no icon bytes |
| **No payload in logs** | security | grep the full log output after a session for known notification text; zero matches |

---

## Agent instructions

**Task:** implement `notif`, `media` and `calls` as three separate plugins sharing an image cache utility in `core`.

**Acceptance criteria:**
- [ ] All eleven tests pass.
- [ ] The log-grep privacy test is run and its output included in the report.
- [ ] Default-off for newly paired devices, verified.
- [ ] Media position extrapolation implemented using `positionUpdatedAt` and synced clocks — not periodic position pushes.
- [ ] The default notification filter list is implemented and the per-app block list is editable from the Island in one tap.
- [ ] The call UI states plainly that audio stays on the phone.
- [ ] Revoking notification-listener access mid-session degrades the plugin with a re-enable deep link, no crash.

**Do not:**
- Log, audit or persist notification text, call numbers or message contents.
- Mirror ongoing/foreground-service notifications by default.
- Send icon bytes without a cache check.
- Push media position on a timer.
- Imply that answering a call on the PC routes audio to the PC.
