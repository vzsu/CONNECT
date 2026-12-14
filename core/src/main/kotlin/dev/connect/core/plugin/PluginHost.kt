package dev.connect.core.plugin

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import dev.connect.core.session.caps.AuditLog
import dev.connect.core.session.caps.Capability
import dev.connect.core.session.caps.Decision
import dev.connect.core.session.caps.GrantChecker
import dev.connect.core.session.caps.GrantMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

@Serializable
data class Event(val topic: String, val ts: Long, val data: JsonElement)

/** Every `ctx.events.emit()` lands here; the local API WebSocket subscribes to it. */
class EventBus(private val nowMicros: () -> Long) : EventEmitter {
    private val flow = MutableSharedFlow<Event>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<Event> = flow
    override fun emit(topic: String, data: JsonElement) { flow.tryEmit(Event(topic, nowMicros(), data)) }
}

class CapabilityDenied(val peer: NodeId, val cap: String, reason: String) : Exception("$cap over $peer denied: $reason")

/** Context the host needs from the session layer. */
interface HostSession {
    val selfId: NodeId
    /** Transport send — host has already done the capability check. */
    suspend fun transmit(peer: NodeId, env: Envelope)
    fun upPeers(): List<PeerHandle>
    fun peer(id: NodeId): PeerHandle?
    /** Peer's declared plugins for this session. */
    fun peerPlugins(id: NodeId): Set<String>
    /** Current session id for a peer (PER_SESSION approvals are scoped to it). */
    fun sessionId(id: NodeId): String?
    /** Ask the local user to approve [cap] for [peer]. */
    suspend fun prompt(peer: NodeId, cap: String, detail: String?): Boolean
}

/**
 * Registry, type→cap table, dispatch, health, restart — plugin-sdk.md. **The only place a capability is checked.**
 */
class PluginHost(
    private val session: HostSession,
    private val checker: GrantChecker,
    private val audit: AuditLog,
    private val events: EventEmitter,
    private val log: Logger,
    private val contextFactory: (Plugin, CoroutineScope) -> PluginContext,
) {
    private class Entry(val plugin: Plugin) {
        @Volatile var health: PluginHealth = PluginHealth.Ok
        @Volatile var scope: CoroutineScope? = null
        val failures = ConcurrentLinkedDeque<Long>()
        val activePeers = ConcurrentHashMap.newKeySet<NodeId>()
    }

    private val entries = LinkedHashMap<String, Entry>()
    private val typeToCapTable = HashMap<String, String>()
    private val receiverOf = HashMap<String, String>()
    private val senderOf = HashMap<String, String>()
    /** Types checked as "the receiver holds the cap over the sender" ([Plugin.reportTypes]). */
    private val reportTypes = HashSet<String>()
    private val seq = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val sessionApprovals = ConcurrentHashMap.newKeySet<String>()
    private val opApprovals = ConcurrentHashMap<String, Long>()

    /** Registration validates the declaration; conflicts fail at startup with a clear error. */
    fun register(p: Plugin) {
        val d = p.decl
        require(d.id !in entries) { "plugin '${d.id}' registered twice" }
        val types = d.sends + d.receives
        types.forEach { t ->
            require('.' in t && t == t.lowercase().let { t }) { "plugin '${d.id}': type '$t' must be '<plugin>.<action>'" }
            val ns = t.substringBefore('.')
            require(ns !in Envelope.RESERVED_NAMESPACES) { "plugin '${d.id}' may not use reserved namespace '$ns' ($t)" }
            val cap = p.typeCaps[t] ?: error("plugin '${d.id}': no capability declared for type '$t'")
            require(Capability.isKnown(cap)) { "plugin '${d.id}': unknown capability '$cap' for '$t'" }
            typeToCapTable[t]?.let { existing -> require(existing == cap) { "type '$t' has conflicting caps $existing vs $cap" } }
        }
        d.sends.forEach { t ->
            senderOf[t]?.let { other -> throw IllegalStateException("type '$t' is already sent by plugin '$other' (conflict with '${d.id}')") }
        }
        d.receives.forEach { t ->
            receiverOf[t]?.let { other -> throw IllegalStateException("type '$t' is already received by plugin '$other' (conflict with '${d.id}')") }
        }
        p.reportTypes.forEach { t -> require(t in types) { "plugin '${d.id}': report type '$t' is not in sends or receives" } }
        d.sends.forEach { senderOf[it] = d.id }
        d.receives.forEach { receiverOf[it] = d.id }
        types.forEach { typeToCapTable[it] = p.typeCaps.getValue(it) }
        reportTypes += p.reportTypes
        entries[d.id] = Entry(p)
    }

    val plugins: List<Plugin> get() = entries.values.map { it.plugin }
    fun health(id: String): PluginHealth? = entries[id]?.health
    fun healthAll(): Map<String, PluginHealth> = entries.mapValues { it.value.health }
    fun plugin(id: String): Plugin? = entries[id]?.plugin
    fun capFor(type: String): String? = typeToCapTable[type]

    suspend fun startAll() { entries.values.forEach { start(it) } }

    private suspend fun start(e: Entry) {
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        e.scope = scope
        // Ok before onStart, so a plugin that reports Degraded while starting is not overwritten.
        e.health = PluginHealth.Ok
        try {
            e.plugin.onStart(contextFactory(e.plugin, scope))
        } catch (t: Throwable) {
            fail(e, "onStart: ${t.message}", t)
        }
    }

    suspend fun stopAll() {
        entries.values.forEach { e ->
            runCatching { e.plugin.onStop() }
            e.scope?.cancel()
        }
    }

    /** Restart a failed plugin without restarting the daemon (local API `POST /v1/plugins/{id}/restart`). */
    suspend fun restart(id: String): Boolean {
        val e = entries[id] ?: return false
        runCatching { e.plugin.onStop() }
        e.scope?.cancel()
        e.failures.clear()
        e.activePeers.clear()
        start(e)
        if (e.health is PluginHealth.Ok) session.upPeers().forEach { onPeerUp(it) }
        events.emit("plugin.health", buildJsonObject { put("plugin", id); put("health", e.health.label) })
        return e.health is PluginHealth.Ok
    }

    fun isActiveFor(pluginId: String, peer: NodeId): Boolean =
        entries[pluginId]?.let { it.health !is PluginHealth.Failed && peer in it.activePeers } == true

    /** A plugin is active for a session only if both ends declare it. */
    suspend fun onPeerUp(peer: PeerHandle) {
        val theirs = session.peerPlugins(peer.id)
        entries.values.forEach { e ->
            if (e.health is PluginHealth.Failed) return@forEach
            if (e.plugin.decl.id !in theirs) return@forEach
            e.activePeers += peer.id
            guarded(e, "onPeerUp") { e.plugin.onPeerUp(peer) }
        }
    }

    suspend fun onPeerDown(peer: NodeId, reason: DownReason) {
        sessionApprovals.removeIf { it.startsWith("$peer|") }
        entries.values.forEach { e ->
            if (e.activePeers.remove(peer)) guarded(e, "onPeerDown") { e.plugin.onPeerDown(peer, reason) }
        }
    }

    suspend fun onCapsChanged(peer: PeerHandle) {
        entries.values.forEach { e ->
            if (e.health !is PluginHealth.Failed && peer.id in e.activePeers) guarded(e, "onCapsChanged") { e.plugin.onCapsChanged(peer) }
        }
    }

    /** Inbound — capability-model.md "The single enforcement point". */
    suspend fun dispatch(peerId: NodeId, env: Envelope) {
        val expected = typeToCapTable[env.type]
        val owner = receiverOf[env.type]
        if (expected == null || owner == null) {
            log.debug("drop unknown type ${env.type} from $peerId") // versioning rule 1: never throw
            return
        }
        if (env.cap != expected) {
            audit.record(peerId, env.type, env.cap, "CAP_MISMATCH", "expected $expected")
            log.warn("CAP_MISMATCH ${env.type} from $peerId: declared ${env.cap}, expected $expected")
            return
        }
        val realtime = env.cls == StreamClass.REALTIME
        val report = env.type in reportTypes
        // A report is the peer's own state: WE must hold the cap over THEM. Anything else acts on us: THEY must hold it over us.
        val decision = if (report) checker.check(subject = session.selfId, obj = peerId, cap = env.cap)
        else checker.check(subject = peerId, obj = session.selfId, cap = env.cap)
        val label = when (decision) {
            is Decision.Allow -> "ALLOW"
            is Decision.Deny -> { audit.record(peerId, env.type, env.cap, "NO_GRANT", decision.reason, realtime); return }
            // The owner of the reported data was asked on its side before it sent; the reader is not asked to read.
            is Decision.NeedPrompt -> if (report) "ALLOW" else if (approved(peerId, env, decision.mode)) "PROMPT_ALLOW" else {
                audit.record(peerId, env.type, env.cap, "PROMPT_DENY", null, realtime); return
            }
        }
        audit.record(peerId, env.type, env.cap, label, null, realtime)
        val e = entries[owner] ?: return
        if (e.health is PluginHealth.Failed || peerId !in e.activePeers) return
        val handle = session.peer(peerId) ?: return
        guarded(e, "handle(${env.type})") { e.plugin.handle(handle, env) }
    }

    private suspend fun approved(peer: NodeId, env: Envelope, mode: GrantMode): Boolean {
        when (mode) {
            GrantMode.PER_SESSION -> {
                val key = "$peer|${env.cap}|${session.sessionId(peer)}"
                if (key in sessionApprovals) return true
                val ok = session.prompt(peer, env.cap, env.type)
                if (ok) sessionApprovals += key
                return ok
            }
            GrantMode.ASK_ONCE -> {
                // One prompt per logical operation: messages sharing a correlation id ride on one approval.
                val key = env.corr?.let { "$peer|${env.cap}|$it" }
                val now = System.nanoTime()
                opApprovals.entries.removeIf { now - it.value > 3_600_000_000_000L }
                if (key != null && opApprovals.containsKey(key)) return true
                val ok = session.prompt(peer, env.cap, env.type)
                if (ok && key != null) opApprovals[key] = now
                return ok
            }
            GrantMode.PERSISTENT -> return true
        }
    }

    /**
     * Outbound — a node must not send what it has not been granted. Throws [CapabilityDenied] locally.
     * `to == null` broadcasts to every up peer for which the plugin is active and the cap is held.
     */
    suspend fun send(pluginId: String, to: NodeId?, env: Envelope) {
        val owner = senderOf[env.type]
        require(owner == pluginId) { "plugin '$pluginId' did not declare '${env.type}' in sends" }
        require(env.cap == typeToCapTable[env.type]) { "${env.type} must carry cap ${typeToCapTable[env.type]}" }
        val targets = if (to != null) listOf(to) else session.upPeers().map { it.id }.filter { isActiveFor(pluginId, it) }
        val report = env.type in reportTypes
        for (peer in targets) {
            val decision = if (report) checker.check(subject = peer, obj = session.selfId, cap = env.cap)
            else checker.check(subject = session.selfId, obj = peer, cap = env.cap)
            val denied = when (decision) {
                is Decision.Deny -> decision.reason
                // Our own data leaving under an ask-mode grant: the local user (its owner) decides, here, before it goes.
                is Decision.NeedPrompt -> if (report && !approved(peer, env, decision.mode)) "not approved" else null
                is Decision.Allow -> null
            }
            if (denied != null) {
                if (to != null) throw CapabilityDenied(peer, env.cap, denied)
                continue
            }
            session.transmit(peer, if (env.to == peer) env else env.copy(to = peer))
        }
    }

    fun envelope(from: NodeId, nowMicros: Long, type: String, cap: String, cls: StreamClass, payload: ByteArray,
        to: NodeId?, corr: String?): Envelope {
        val s = seq.getOrPut(type) { java.util.concurrent.atomic.AtomicLong() }.getAndIncrement()
        return Envelope(id = dev.connect.core.envelope.Ulid.next(), from = from, to = to, type = type, cap = cap, cls = cls,
            seq = s, ts = nowMicros, corr = corr, payload = payload)
    }

    /** Sequence numbers restart at session start (message-envelope.md). */
    fun resetSequences() = seq.clear()

    private suspend fun guarded(e: Entry, what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            val now = System.nanoTime() // monotonic: "3 failures in 60 s" must not depend on the wall clock
            e.failures.addLast(now)
            while (e.failures.isNotEmpty() && now - e.failures.first() > 60_000_000_000L) e.failures.removeFirst()
            log.warn("plugin ${e.plugin.decl.id} threw in $what (${e.failures.size} in 60s)", t)
            if (e.failures.size >= 3) fail(e, "${t::class.simpleName}: ${t.message}", t)
        }
    }

    private fun fail(e: Entry, reason: String, t: Throwable?) {
        e.health = PluginHealth.Failed(reason)
        e.scope?.cancel()
        e.activePeers.clear()
        log.error("plugin ${e.plugin.decl.id} FAILED: $reason", t)
        events.emit("plugin.health", buildJsonObject { put("plugin", e.plugin.decl.id); put("health", "failed"); put("error", reason) })
    }

    fun scopeOf(id: String): Job? = entries[id]?.scope?.coroutineContext?.get(Job)

    /** A plugin's own health report ([PluginContext.reportHealth]). Never overrides the host's `Failed`. */
    fun report(id: String, health: PluginHealth) {
        val e = entries[id] ?: return
        if (health is PluginHealth.Failed || e.health is PluginHealth.Failed || e.health == health) return
        e.health = health
        events.emit("plugin.health", buildJsonObject {
            put("plugin", id); put("health", health.label); health.detail?.let { put("detail", it) }
        })
    }

    fun stateOf(): Map<String, JsonElement?> = entries.mapValues { runCatching { it.value.plugin.state() }.getOrNull() }

    suspend fun command(pluginId: String, name: String, args: JsonObject): JsonElement? {
        val e = entries[pluginId] ?: throw NoSuchElementException("no plugin $pluginId")
        check(e.health !is PluginHealth.Failed) { "plugin $pluginId is failed" }
        return e.plugin.command(name, args)
    }
}
