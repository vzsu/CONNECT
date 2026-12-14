package dev.connect.plugins.fleet

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** fleet-handoff-rules.md §1. */
@Serializable
data class FleetState(
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val batteryTempC: Float? = null,
    val thermalStatus: String? = null,
    val storageFreeBytes: Long = 0,
    val storageTotalBytes: Long = 0,
    val wifiSsid: String? = null,
    val wifiRssiDbm: Int? = null,
    val screenOn: Boolean = true,
    val uptimeMs: Long = 0,
    val appVersion: String = "",
)

@Serializable
internal data class Ring(val durationMs: Long)

/**
 * The platform's view of this device. **Event driven**: [state] changes when the OS says something changed
 * (ACTION_BATTERY_CHANGED, a power-event notification) — never because a timer fired.
 */
interface FleetProbe {
    val state: StateFlow<FleetState>
    /** Find-my-device: alarm stream (bypasses silent/DND) and torch on Android. Stops on [stopRing] or after [durationMs]. */
    fun ring(durationMs: Long)
    fun stopRing()
}

/** Desktop default: storage from the filesystem, no battery, ring surfaces as an event the Island turns into a sound. */
class StaticFleetProbe(initial: FleetState, private val onRing: (Boolean) -> Unit = {}) : FleetProbe {
    override val state = kotlinx.coroutines.flow.MutableStateFlow(initial)
    override fun ring(durationMs: Long) = onRing(true)
    override fun stopRing() = onRing(false)
}

class FleetPlugin(private val probe: FleetProbe) : Plugin {
    override val decl = PluginDecl(id = ID, version = 1, sends = TYPES, receives = TYPES)
    override val typeCaps = TYPES.associateWith { CAP }
    /** Our battery/storage going to a peer is a report: the peer must hold `fleet.read` over us, not the reverse. */
    override val reportTypes = setOf(STATE)

    private lateinit var ctx: PluginContext
    private val remote = ConcurrentHashMap<NodeId, FleetState>()
    private var watcher: Job? = null
    // Monotonic: on the wall clock, a step back of an hour would hold the next update for an hour.
    @Volatile private var lastSentNanos = Long.MIN_VALUE / 2
    @Volatile private var pending: Job? = null

    override suspend fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        watcher = ctx.scope.launch { probe.state.collect { publish() } }
    }

    override suspend fun onStop() { watcher?.cancel(); probe.stopRing() }

    override suspend fun onPeerUp(peer: PeerHandle) {
        // A new session gets the current state immediately — it is not a "change" the rate limit should hold back.
        ctx.send(peer.id, ctx.envelope(STATE, CAP, StreamClass.CONTROL, Wire.body(probe.state.value), peer.id, null))
    }

    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) {}

    /** On change, at most once per 30 s; a change inside the window is sent when the window closes (latest wins). */
    private fun publish() {
        val now = System.nanoTime()
        val wait = MIN_INTERVAL_MS - (now - lastSentNanos) / 1_000_000
        if (wait <= 0) { lastSentNanos = now; broadcast(); return }
        if (pending?.isActive == true) return
        pending = ctx.scope.launch { delay(wait); lastSentNanos = System.nanoTime(); broadcast() }
    }

    private fun broadcast() {
        val body = Wire.body(probe.state.value)
        ctx.events.emit("fleet.self", Json.encodeToJsonElement(probe.state.value))
        ctx.scope.launch { runCatching { ctx.send(null, ctx.envelope(STATE, CAP, StreamClass.CONTROL, body, null, null)) } }
    }

    override suspend fun handle(peer: PeerHandle, env: Envelope) {
        when (env.type) {
            STATE -> {
                val s = Wire.read<FleetState>(env.payload)
                remote[peer.id] = s
                ctx.events.emit("fleet.state", buildJsonObject { put("peer", peer.id); put("state", Json.encodeToJsonElement(s)) })
            }
            RING -> {
                val d = Wire.read<Ring>(env.payload).durationMs.coerceIn(1000, MAX_RING_MS)
                probe.ring(d)
                ctx.events.emit("fleet.ring", buildJsonObject { put("from", peer.id); put("durationMs", d) })
            }
            RING_STOP -> { probe.stopRing(); ctx.events.emit("fleet.ringStop", buildJsonObject { put("from", peer.id) }) }
        }
    }

    fun stateOf(peer: NodeId): FleetState? = remote[peer]

    suspend fun ring(peer: NodeId, durationMs: Long = MAX_RING_MS) =
        ctx.send(peer, ctx.envelope(RING, CAP, StreamClass.CONTROL, Wire.body(Ring(durationMs)), peer, null))

    suspend fun stopRing(peer: NodeId) =
        ctx.send(peer, ctx.envelope(RING_STOP, CAP, StreamClass.CONTROL, ByteArray(0), peer, null))

    override fun state(): JsonElement = buildJsonObject {
        put("self", Json.encodeToJsonElement(probe.state.value))
        put("peers", buildJsonObject { remote.forEach { (k, v) -> put(k, Json.encodeToJsonElement(v)) } })
    }

    override suspend fun command(name: String, args: JsonObject): JsonElement? {
        val peer = args["peer"]?.jsonPrimitive?.content
        return when (name) {
            "ring" -> { ring(peer ?: error("peer required"), args["durationMs"]?.jsonPrimitive?.int?.toLong() ?: MAX_RING_MS); null }
            "ringStop" -> { stopRing(peer ?: error("peer required")); null }
            else -> error("unknown command $name")
        }
    }

    companion object {
        const val ID = "fleet"
        const val STATE = "fleet.state"
        const val RING = "fleet.ring"
        const val RING_STOP = "fleet.ringStop"
        const val CAP = "fleet.read"
        val TYPES = listOf(STATE, RING, RING_STOP)
        const val MIN_INTERVAL_MS = 30_000L
        const val MAX_RING_MS = 30_000L
    }
}
