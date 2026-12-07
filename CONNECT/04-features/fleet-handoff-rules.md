# Fleet Dashboard, Handoff and Automation

**Plugin ids:** `fleet`, `handoff`, `rules`
**Satisfies:** FR-7 (partial), FR-10.6
**Minimum privilege:** `NONE`
**Phase:** 3 (`fleet`, `handoff`), 4 (`rules`)

Three smaller plugins that complete the "one machine" feeling.

---

## 1. Fleet (`fleet`)

### What the user sees
Every device's battery, storage, temperature and link quality in one place. Ring a lost phone.

### Capability
`fleet.read`, persistent, low risk.

### Message types
| Type | Class | Interval | Payload |
|---|---|---|---|
| `fleet.state` | CONTROL | on change, max 1/30 s | `FleetState` |
| `fleet.ring` | CONTROL | — | duration |
| `fleet.ringStop` | CONTROL | — | — |

```kotlin
@Serializable
data class FleetState(
    val batteryPct: Int?,
    val charging: Boolean?,
    val batteryTempC: Float?,
    val thermalStatus: String?,      // Android PowerManager.getCurrentThermalStatus
    val storageFreeBytes: Long,
    val storageTotalBytes: Long,
    val wifiSsid: String?,
    val wifiRssiDbm: Int?,
    val screenOn: Boolean,
    val uptimeMs: Long,
    val appVersion: String
)
```

**Send on change, not on a timer.** Battery percentage changes a few times an hour; polling it every 5 seconds is pure battery cost to report battery. Hook the platform's change broadcasts (`ACTION_BATTERY_CHANGED`, Windows `GetSystemPowerStatus` on a power-event notification) and send with a 30 s minimum interval.

### Ring (find my device)
Play at maximum volume on the `STREAM_ALARM` channel, which **bypasses silent and Do Not Disturb** — the entire point of the feature. Flash the torch. Stop on tap, or after 30 s.

> **Why this earns its place:** it costs about an afternoon and it is the feature people demo to their friends. Not every feature has to be hard.

### Thermal data serves the camera plugin
`thermalStatus` is consumed by the hardware bridge's thermal mitigation. Cross-plugin need goes through the event bus, never a direct call.

---

## 2. Handoff (`handoff`)

### What the user sees
Reading an article on the phone; the laptop Island offers "Continue from Pixel 6a". One click opens it.

### Capability
`handoff.read` (add to the catalogue in `capability-model.md`), persistent.

### How it works
Each device broadcasts a lightweight beacon describing what is in front of the user right now.

```kotlin
@Serializable
data class ActivityBeacon(
    val kind: BeaconKind,      // URL | FILE | TEXT_SELECTION | APP
    val title: String,
    val uri: String?,          // https://..., file://..., content://...
    val appPackage: String?,
    val ts: Long,
    val resumable: Boolean     // can the other side actually open this?
)
```

**Sources:**

| Platform | Source |
|---|---|
| Android | Share-sheet target (explicit, always works) + the foreground app package from the notification listener |
| Windows | Foreground window title + process; browser URL via a small browser extension 🔭 or UI Automation |

⚠️ **Privacy.** A continuous feed of what you are looking at is sensitive. Therefore:
- Off by default.
- A per-app block list.
- Beacons are **ephemeral** — never persisted, never in the audit log, discarded after 5 minutes.
- Easiest honest version: make the share sheet the primary mechanism. The user explicitly chooses to hand something off. Passive beaconing is the convenience layer, opt-in.

### Resumability
A `content://` URI from the phone is meaningless on the laptop. Mark `resumable=false` for anything the other platform cannot open, and offer "send as file" instead — which routes to the `files` plugin.

---

## 3. Automation rules (`rules`) — FR-10.6

### What the user sees
A plain-text rules file: when something happens, do something.

```toml
[[rule]]
name = "Mute PC when phone rings"
when = { event = "calls.state", filter = { direction = "INCOMING" } }
then = [ { action = "system.setVolume", device = "laptop", value = 0 } ]

[[rule]]
name = "Pull camera roll when I get home"
when = { event = "fleet.state", filter = { wifiSsid = "HomeNet", changed = true } }
then = [ { action = "files.pullFolder", from = "pixel", path = "DCIM/Camera", to = "D:/Photos" } ]

[[rule]]
name = "Warn on low tablet battery"
when = { event = "fleet.state", filter = { batteryPct = "<15", charging = false } }
then = [ { action = "notify.local", text = "Redmi Pad battery low" } ]
```

### Design
- The engine subscribes to **exactly the same event stream the UI uses**. No special access.
- Actions are **local API calls**. A rule can do precisely what the CLI can do, no more.
- Rules live in `~/.connect/rules.toml`. Edited by hand, reloaded on file change.
- A dry-run mode prints what would fire without firing.

> **Why reuse the event stream and the local API rather than giving rules their own hooks:** it guarantees the rule engine can never do something that is not also scriptable and testable from outside, and it means every new plugin becomes automatable for free the moment it emits events. This is the payoff of the discipline in `plugin-sdk.md`.

### Safety
| Guard | Rule |
|---|---|
| Rate limit | A rule fires at most once per 5 s unless configured otherwise |
| Loop detection | A rule whose action triggers its own condition is detected and disabled, with a log |
| Capability bound | A rule cannot exceed the capabilities already granted. No elevation. |
| Destructive actions | Any action that deletes requires `confirm = true` explicitly in the rule |

### Condition syntax
Keep it deliberately small: equality, numeric comparison (`"<15"`, `">80"`), `changed = true`, and `contains`. No expression language, no scripting.

If a user needs more than that, the correct answer is a shell script subscribing to the local API WebSocket — which is more powerful, fully sandboxed as a separate process, and does not require us to maintain an interpreter.

---

## Shared testing

| Test | Type | Pass condition |
|---|---|---|
| Fleet state on change only | unit | No `fleet.state` sent during 10 min of no change |
| Ring bypasses silent mode | manual | Audible with the phone on silent and DND |
| Thermal reaches the camera plugin via events | integration | Camera degrades on a simulated thermal event |
| Handoff via share sheet | manual | URL opens on the laptop |
| Non-resumable URI | unit | `resumable=false`; "send as file" offered |
| Beacons not persisted | security | DB scan after a session finds no beacon rows |
| Rule fires on event | integration | Volume rule works end to end |
| Rule rate limit | unit | Rapid events produce one action per 5 s |
| Rule loop | unit | Detected and disabled |
| Rule cannot exceed caps | security | Rule referencing an ungranted cap fails with a clear error |
| Dry run | unit | Prints, does not act |
| Rules reload on file change | integration | Edit takes effect within 2 s |

---

## Agent instructions

**Task:** implement `fleet`, `handoff` and `rules`.

**Acceptance criteria:**
- [ ] All twelve tests pass.
- [ ] `fleet` is event-driven; a code review confirms no polling timer for battery or storage.
- [ ] Handoff is off by default and beacons are provably not persisted.
- [ ] The rules engine uses only the public local API for its actions — verified by confirming it holds no direct plugin references.
- [ ] `connect rules --dry-run` and `connect rules --list` work.
- [ ] A rule referencing an ungranted capability fails loudly at load time, not silently at fire time.

**Do not:**
- Poll for fleet state.
- Persist activity beacons.
- Add an expression language or scripting to the rules engine.
- Give the rules engine privileged access that a CLI user does not have.
- Enable passive handoff beaconing by default.
