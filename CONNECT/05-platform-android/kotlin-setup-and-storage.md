# Android Project Setup and Storage

**Phase:** 0–1
**Lives in:** `platform-android/`, `ui-android/`

---

## Toolchain

| Item | Value | Note |
|---|---|---|
| Language | Kotlin, no Java | |
| `minSdk` | **26** (Android 8.0) | Below this, foreground services and `android.media.midi` behave differently enough to double the testing surface for devices nobody in the fleet has |
| `targetSdk` | Latest stable | ⚠️ **Must** be current — foreground service types, projection rules and permission behaviour are all gated on it, and targeting an old SDK to dodge restrictions is a trap that breaks on the next OS update |
| `compileSdk` | Latest | |
| Build | Gradle, Kotlin DSL, version catalogs | |
| UI | Jetpack Compose + Material 3, with CONNECT tokens overriding the theme | |
| Async | Coroutines + Flow | |
| DB | SQLDelight | Same schema as the desktop daemon — that is the point |
| Serialization | `kotlinx.serialization` (CBOR) | |
| DI | Manual constructor injection | Revisit with an ADR if it becomes painful |

**Why `minSdk 26` and not lower:** every SDK level below the floor is a separate behavioural variant to test, and the reference fleet has nothing below 12. Supporting Android 7 would mean testing a foreground-service model that no longer exists on any device in use here.

---

## Module layout

```
platform-android/
├── service/      ConnectService, locks, boot receiver, watchdog, OEM guide
├── privilege/    PrivilegeProvider implementations
├── discovery/    NsdManager, multicast
├── storage/      SAF handling, SQLDelight driver
├── capture/      MediaProjection, CameraX, AudioRecord
├── input/        injection via PrivilegeProvider
└── hardware/     MIDI, USB serial, sensors

ui-android/
├── island/       the Android continuity surface
├── devices/      device list, pairing, capability matrix
├── transfers/    queue UI
├── settings/     layout editor, OEM onboarding, config
└── theme/        tokens from ui-tokens
```

`ui-android` talks to the daemon **through the local API over loopback**, exactly as the desktop Island does. Even though they are in the same process on Android, going through the API keeps the contract honest and keeps headless mode real.

> **This feels wasteful and is not.** Yes, it means serializing through loopback HTTP inside one process. The cost is microseconds on a path that is not latency-critical. The benefit is that the API can never silently fall behind what the UI needs, which is the failure mode that kills headless and scripting support in projects like this.

---

## Scoped storage — the thing that trips everyone

Android 10+ removed free filesystem access. There is no `/sdcard/Download` you can just write to.

### The rules

| Need | Mechanism |
|---|---|
| Write received files where the user wants | **SAF tree URI**, picked once, persisted |
| Read a file the user picked to send | `ACTION_OPEN_DOCUMENT`, one-shot URI |
| Receive via share sheet | `ACTION_SEND` intent filter, URI in the intent |
| App's own data (manifests, cache, DB) | `context.filesDir` — no permission needed |

### Persisting the destination tree

```kotlin
// Once, during setup.
val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
// On result:
contentResolver.takePersistableUriPermission(
    uri,
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
)
prefs.destinationTree = uri.toString()
```

⚠️ **A persisted URI can become invalid**: the user revokes it in settings, the SD card is removed, the folder is deleted, or an OS update invalidates it. Every write must handle `SecurityException` and `FileNotFoundException` and prompt the user to re-pick, rather than failing the transfer with an opaque error.

```kotlin
suspend fun openForWrite(name: String): Result<OutputStream> = runCatching {
    val tree = DocumentFile.fromTreeUri(ctx, Uri.parse(prefs.destinationTree))
        ?: throw DestinationUnavailable("No destination folder set")
    if (!tree.canWrite()) throw DestinationUnavailable("Folder is no longer writable")
    val doc = tree.createFile(mimeFor(name), name)
        ?: throw DestinationUnavailable("Couldn't create file")
    ctx.contentResolver.openOutputStream(doc.uri, "w")!!
}
```

### `.part` files and SAF

SAF has no rename-in-place guarantee across providers. Two options:

| Option | Trade-off |
|---|---|
| Write `.part` in `filesDir`, copy to the SAF tree on completion | Safe, but needs double the disk space and a full copy at the end |
| Write `.part` directly in the SAF tree, rename via `DocumentsContract.renameDocument` | No copy, but rename support varies by provider ⚠️ |

✅ **Decision:** try rename-in-tree; on failure, fall back to copy. Detect once per destination and cache the result, rather than discovering it at the end of a 10 GB transfer.

### Random access writes

File transfer writes chunks at arbitrary offsets. `openOutputStream` is sequential.

Use `contentResolver.openFileDescriptor(uri, "rw")` → `FileChannel` for positioned writes. ⚠️ Not every `DocumentsProvider` supports `"rw"` mode — notably some cloud-backed providers. Detect at destination-selection time and warn the user that a given folder does not support resumable transfers, instead of discovering it mid-transfer.

---

## Permission requests — ask at the right moment

Never a wall of permission dialogs at first launch.

| Permission | Ask when | Explain |
|---|---|---|
| `POST_NOTIFICATIONS` | First launch | "CONNECT shows a notification while connected" |
| Destination folder (SAF) | First file received, or in setup | "Where should files land?" |
| Notification listener | Enabling notification mirroring | "To show your phone's notifications on your laptop" |
| `CAMERA` | First webcam use | |
| `RECORD_AUDIO` | First mic use | |
| `READ_PHONE_STATE`, `ANSWER_PHONE_CALLS` | Enabling call mirroring | |
| `SYSTEM_ALERT_WINDOW` | Enabling mirror or drag-and-drop | "To show the drop target and to start screen sharing" |
| Battery exemption | After first successful pairing | "To stay connected when the screen is off" |
| OEM autostart | After first pairing, on affected devices | The checklist from `foreground-service.md` |

> **The pattern: request in context, immediately after the user has asked for the thing that needs it.** A permission requested one second after the user tapped "Mirror my screen" is granted. The same permission in a first-launch queue is denied, and then the feature looks broken forever.

---

## Database

SQLDelight, with `.sq` files **shared between Android and desktop**. One schema, one set of generated queries, two drivers (`AndroidSqliteDriver`, `JdbcSqliteDriver`).

Migrations are versioned and tested in both directions. A migration that works on desktop and fails on Android is exactly the class of bug the shared schema exists to prevent — so run the migration tests on both.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| SAF write to a user-picked tree | integration | File lands in the right place |
| SAF URI revoked | chaos | Clear prompt to re-pick; no crash; transfer state preserved |
| Random-access write support detection | unit | Correct result for a local tree and for a provider that lacks `"rw"` |
| Rename-vs-copy fallback | integration | Both paths produce a correct final file |
| Share-sheet receive | manual | File arrives |
| Permission flow | manual | Every permission requested in context, none at first launch |
| DB migration | unit | Runs on both Android and desktop drivers |
| `minSdk` 26 device | manual | 🔭 If no such device is available, state that it is untested |

---

## Agent instructions

**Task:** set up the Android project, implement SAF storage handling, the SQLDelight driver, and the in-context permission flow.

**Acceptance criteria:**
- [ ] All eight tests pass or are explicitly marked untested with a reason.
- [ ] `ui-android` reaches the daemon only through the local API — verified by the module-boundary build check.
- [ ] Random-access write capability is detected **at destination-selection time**, and the user is warned if a chosen folder cannot support resumable transfers.
- [ ] SAF URI revocation is handled everywhere a write occurs, with a re-pick prompt.
- [ ] No permission is requested at first launch except `POST_NOTIFICATIONS`.
- [ ] The SQLDelight `.sq` files live in a shared module and are compiled by both platforms.

**Do not:**
- Request `MANAGE_EXTERNAL_STORAGE`. It is a near-automatic Play rejection and, more importantly, it is not needed.
- Lower `targetSdk` to avoid a restriction.
- Assume any SAF provider supports `"rw"` or rename.
- Queue permission requests at launch.
- Let `ui-android` import `core` or a plugin module.
