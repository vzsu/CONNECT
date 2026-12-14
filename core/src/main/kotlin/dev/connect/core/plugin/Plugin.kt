package dev.connect.core.plugin

import dev.connect.core.config.ConfigSection
import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.Privilege
import dev.connect.core.envelope.StreamClass
import dev.connect.core.session.clock.SyncedClock
import dev.connect.core.storage.Db
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/** 02-architecture/plugin-sdk.md. Built-in plugins are not special: they implement exactly this. */
interface Plugin {
    val decl: PluginDecl

    /** Message type → capability required. Every type in `sends` ∪ `receives` must appear. */
    val typeCaps: Map<String, String>

    /**
     * Types that carry the sender's own state to a peer entitled to read it (`media.state`, `fleet.state`).
     * capability-model.md expresses a cap from the device it is granted *over*, so for these the **receiver** must hold
     * the cap over the **sender** — the reverse of every other type, where the sender must hold the cap over the
     * receiver (`file.recv` for an offer, `media.control` for a play command). The host applies the direction; a
     * plugin never checks a grant itself.
     */
    val reportTypes: Set<String> get() = emptySet()

    suspend fun onStart(ctx: PluginContext)
    suspend fun onPeerUp(peer: PeerHandle)
    /** Clean up per-peer state; do NOT discard resumable progress. */
    suspend fun onPeerDown(peer: NodeId, reason: DownReason)
    suspend fun handle(peer: PeerHandle, env: Envelope)
    suspend fun onStop()

    /**
     * A grant between us and [peer] changed mid-session (matrix edit, revocation, expiry, admin sync). [peer] carries
     * the caps as they are now. capability-model.md: a revoked cap stops the operation cleanly, keeping its state.
     */
    suspend fun onCapsChanged(peer: PeerHandle) {}

    /** Snapshot contribution for `GET /v1/state` (the UI is snapshot + events). */
    fun state(): JsonElement? = null

    /** Local API commands addressed to this plugin (`POST /v1/plugins/{id}/{command}`). */
    suspend fun command(name: String, args: JsonObject): JsonElement? = null
}

enum class DownReason { CLOSED, TIMEOUT, ERROR, REVOKED, SHUTDOWN }

data class PluginContext(
    val selfId: NodeId,
    val scope: CoroutineScope,
    /** Sends through the host: capability-checked outbound, routed by class. `null` peer = all permitted peers. */
    val send: suspend (NodeId?, Envelope) -> Unit,
    val storage: PluginStorage,
    val config: ConfigSection,
    val events: EventEmitter,
    val clock: SyncedClock,
    val privilege: PrivilegeProvider,
    val log: Logger,
    /** Builds an envelope with id, from, seq and ts filled in. */
    val envelope: (type: String, cap: String, cls: StreamClass, payload: ByteArray, to: NodeId?, corr: String?) -> Envelope,
    /** Currently up peers on which this plugin is active. */
    val peers: () -> List<PeerHandle>,
    /** Asks the local user (via UI/CLI) a yes/no question. False on timeout. */
    val ask: suspend (topic: String, data: JsonObject) -> Boolean,
    /** True for a paired peer that doesn't need re-pairing, connected or not — work may be queued for it. */
    val isPaired: (NodeId) -> Boolean = { true },
    /**
     * Report [PluginHealth.Ok] or [PluginHealth.Degraded] (an OS permission was withdrawn, a platform API is missing).
     * `Failed` is the host's verdict alone and is ignored here.
     */
    val reportHealth: (PluginHealth) -> Unit = {},
)

@Serializable
data class LinkStats(val rttMicros: Long = 0, val lossRate: Double = 0.0, val bandwidthBps: Long = 0, val path: String = "")

data class PeerHandle(
    val id: NodeId,
    val displayName: String,
    val platform: Platform,
    /** What THIS peer may do to US. */
    val caps: Set<String>,
    /** What WE may do to THEM. */
    val ourCaps: Set<String>,
    val link: LinkStats,
    val privilege: Privilege = Privilege.NONE,
)

interface PluginStorage {
    /** Namespaced: a separate SQLite database per plugin. */
    val db: Db
    /** Namespaced directory for blobs. */
    val dir: Path
    suspend fun <T> transaction(block: suspend () -> T): T
}

fun interface EventEmitter {
    fun emit(topic: String, data: JsonElement)
}

interface Logger {
    fun debug(msg: String)
    fun info(msg: String)
    fun warn(msg: String, t: Throwable? = null)
    fun error(msg: String, t: Throwable? = null)
}

sealed class PluginHealth {
    data object Ok : PluginHealth()
    data class Degraded(val reason: String) : PluginHealth()
    data class Failed(val error: String) : PluginHealth()

    val label: String get() = when (this) { Ok -> "ok"; is Degraded -> "degraded"; is Failed -> "failed" }
    val detail: String? get() = when (this) { Ok -> null; is Degraded -> reason; is Failed -> error }
}

/**
 * How much power we have on this device (05-platform-android/privilege-provider.md). Every method returns a
 * [Result]; a privileged failure never throws into plugin code. There is deliberately no generic exec method.
 */
interface PrivilegeProvider {
    val level: StateFlow<Privilege>

    /** Absolute pointer position in device pixels. */
    suspend fun injectMotion(x: Int, y: Int, action: Int): Result<Unit>
    suspend fun injectKey(keyCode: Int, down: Boolean, metaState: Int): Result<Unit>
    suspend fun injectScroll(dx: Float, dy: Float): Result<Unit>
    suspend fun readClipboard(): Result<String?>

    /** Screen geometry used to denormalize 0..1 coordinates. */
    fun screenSize(): Pair<Int, Int>
}

/** Desktop and the `NONE` Android level: nothing privileged is available. */
open class NoPrivilege(private val size: Pair<Int, Int> = 1920 to 1080) : PrivilegeProvider {
    override val level: StateFlow<Privilege> = kotlinx.coroutines.flow.MutableStateFlow(Privilege.NONE)
    private fun <T> unavailable(): Result<T> = Result.failure(UnsupportedOperationException("needs Shizuku"))
    override suspend fun injectMotion(x: Int, y: Int, action: Int) = unavailable<Unit>()
    override suspend fun injectKey(keyCode: Int, down: Boolean, metaState: Int) = unavailable<Unit>()
    override suspend fun injectScroll(dx: Float, dy: Float) = unavailable<Unit>()
    override suspend fun readClipboard() = unavailable<String?>()
    override fun screenSize() = size
}

object ConsoleLogger {
    fun named(name: String, debug: Boolean = System.getProperty("connect.log.debug") == "true"): Logger = object : Logger {
        private fun out(level: String, msg: String, t: Throwable?) {
            System.err.println("${java.time.LocalTime.now()} $level [$name] $msg")
            t?.printStackTrace()
        }
        override fun debug(msg: String) { if (debug) out("D", msg, null) }
        override fun info(msg: String) = out("I", msg, null)
        override fun warn(msg: String, t: Throwable?) = out("W", msg, t)
        override fun error(msg: String, t: Throwable?) = out("E", msg, t)
    }
}
