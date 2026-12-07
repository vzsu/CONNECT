package dev.connect.plugins.ping

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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

@Serializable
internal data class PingBody(val t: Long, val n: Int)

/** Result of `connect latency` — application-level round trips over the CONTROL class, as the user's actions see them. */
@Serializable
data class LatencyReport(
    val peer: String,
    val samples: Int,
    val lost: Int,
    val p50Micros: Long,
    val p95Micros: Long,
    val p99Micros: Long,
    val maxMicros: Long,
    val minMicros: Long,
)

/**
 * The plugin-sdk.md example plugin, made useful: on-demand round-trip measurement for `connect latency` and
 * `GET /v1/stats/latency`. It does not ping on a timer — the transport already probes RTT, and a phone should not
 * wake its radio every five seconds for a number nobody is looking at.
 */
class PingPlugin : Plugin {
    override val decl = PluginDecl(id = ID, version = 1, sends = listOf(REQ, PONG), receives = listOf(REQ, PONG))
    override val typeCaps = mapOf(REQ to CAP, PONG to CAP)

    private lateinit var ctx: PluginContext
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Long>>()
    private val last = ConcurrentHashMap<NodeId, LatencyReport>()

    override suspend fun onStart(ctx: PluginContext) { this.ctx = ctx }
    override suspend fun onPeerUp(peer: PeerHandle) {}
    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) {
        waiting.keys.filter { it.startsWith("$peer/") }.forEach { waiting.remove(it)?.cancel() }
    }
    override suspend fun onStop() {}

    override suspend fun handle(peer: PeerHandle, env: Envelope) {
        when (env.type) {
            REQ -> ctx.send(peer.id, ctx.envelope(PONG, CAP, StreamClass.CONTROL, env.payload, peer.id, env.id))
            PONG -> {
                val body = Wire.read<PingBody>(env.payload)
                waiting.remove("${peer.id}/${body.n}")?.complete(ctx.clock.nowMicros() - body.t)
            }
        }
    }

    /** Sends [count] pings [intervalMs] apart and reports the distribution. Lost = no pong within 2 s. */
    suspend fun measure(peer: NodeId, count: Int = 20, intervalMs: Long = 100): LatencyReport {
        val rtts = ArrayList<Long>(count)
        var lost = 0
        repeat(count) { n ->
            val key = "$peer/$n"
            val d = CompletableDeferred<Long>().also { waiting[key] = it }
            ctx.send(peer, ctx.envelope(REQ, CAP, StreamClass.CONTROL, Wire.body(PingBody(ctx.clock.nowMicros(), n)), peer, null))
            val rtt = withTimeoutOrNull(2000) { d.await() }
            waiting.remove(key)
            if (rtt == null) lost++ else rtts += rtt
            if (n < count - 1) delay(intervalMs)
        }
        val report = summarize(peer, rtts, lost)
        last[peer] = report
        ctx.events.emit("ping.rtt", Json.encodeToJsonElement(report))
        return report
    }

    override fun state(): JsonElement = Json.encodeToJsonElement(last.values.toList())

    override suspend fun command(name: String, args: JsonObject): JsonElement? = when (name) {
        "measure" -> {
            val peer = args["peer"]?.jsonPrimitive?.content ?: error("peer required")
            val count = args["count"]?.jsonPrimitive?.int ?: 20
            val interval = args["intervalMs"]?.jsonPrimitive?.int?.toLong() ?: 100
            Json.encodeToJsonElement(measure(peer, count.coerceIn(1, 10_000), interval.coerceIn(0, 60_000)))
        }
        "last" -> last[args["peer"]?.jsonPrimitive?.content]?.let { Json.encodeToJsonElement(it) } ?: buildJsonObject { put("samples", 0) }
        else -> error("unknown command $name")
    }

    companion object {
        const val ID = "ping"
        const val REQ = "ping.req"
        const val PONG = "ping.pong"
        const val CAP = "fleet.read"

        fun summarize(peer: NodeId, rtts: List<Long>, lost: Int): LatencyReport {
            val s = rtts.sorted()
            fun pct(p: Double) = if (s.isEmpty()) 0 else s[((s.size - 1) * p).toInt()]
            return LatencyReport(peer, s.size, lost, pct(0.50), pct(0.95), pct(0.99), s.lastOrNull() ?: 0, s.firstOrNull() ?: 0)
        }
    }
}
