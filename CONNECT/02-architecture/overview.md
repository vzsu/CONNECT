# Architecture Overview

This is the map. Read it before any other technical document.

---

## The mental model in one paragraph

Every device runs the **same program**: a headless daemon. The daemon holds a transport (how bytes move), a session layer (who is trusted and what they may do), and a set of plugins (the actual features). All plugins talk through one typed message bus. A UI — the PC Island or the Android app — is a *client of the local daemon*, not part of it. There is no server. There is no master. One node is marked "admin" purely as a policy role, and that is a flag, not a different build.

---

## Layer diagram

```
┌──────────────────────────────────────────────────────────┐
│  UI LAYER                                                │
│  PC Island (Compose Desktop)  │  Android app (Compose)    │
│  CLI (connect ...)            │  Automation rules engine  │
│  ─ all of these are clients, none are privileged ─        │
└───────────────┬──────────────────────────────────────────┘
                │ loopback: HTTP + WebSocket (localhost only)
┌───────────────▼──────────────────────────────────────────┐
│  LOCAL API                                               │
│  REST for commands, WS for the event stream              │
│  Auth: a token file readable only by the OS user         │
└───────────────┬──────────────────────────────────────────┘
┌───────────────▼──────────────────────────────────────────┐
│  PLUGIN HOST                                             │
│  registry · capability check · message dispatch ·        │
│  version negotiation · per-plugin lifecycle              │
│                                                          │
│  [files] [clipboard] [input] [mirror] [notif] [media]    │
│  [camera] [sensors] [midi] [fleet] [handoff] ...         │
└───────────────┬──────────────────────────────────────────┘
┌───────────────▼──────────────────────────────────────────┐
│  SESSION LAYER                                           │
│  pairing · identity · capability grants · clock sync ·   │
│  audit log · per-peer state · outbox (offline queue)     │
└───────────────┬──────────────────────────────────────────┘
┌───────────────▼──────────────────────────────────────────┐
│  TRANSPORT                                               │
│  QUIC: 3 stream classes + datagrams                      │
│  Noise handshake · connection migration · pacing         │
└───────────────┬──────────────────────────────────────────┘
┌───────────────▼──────────────────────────────────────────┐
│  DISCOVERY                                               │
│  mDNS → Wi-Fi Direct → BLE → USB → (v2: VPS relay)       │
└──────────────────────────────────────────────────────────┘
```

Data flows **down** on send and **up** on receive. No layer skips a layer. A plugin never opens its own socket.

> **Why layers at all, when it's just one app?** Because the alternative — features reaching directly into sockets — means capability checks get bypassed, versioning becomes impossible, and you cannot write a test that exercises file transfer without a real network. With layers, you can swap the transport for an in-memory loopback and run the entire feature suite in a unit test in milliseconds. That single property is worth the ceremony.

---

## Module map (Gradle)

```
connect/
├── core/                  ← pure Kotlin, JVM + Android. NO platform APIs.
│   ├── envelope/          message types, serialization, versioning
│   ├── session/           pairing, caps, clock, audit
│   ├── transport/         QUIC abstraction + in-memory test transport
│   ├── discovery/         interfaces only; impls are per-platform
│   └── plugin/            PluginHost, Plugin interface, registry
│
├── plugins/               ← one Gradle module per plugin, all depend on core only
│   ├── files/
│   ├── clipboard/
│   ├── input/
│   └── ...
│
├── daemon/                ← headless runner. core + plugins + local API (Ktor)
│
├── platform-android/      ← Android implementations of core interfaces
│   ├── privilege/         PrivilegeProvider: NONE / SHIZUKU / ROOT
│   ├── discovery/         NsdManager, Wi-Fi Direct, BLE
│   └── service/           the foreground service that hosts the daemon
│
├── platform-windows/      ← JVM-on-Windows implementations
│   ├── input/             SendInput via JNA
│   ├── shell/             context menu integration
│   └── native/            C++ bits: virtual camera (v1), drivers (v2)
│
├── ui-android/            ← Compose. Depends on daemon via local API ONLY.
├── ui-desktop/            ← Compose Desktop Island. Same rule.
├── ui-tokens/             ← design tokens + shared components
└── cli/                   ← thin wrapper over the local API
```

### Dependency rules — enforce these in the build, not by discipline

| Rule | Enforcement |
|---|---|
| `core` must not depend on anything Android- or Windows-specific | `core` is a `kotlin("jvm")` module with no Android plugin applied. It physically cannot import `android.*`. |
| Plugins depend on `core` only — never on each other | Gradle dependency check in CI |
| UI modules must not depend on `core`, `daemon` or plugins | UI talks to the daemon over the local API, same as the CLI does. If the UI can reach into the daemon directly, the local API will rot and headless mode will break. |
| `platform-*` modules implement interfaces declared in `core` | Dependency inversion |

> **Why forbid the UI from importing core?** It is tempting and it is a trap. The moment the Island calls a plugin function directly, that code path is untested by the CLI, the headless daemon diverges, and your agent-scripting story dies. Forcing the UI through the same API as everything else means the API is exercised constantly and stays honest.

---

## The three stream classes

Every message declares a class. This is the entire QoS story.

| Class | Reliability | Examples | Rule |
|---|---|---|---|
| `REALTIME` | **Unreliable datagram** | cursor position, key events, sensor samples, audio frames | Never retransmitted. Stale data is dropped, never queued. Highest scheduling priority. |
| `CONTROL` | Reliable, own QUIC stream | pairing, capability grants, clipboard, notifications, media state, transfer handshakes | Small, must arrive, must arrive soon. |
| `BULK` | Reliable, own QUIC stream, rate-capped | file chunks, mirror video, log sync | Explicitly throttled below link capacity to protect the other two. |

See `03-transport/quic-streams-qos.md` for the scheduler.

---

## Threading model

| Context | Used for |
|---|---|
| `Dispatchers.IO` pool | disk, socket reads/writes |
| A single-threaded `realtimeDispatcher` | the input hot path only — no allocation-heavy work, no logging on this thread |
| `Dispatchers.Default` | hashing, compression, encode/decode |
| Plugin coroutine scope | each plugin gets a `CoroutineScope` tied to its lifecycle; cancelling the plugin cancels all its work |

**Rule:** nothing on the realtime path may allocate in a loop, take a lock that bulk code also takes, or log at anything above `WARN`. GC pauses and lock contention are invisible in a demo and fatal in NFR-2.

---

## State and persistence

| What | Where | Why |
|---|---|---|
| Paired devices, keys | OS secure store — Android Keystore, Windows DPAPI | Never in plain config |
| Capability grants | SQLite (`caps` table), signed by admin key | Needs queries and history |
| Transfer manifests | SQLite, on the **receiver** | Resume state belongs to whoever touched the disk |
| Clipboard history | SQLite, size-capped ring | |
| Audit log | SQLite, append-only | |
| User settings, edge layout, keymaps, automation rules | **Plain TOML** at `~/.connect/` | FR-10.4 — must be diffable and git-trackable |

> **Why split SQLite and TOML?** Things the user edits by hand go in TOML. Things the program manages go in SQLite. Mixing them produces a config file the program rewrites and destroys the user's comments, which is infuriating.

---

## Startup sequence

Both platforms, same order:

1. Load identity keypair from secure store; generate on first run.
2. Load config from TOML.
3. Open SQLite, run migrations.
4. Start local API on loopback; write the auth token to a user-only-readable file.
5. Start plugin host; register plugins; each declares caps + message types.
6. Start transport, listening.
7. Start discovery; announce.
8. For each known peer, attempt connection with backoff.
9. Signal `READY` on the event stream. UI, which has been polling, attaches.

**The daemon must reach step 9 even with zero network.** Offline is a normal state, not an error.

---

## Failure philosophy

| Principle | Meaning |
|---|---|
| **Degrade, never crash** | A plugin throwing must not take the daemon down. Plugin host catches, logs, marks the plugin unhealthy, surfaces it. |
| **Unknown is ignorable** | An unrecognised message type is logged and dropped, never fatal. This is what lets an old phone talk to a new laptop. |
| **The receiver is the authority** | On any resumable operation, the party that wrote to disk decides where to resume from. |
| **Surface the degradation** | If clipboard is in edge-cross-only mode because Shizuku isn't running, the Island says so. Silent half-working is worse than visibly limited. |

---

## Agent instructions

**Task:** create the Gradle multi-module skeleton exactly as laid out in the module map, with the dependency rules enforced.

**Acceptance criteria:**
- [ ] `./gradlew build` succeeds with all modules present and empty.
- [ ] `core` has no Android dependency; adding `import android.content.Context` to a file in `core` fails compilation.
- [ ] A CI check (or a Gradle task `checkModuleBoundaries`) fails the build if `ui-android` or `ui-desktop` declares a dependency on `core`, `daemon`, or any `plugins:*` module.
- [ ] A plugin module declaring a dependency on another plugin module fails the build.
- [ ] `daemon` produces a runnable JAR that starts, reaches `READY`, and serves the local API with zero plugins registered.

**Do not:**
- Add any feature logic. This task is structure only.
- Add a dependency-injection framework. Manual constructor wiring until the module count makes it painful; revisit with an ADR then.
- Collapse `core` and `daemon` into one module "for simplicity". The split is the point.
