# Plugin SDK

FR-10.1. Every feature is a plugin. The built-in ones are not special — they use exactly this interface.

---

## The interface

```kotlin
interface Plugin {
    val decl: PluginDecl

    /** Called once when the host starts. Register anything long-lived here. */
    suspend fun onStart(ctx: PluginContext)

    /** A peer session became usable. Plugin is active only if both ends declared it. */
    suspend fun onPeerUp(peer: PeerHandle)

    /** Session gone. Clean up per-peer state; do NOT discard resumable progress. */
    suspend fun onPeerDown(peer: NodeId, reason: DownReason)

    /** An inbound message of a type this plugin declared in `receives`. */
    suspend fun handle(peer: PeerHandle, env: Envelope)

    /** Host shutting down. */
    suspend fun onStop()
}

data class PluginContext(
    val selfId: NodeId,
    val scope: CoroutineScope,        // cancelled when the plugin stops
    val send: suspend (NodeId?, Envelope) -> Unit,
    val storage: PluginStorage,       // namespaced SQLite + file dir
    val config: TomlTable,            // this plugin's section of config.toml
    val events: EventEmitter,         // pushes to local API subscribers
    val clock: SyncedClock,
    val privilege: PrivilegeProvider, // NONE on desktop; real on Android
    val log: Logger
)

data class PeerHandle(
    val id: NodeId,
    val displayName: String,
    val platform: Platform,
    val caps: Set<String>,            // what THIS peer may do to US
    val ourCaps: Set<String>,         // what WE may do to THEM
    val link: LinkStats               // rtt, loss, bandwidth estimate
)
```

---

## Writing a plugin — minimal complete example

```kotlin
class PingPlugin : Plugin {
    override val decl = PluginDecl(
        id = "ping",
        version = 1,
        sends = listOf("ping.req", "ping.pong"),
        receives = listOf("ping.req", "ping.pong"),
        requiresPrivilege = Privilege.NONE
    )

    private lateinit var ctx: PluginContext

    override suspend fun onStart(ctx: PluginContext) { this.ctx = ctx }

    override suspend fun onPeerUp(peer: PeerHandle) {
        ctx.scope.launch {
            while (isActive) {
                ctx.send(peer.id, envelope(
                    type = "ping.req",
                    cap  = "fleet.read",
                    cls  = StreamClass.CONTROL,
                    payload = Cbor.encodeToByteArray(PingBody(ctx.clock.nowMicros()))
                ))
                delay(5_000)
            }
        }
    }

    override suspend fun handle(peer: PeerHandle, env: Envelope) {
        when (env.type) {
            "ping.req" -> ctx.send(peer.id, envelope(
                type = "ping.pong", cap = "fleet.read",
                cls = StreamClass.CONTROL, corr = env.id,
                payload = env.payload
            ))
            "ping.pong" -> {
                val sent = Cbor.decodeFromByteArray<PingBody>(env.payload).t
                ctx.events.emit("ping.rtt", mapOf(
                    "peer" to peer.id, "rttMicros" to (ctx.clock.nowMicros() - sent)
                ))
            }
        }
    }

    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) {}
    override suspend fun onStop() {}
}
```

That is the whole contract. Registration is one line in the daemon.

---

## Rules every plugin must obey

| Rule | Reason |
|---|---|
| Never open a socket | Transport is the host's job. A plugin with its own socket bypasses QoS, caps and audit. |
| Never check capabilities | Host does it. See `capability-model.md`. |
| Never touch another plugin's storage | `PluginStorage` is namespaced. Cross-plugin needs go through events. |
| Never block on `ctx.scope` | Everything is suspending. A blocking call stalls the dispatcher. |
| Never assume a peer supports you | `onPeerUp` only fires if both declared the plugin, but caps can still be revoked mid-session. Handle rejection. |
| Realtime senders must not allocate per message | Reuse buffers. See the hot-path rule in `overview.md`. |
| Declare `requiresPrivilege` honestly | The UI uses it to explain why a plugin is inactive. |
| Survive `onPeerDown` without losing resumable state | A transfer must resume, not restart. |

---

## Plugin storage

```kotlin
interface PluginStorage {
    val db: SqlDriver        // namespaced: tables prefixed with plugin id
    val dir: Path            // namespaced directory for blobs
    suspend fun <T> transaction(block: suspend () -> T): T
}
```

Schema migrations are per-plugin, versioned, and run at plugin start. A plugin that cannot migrate reports unhealthy and does not activate — it does not delete the user's data to recover.

---

## Events and the local API

`ctx.events.emit(topic, data)` pushes to every local-API WebSocket subscriber. This is how the UI learns anything.

**Topic convention:** `<plugin>.<event>` — `files.progress`, `clip.changed`, `input.crossed`.

**Rule:** the UI must be reconstructable from events plus one `GET /state` snapshot. If the UI needs to poll a plugin for something no event carries, the plugin is missing an event.

> **Why insist on this:** it forces the daemon to be the single source of truth, means two UIs (Island and CLI) stay consistent for free, and makes the automation rule engine (FR-10.6) trivial — rules subscribe to exactly the same event stream.

---

## Health and failure

```kotlin
sealed class PluginHealth {
    object Ok : PluginHealth()
    data class Degraded(val reason: String) : PluginHealth()
    data class Failed(val error: String) : PluginHealth()
}
```

- An exception out of `handle()` is caught by the host, logged, counted. Three failures in 60 s → `Failed`, plugin deactivated, event emitted, UI shows it.
- A `Failed` plugin can be restarted from the UI or CLI without restarting the daemon.
- **A plugin must never be able to crash the daemon.** This is tested explicitly with a `ChaosPlugin` that throws on every message.

---

## Third-party plugins

v1 ships plugins compiled in. A dynamic plugin loader is 🔭 deferred — it needs a sandbox and a signing story, and until those exist, loading arbitrary JARs with full daemon privileges is a vulnerability wearing a feature's clothes.

What v1 *does* give the owner is more useful day to day: the local API + CLI (FR-10.2/10.3) let external scripts do anything a plugin can do, from any language, with no sandbox risk because they are separate processes authenticating with a token.

---

## Agent instructions

**Task:** implement `core/plugin` — `Plugin`, `PluginDecl`, `PluginContext`, `PeerHandle`, `PluginHost` (registration, type→cap table construction, dispatch, health tracking, restart), `PluginStorage`, and `EventEmitter`. Include `PingPlugin` above as a reference implementation and `ChaosPlugin` as a test fixture.

**Acceptance criteria:**
- [ ] Two daemons over `LoopbackTransport` exchange ping/pong and report an RTT.
- [ ] Registering two plugins that declare the same `type` in `sends` fails at startup with a clear error.
- [ ] A type declared in `receives` by no plugin is dropped with a DEBUG log, not an exception.
- [ ] `ChaosPlugin` throwing on every message marks it `Failed` after 3 failures in 60 s; the daemon stays up; `PingPlugin` keeps working.
- [ ] A failed plugin restarts via the local API without a daemon restart.
- [ ] `PluginStorage` isolation: plugin A cannot see plugin B's tables (verified by a test attempting it).
- [ ] Cancelling a plugin's scope cancels its launched coroutines within 100 ms.

**Do not:**
- Add dynamic JAR loading.
- Give plugins direct transport access.
- Let a plugin register for a `session.*`, `cap.*`, `clock.*` or `audit.*` type.
