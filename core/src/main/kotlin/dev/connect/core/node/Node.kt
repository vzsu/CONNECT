package dev.connect.core.node

import dev.connect.core.config.Config
import dev.connect.core.discovery.Announcement
import dev.connect.core.discovery.Backoff
import dev.connect.core.discovery.DiscoveredPeer
import dev.connect.core.discovery.Discovery
import dev.connect.core.discovery.LinkDiagnosis
import dev.connect.core.discovery.NoDiscovery
import dev.connect.core.discovery.Rung
import dev.connect.core.discovery.diagnoseLink
import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.Hello
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.RealtimeFilter
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.EventBus
import dev.connect.core.plugin.HostSession
import dev.connect.core.plugin.LinkStats
import dev.connect.core.plugin.Logger
import dev.connect.core.plugin.NoPrivilege
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import dev.connect.core.plugin.PluginHost
import dev.connect.core.plugin.PluginStorage
import dev.connect.core.plugin.PrivilegeProvider
import dev.connect.core.session.caps.AdminKeyResolver
import dev.connect.core.session.caps.AuditLog
import dev.connect.core.session.caps.Capability
import dev.connect.core.session.caps.Grant
import dev.connect.core.session.caps.GrantChecker
import dev.connect.core.session.caps.GrantMode
import dev.connect.core.session.caps.GrantStore
import dev.connect.core.session.clock.ClockProbe
import dev.connect.core.session.clock.ClockReply
import dev.connect.core.session.clock.ClockService
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.session.crypto.SigningKey
import dev.connect.core.storage.CoreSchema
import dev.connect.core.storage.Db
import dev.connect.core.storage.SqlDriverFactory
import dev.connect.core.time.WallClock
import dev.connect.core.transport.ConnectingTransport
import dev.connect.core.transport.KeyCheck
import dev.connect.core.transport.PairingAttempt
import dev.connect.core.transport.PairingInfo
import dev.connect.core.transport.PeerAddress
import dev.connect.core.transport.SessionHooks
import dev.connect.core.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A signed revocation — like a grant, it must verify against the object's admin key. */
@Serializable
data class Revocation(val subject: String, val obj: String, val cap: String, val issuedAt: Long, val issuedBy: String,
    val signature: ByteArray = ByteArray(0)) {
    fun canonical(): ByteArray = ByteArrayOutputStream().also { bos ->
        DataOutputStream(bos).use { o ->
            listOf("connect-revoke-v1", subject, obj, cap, issuedBy).forEach { val b = it.toByteArray(); o.writeInt(b.size); o.write(b) }
            o.writeLong(issuedAt)
        }
    }.toByteArray()
}

@Serializable
data class SessionInfo(val sessionId: String, val upSinceMs: Long, val protocolVersion: Int, val plugins: Set<String>)

@Serializable
data class PendingPrompt(val id: String, val peer: String, val peerName: String, val cap: String, val detail: String?, val createdAtMs: Long)

private class LiveSession(val hello: Hello, val info: SessionInfo, val linkGen: Long)

/**
 * The session layer — pairing, identity, capability grants, clock sync, audit, per-peer state — plus the startup
 * sequence from 02-architecture/overview.md. Runs identically on the desktop daemon, inside the Android foreground
 * service, and twice in one JVM over [dev.connect.core.transport.LoopbackTransport] in tests.
 */
class Node(
    val keys: KeyRing,
    val config: Config,
    private val dbFactory: SqlDriverFactory,
    val transport: Transport,
    val platform: Platform,
    val appVersion: String,
    plugins: List<Plugin>,
    val dataDir: Path,
    private val discovery: Discovery = NoDiscovery(),
    val privilege: PrivilegeProvider = NoPrivilege(),
    val clock: ClockService = ClockService(),
    val log: Logger,
    displayNameDefault: String = "CONNECT",
    adminByDefault: Boolean = platform != Platform.ANDROID,
    /** Optional, e.g. the desktop's MAC for Wake-on-LAN. */
    private val mac: String? = null,
) {
    val selfId: NodeId = keys.identity.nodeId
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * REALTIME + CONTROL are consumed on their own max-priority thread, not the shared Default pool. Measured on a
     * 4-core Ryzen 3 7320U (Windows 11): with both chaos nodes hashing, encrypting and writing on Default, the
     * priority-lane consumer waited for a pool thread and realtime ticks reached the plugin 55–80 ms late on a 5 ms
     * link (the grant-cache hit itself "took" 2–4 ms: the thread was not running). quic-streams-qos.md: realtime
     * never waits behind bulk — on the receive side that includes CPU, not only the queue.
     */
    private val priorityExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "connect-priority-$displayName").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
    }
    private val priorityDispatcher = priorityExecutor.asCoroutineDispatcher()
    val db = Db(dbFactory.open("core")).also { it.migrate("core", CoreSchema.migrations) }
    val peers = PeerRegistry(db)
    val grants = GrantStore(db)
    val audit = AuditLog(db)
    val events = EventBus(clock::nowMicros)

    val displayName: String = config.node.string("display_name", displayNameDefault)
    @Volatile var isAdmin: Boolean = (kvString("role") ?: config.node.stringOrNull("role")
        ?: if (adminByDefault) "admin" else "member") == "admin"
        private set

    private var adminKey: SigningKey? = if (isAdmin) (keys.adminKey() ?: keys.createAdminKey()) else keys.adminKey()

    private val resolver = AdminKeyResolver { obj ->
        if (obj == selfId) managingAdminKey() else peers.get(obj)?.adminKey
    }
    val checker = GrantChecker(grants, resolver)

    private val sessions = ConcurrentHashMap<NodeId, LiveSession>()
    private val filter = RealtimeFilter()

    /** Why realtime messages were dropped on arrival — for the HUD and the chaos suite. */
    fun realtimeDrops(): Map<String, Long> =
        mapOf("accepted" to filter.accepted, "outOfOrder" to filter.outOfOrder, "stale" to filter.stale, "duplicate" to filter.duplicates)
    private val prompts = ConcurrentHashMap<String, Pair<PendingPrompt, CompletableDeferred<Boolean>>>()
    private val pairings = ConcurrentHashMap<String, PairingAttempt>()
    private val dialers = ConcurrentHashMap<NodeId, Job>()
    private val clockJobs = ConcurrentHashMap<NodeId, Job>()
    private val awaitingGrants = ConcurrentHashMap<NodeId, Job>()
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    val host: PluginHost = PluginHost(
        session = object : HostSession {
            override val selfId get() = this@Node.selfId
            override suspend fun transmit(peer: NodeId, env: Envelope) = transport.send(peer, env)
            override fun upPeers() = sessions.keys.mapNotNull { handle(it) }
            override fun peer(id: NodeId) = handle(id)
            override fun peerPlugins(id: NodeId) = sessions[id]?.info?.plugins ?: emptySet()
            override fun sessionId(id: NodeId) = sessions[id]?.info?.sessionId
            override suspend fun prompt(peer: NodeId, cap: String, detail: String?) = askUser(peer, cap, detail)
        },
        checker = checker, audit = audit, events = events, log = log,
        contextFactory = ::contextFor,
    ).also { h -> plugins.forEach(h::register) }

    // ------------------------------------------------------------------ lifecycle

    /** Startup sequence (overview.md): reaches READY even with zero network. Offline is normal, not an error. */
    suspend fun start() {
        // Before any timed wait: on Windows the default timer tick (15.6 ms) would swamp the realtime budget.
        log.info("timer resolution: ${dev.connect.core.time.TimerResolution.request()}")
        host.startAll()
        (transport as? ConnectingTransport)?.let { t -> t.setHooks(hooks); t.start() }
        scope.launch(priorityDispatcher) { transport.incoming.collect { (peer, env) -> onIncoming(peer, env) } }
        // Bulk on its own consumer, on the IO pool: chunk writes and fsync must never hold up a cursor event.
        scope.launch(Dispatchers.IO) { transport.incomingBulk.collect { (peer, env) -> onIncoming(peer, env) } }
        scope.launch {
            var previous = emptySet<NodeId>()
            transport.links.collect { now ->
                (now - previous).forEach { onLinkUp(it) }
                (previous - now).forEach { onLinkDown(it) }
                previous = now
            }
        }
        if (config.section("discovery").bool("mdns", true)) {
            runCatching {
                discovery.start(Announcement(selfId, displayName, platform, (transport as? ConnectingTransport)?.listenPort ?: 0, featureBitmap()))
            }.onFailure { log.warn("discovery failed to start: ${it.message}") }
            scope.launch { discovery.peers.collect { found -> found.keys.forEach { pokeDialer(it) } } }
        }
        peers.all().filter { !it.needsRepair }.forEach { startDialer(it.nodeId) }
        scope.launch { while (isActive) { delay(60_000); sweepExpired(); audit.flushAggregates() } }
        // Reconcile: a link with no session means a hello was lost to a link replacement — ask again; a session with
        // no link means its down event was conflated away — take it down.
        scope.launch {
            while (isActive) {
                delay(500)
                val up = transport.links.value
                up.filter { !sessions.containsKey(it) }.forEach { sendHello(it, reply = false) }
                sessions.keys.filter { it !in up }.forEach { onLinkDown(it) }
            }
        }
        _ready.value = true
        events.emit("session.ready", buildJsonObject { put("node", selfId) })
        log.info("READY as $displayName ($selfId) — ${if (isAdmin) "admin" else "member"}, ${peers.all().size} paired")
    }

    @Volatile private var stopping = false

    suspend fun stop() {
        stopping = true
        dialers.values.forEach { it.cancel() }; dialers.clear()
        sessions.keys.toList().forEach { runCatching { transport.disconnect(it, "shutdown") } }
        host.stopAll()
        runCatching { discovery.stop() }
        (transport as? ConnectingTransport)?.stop()
        audit.flushAggregates()
        scope.cancel()
        priorityExecutor.shutdown()
    }

    /** Called by the platform on Wi-Fi change / wake: re-announce, re-sync clocks, redial now. */
    fun networkChanged() {
        discovery.reannounce()
        sessions.keys.forEach { clock.invalidate(it); startClockSync(it, initial = true) }
        peers.all().forEach { pokeDialer(it.nodeId) }
    }

    // ------------------------------------------------------------------ peers & sessions

    fun handle(id: NodeId): PeerHandle? {
        val s = sessions[id] ?: return null
        val rec = peers.get(id)
        val st = transport.stats().peers[id]
        return PeerHandle(
            id = id, displayName = rec?.displayName ?: s.hello.displayName, platform = s.hello.platform,
            caps = grantedCaps(subject = id, obj = selfId), ourCaps = grantedCaps(subject = selfId, obj = id),
            link = LinkStats(st?.rttMicros ?: 0, 0.0, st?.pacerRateBps ?: 0, st?.path ?: ""), privilege = s.hello.privilege,
        )
    }

    fun isConnected(id: NodeId) = sessions.containsKey(id)
    fun sessionInfo(id: NodeId) = sessions[id]?.info
    fun peerHello(id: NodeId) = sessions[id]?.hello
    fun discovered(): Map<NodeId, DiscoveredPeer> = discovery.peers.value

    private class CapsSnapshot(val grantsGen: Long, val checkerGen: Long, val atNanos: Long, val caps: Set<String>)
    private val capsCache = ConcurrentHashMap<Pair<NodeId, NodeId>, CapsSnapshot>()

    /**
     * The cap sets on a [PeerHandle] are informational (plugins read them to decide what to offer); enforcement is
     * checker.check on every message in PluginHost. Building them is one check per grantable cap, and a handle is
     * built for every dispatched message — ~30 checks per cursor event. Measured on a 4-core Ryzen 3 7320U: 24–176 ms
     * per handle with both chaos nodes busy, which made realtime ticks arrive 80 ms late. So cache them until any
     * grant write or checker invalidation, and for at most 1 s (expiry between sweeps).
     */
    private fun grantedCaps(subject: NodeId, obj: NodeId): Set<String> {
        val key = subject to obj
        val gGen = grants.writeGeneration; val cGen = checker.generation; val now = System.nanoTime()
        capsCache[key]?.let { c -> if (c.grantsGen == gGen && c.checkerGen == cGen && now - c.atNanos < CAPS_CACHE_NANOS) return c.caps }
        val caps = Capability.grantable.map { it.wire }.filter { checker.check(subject, obj, it) !is dev.connect.core.session.caps.Decision.Deny }.toSet()
        capsCache[key] = CapsSnapshot(gGen, cGen, now, caps)
        return caps
    }

    private suspend fun onLinkUp(peer: NodeId) {
        filter.resetPeer(peer)
        sendHello(peer, reply = false)
    }

    private fun localHello(reply: Boolean) = Hello(
        protocolVersions = listOf(Envelope.PROTOCOL_VERSION), nodeId = selfId, displayName = displayName,
        platform = platform, appVersion = appVersion, plugins = host.plugins.map { it.decl },
        udpPort = (transport as? ConnectingTransport)?.listenPort ?: 0,
        adminKey = managingAdminKey(), isAdmin = isAdmin, privilege = privilege.level.value, mac = mac, reply = reply,
    )

    private suspend fun sendHello(peer: NodeId, reply: Boolean) = sendCore(peer, "session.hello", Wire.body(localHello(reply)))

    /** Session state changes (hello, link down) are serialised: they arrive on different flows and must not interleave. */
    private val sessionLock = Mutex()

    private suspend fun onLinkDown(peer: NodeId) = sessionLock.withLock { linkDownLocked(peer) }

    private suspend fun linkDownLocked(peer: NodeId) {
        // The link may already be back (a replacement): the next hello on it re-syncs the session instead.
        if (transport.links.value.contains(peer)) return
        val had = sessions.remove(peer) ?: return
        clockJobs.remove(peer)?.cancel()
        awaitingGrants.remove(peer)?.cancel()
        host.onPeerDown(peer, DownReason.CLOSED)
        peers.update(peer) { it.copy(lastSeen = WallClock.nowMs()) }
        events.emit("session.down", buildJsonObject { put("peer", peer); put("name", had.hello.displayName) })
        log.info("session down: ${had.hello.displayName}")
        if (peers.get(peer)?.needsRepair == false) startDialer(peer)
    }

    private suspend fun onHello(peer: NodeId, hello: Hello) = sessionLock.withLock { helloLocked(peer, hello) }

    private suspend fun helloLocked(peer: NodeId, hello: Hello) {
        // A hello that was in flight when its link closed must not resurrect a session to a peer that is gone.
        if (transport.linkGeneration(peer) == 0L) return
        if (hello.nodeId != peer) { log.warn("hello nodeId mismatch from $peer"); transport.disconnect(peer, "identity mismatch"); return }
        val rec = peers.get(peer)
        if (rec == null || rec.needsRepair) { log.warn("hello from unpaired/needs-repair $peer"); transport.disconnect(peer, "re-pair required"); return }
        val common = hello.protocolVersions.intersect(listOf(Envelope.PROTOCOL_VERSION).toSet()).maxOrNull()
        if (common == null) {
            events.emit("session.updateRequired", buildJsonObject { put("peer", peer); put("theirs", hello.protocolVersions.toString()) })
            return // degraded: only session.* permitted (message-envelope.md rule 4)
        }
        // Pinned admin key: a change requires re-pairing, never silently accepted.
        if (rec.adminKey != null && hello.adminKey != null && !rec.adminKey.contentEquals(hello.adminKey)) {
            log.warn("${hello.displayName} now reports a different admin key — marking re-pair required")
            peers.put(rec.copy(needsRepair = true)); transport.disconnect(peer, "admin key changed"); return
        }
        peers.put(rec.copy(displayName = hello.displayName, adminKey = rec.adminKey ?: hello.adminKey, isAdmin = hello.isAdmin,
            mac = hello.mac ?: rec.mac, lastSeen = WallClock.nowMs()))
        val gen = transport.linkGeneration(peer)
        val existing = sessions[peer]
        if (existing != null && existing.linkGen == gen) {
            // Same link: nothing to re-establish. Answer a request so the peer can finish its side.
            if (!hello.reply) sendHello(peer, reply = true)
            return
        }
        if (existing != null) {
            // The link was replaced underneath us: plugins see a clean down/up so transfers resume from manifests.
            clockJobs.remove(peer)?.cancel()
            host.onPeerDown(peer, DownReason.CLOSED)
        }
        val info = SessionInfo(Ulid.next(), WallClock.nowMs(), common, hello.plugins.map { it.id }.toSet())
        sessions[peer] = LiveSession(hello, info, gen)
        if (!hello.reply) sendHello(peer, reply = true)
        dialers.remove(peer)?.cancel()
        startClockSync(peer, initial = true)
        if (isAdmin) syncGrantsTo(peer)
        if (!isAdmin && hello.isAdmin) {
            // A member's grants come from its admin's cap.sync, which follows this hello. Plugins must not see the
            // peer before then, or their first sends are denied for want of grants that are one message away.
            awaitingGrants.remove(peer)?.cancel()
            awaitingGrants[peer] = scope.launch { delay(GRANT_SYNC_WAIT_MS); releasePeerUp(peer) }
        } else {
            handle(peer)?.let { host.onPeerUp(it) }
        }
        events.emit("session.up", buildJsonObject {
            put("peer", peer); put("name", hello.displayName); put("platform", hello.platform.name); put("privilege", hello.privilege.name)
        })
        log.info("session up: ${hello.displayName} ($peer)")
    }

    // ------------------------------------------------------------------ inbound routing

    private suspend fun onIncoming(peer: NodeId, env: Envelope) {
        if (env.from != peer) { log.warn("envelope from=${env.from} on link $peer — dropped"); return }
        when (env.type) {
            "session.hello" -> runCatching { Wire.read<Hello>(env.payload) }.getOrNull()?.let { onHello(peer, it) }
            "session.bye" -> log.info("peer $peer closed gracefully")
            "clock.probe" -> {
                val t2 = receivedAtMicros(env)
                val probe = Wire.read<ClockProbe>(env.payload)
                sendCore(peer, "clock.reply", Wire.body(clock.reply(probe, t2)), corr = env.id)
            }
            "clock.reply" -> {
                val t4 = receivedAtMicros(env)
                val lowConf = transport.pacer(peer)?.let { (transport.stats().peers[peer]?.bulkBytesSent ?: 0) > 0 && isBulkActive(peer) } ?: false
                clock.addSample(peer, Wire.read<ClockReply>(env.payload), t4, lowConf)
            }
            "cap.sync" -> onCapSync(peer, Wire.read<List<Grant>>(env.payload))
            "cap.grant" -> onCapGrant(peer, Wire.read<Grant>(env.payload))
            "cap.revoke" -> onCapRevoke(peer, Wire.read<Revocation>(env.payload))
            "session.ping" -> {}
            else -> {
                if (!sessions.containsKey(peer)) return
                if (env.cls == StreamClass.REALTIME) {
                    val synced = clock.isSynced(peer) && clock.errorMicros(peer) < RealtimeFilter.DEFAULT_STALENESS_US
                    val localTs = if (synced) clock.toLocal(peer, env.ts) else null
                    if (filter.check(env, localTs, clock.nowMicros()) != RealtimeFilter.Verdict.ACCEPT) return
                }
                host.dispatch(peer, env)
            }
        }
    }

    /** When [env] arrived at the transport, in [clock]'s frame (clock-sync.md: t2/t4 "on receive"), else now. */
    private fun receivedAtMicros(env: Envelope): Long {
        val now = clock.nowMicros()
        val arrived = transport.arrivalNanos(env.id) ?: return now
        return now - ((System.nanoTime() - arrived) / 1000).coerceAtLeast(0)
    }

    private fun isBulkActive(peer: NodeId) = (transport.pacer(peer)?.rateBps ?: 0) > 0 &&
        (transport.stats().peers[peer]?.bulkBytesSent ?: 0) > 0

    private suspend fun sendCore(peer: NodeId, type: String, payload: ByteArray, corr: String? = null) {
        val env = Envelope(id = Ulid.next(), from = selfId, to = peer, type = type, cap = Capability.SESSION_PAIR.wire,
            cls = StreamClass.CONTROL, ts = clock.nowMicros(), corr = corr, payload = payload)
        runCatching { transport.send(peer, env) }.onFailure { log.debug("send $type to $peer failed: ${it.message}") }
    }

    // ------------------------------------------------------------------ clock

    private fun startClockSync(peer: NodeId, initial: Boolean) {
        clockJobs.remove(peer)?.cancel()
        clockJobs[peer] = scope.launch {
            var n = if (initial) ClockService.INITIAL_SAMPLES else ClockService.PERIODIC_SAMPLES
            while (isActive && sessions.containsKey(peer)) {
                repeat(n) {
                    sendCore(peer, "clock.probe", Wire.body(ClockProbe(clock.nowMicros())))
                    delay(ClockService.SAMPLE_SPACING_MS)
                }
                n = ClockService.PERIODIC_SAMPLES
                delay(ClockService.PERIOD_MS)
            }
        }
    }

    // ------------------------------------------------------------------ dialing & discovery

    private fun startDialer(peer: NodeId) {
        val t = transport as? ConnectingTransport ?: return
        if (stopping) return
        if (dialers[peer]?.isActive == true || sessions.containsKey(peer)) return
        dialers[peer] = scope.launch {
            val backoff = Backoff()
            while (isActive && !sessions.containsKey(peer)) {
                delay(backoff.next())
                val rec = peers.get(peer) ?: return@launch
                if (rec.needsRepair) return@launch
                if (transport.links.value.contains(peer)) { delay(2000); continue }
                for (addr in candidateAddresses(rec)) {
                    if (t.connect(peer, rec.staticKey, addr).isSuccess) { backoff.reset(); break }
                }
            }
        }
    }

    /** New discovery info or a network change: dial now rather than waiting out the backoff. */
    private fun pokeDialer(peer: NodeId) {
        if (sessions.containsKey(peer) || peers.get(peer) == null) return
        dialers.remove(peer)?.cancel()
        startDialer(peer)
    }

    /** Rungs 1 and 2 concurrently: mDNS result and the cached last address, plus manual entries. */
    private fun candidateAddresses(rec: PeerRecord): List<PeerAddress> = buildList {
        discovery.peers.value[rec.nodeId]?.let { add(it.address) }
        rec.lastAddress?.let { add(it) }
    }.distinct()

    fun manualAddresses(): List<PeerAddress> = config.section("discovery").strings("manual")
        .map { PeerAddress.parse(it, DEFAULT_PORT) }

    /** discovery-ladder.md: explain an unreachable device instead of failing silently. */
    suspend fun diagnose(peer: NodeId): LinkDiagnosis {
        val t = transport as? ConnectingTransport ?: return LinkDiagnosis.OK
        if (sessions.containsKey(peer)) return LinkDiagnosis.OK
        val found = discovery.peers.value[peer]
        val rec = peers.get(peer) ?: return LinkDiagnosis.NOT_FOUND
        val addr = found?.address ?: rec.lastAddress ?: return LinkDiagnosis.NOT_FOUND
        return diagnoseLink(
            resolvedByMdns = found != null,
            reachable = { t.probe(addr) || reachableIcmp(addr.host) },
            handshake = { t.connect(peer, rec.staticKey, addr).isSuccess },
        )
    }

    private fun reachableIcmp(host: String): Boolean =
        runCatching { java.net.InetAddress.getByName(host).isReachable(1000) }.getOrDefault(false)

    /** Manual IP entry — the escape hatch that is never removed. Pairs if unknown, connects if paired. */
    suspend fun connectTo(address: PeerAddress): Result<Unit> {
        val t = transport as? ConnectingTransport ?: return Result.failure(IllegalStateException("transport cannot dial"))
        for (rec in peers.all()) {
            if (rec.lastAddress == address) return t.connect(rec.nodeId, rec.staticKey, address)
        }
        return Result.failure(NoSuchElementException("no paired device at $address — pair first"))
    }

    // ------------------------------------------------------------------ pairing

    private val hooks = object : SessionHooks {
        override fun trustedKeys(): Set<ByteArray> = peers.all().filter { !it.needsRepair }.map { it.staticKey }.toSet()

        override fun checkKey(nodeId: NodeId, staticKey: ByteArray): KeyCheck {
            val rec = peers.get(nodeId) ?: return KeyCheck.UNKNOWN
            if (!rec.staticKey.contentEquals(staticKey)) return KeyCheck.CHANGED
            return if (rec.needsRepair) KeyCheck.NEEDS_REPAIR else KeyCheck.KNOWN
        }

        override fun localPairingInfo() = pairingInfo()

        override fun onIncomingPairing(attempt: PairingAttempt) {
            pairings[attempt.id] = attempt
            events.emit("pairing.request", pairingJson(attempt))
            scope.launch { delay(PAIRING_TIMEOUT_MS); pairings.remove(attempt.id) }
        }

        override fun onPaired(info: PairingInfo, address: PeerAddress) = completePairing(info, address)

        override fun onConnected(nodeId: NodeId, address: PeerAddress) {
            peers.update(nodeId) { it.copy(lastAddress = address, lastSeen = WallClock.nowMs()) }
        }
    }

    /** What this node presents during pairing. */
    fun pairingInfo() = PairingInfo(selfId, displayName, platform, isAdmin, managingAdminKey(), keys.identity.publicKey)

    fun pairingJson(a: PairingAttempt) = buildJsonObject {
        put("id", a.id); put("sas", a.sas); put("peer", a.peer.nodeId); put("name", a.peer.displayName)
        put("platform", a.peer.platform.name); put("initiator", a.initiator); put("address", a.address.toString())
    }

    /** Initiator side of FR-1.2: returns once the SAS is known; the user then confirms on both screens. */
    suspend fun pair(address: PeerAddress): PairingAttempt {
        val t = transport as? ConnectingTransport ?: error("this transport cannot pair")
        val a = t.pair(address)
        pairings[a.id] = a
        events.emit("pairing.started", pairingJson(a))
        return a
    }

    fun pendingPairings(): List<PairingAttempt> = pairings.values.toList()

    /** Local user confirmed the SAS matches. Suspends until the peer also confirmed. */
    suspend fun confirmPairing(id: String): Boolean {
        val a = pairings[id] ?: throw NoSuchElementException("no pending pairing $id")
        val ok = a.confirm()
        pairings.remove(id)
        // The initiator dials at once; the responder waits a moment so the two dialers rarely collide (if they do,
        // the transport's tie-break keeps exactly one connection).
        if (ok) {
            if (a.initiator) startDialer(a.peer.nodeId)
            else scope.launch { delay(RESPONDER_DIAL_DELAY_MS); startDialer(a.peer.nodeId) }
        }
        events.emit(if (ok) "pairing.complete" else "pairing.failed", pairingJson(a))
        return ok
    }

    suspend fun rejectPairing(id: String) { pairings.remove(id)?.reject() }

    /**
     * Persists a completed pairing. Called by the transport once both humans confirmed the SAS; also usable for a
     * pairing completed out of band (test harnesses, a future USB rung) — the caller must have verified the key.
     */
    fun completePairing(info: PairingInfo, address: PeerAddress) {
        val existing = peers.get(info.nodeId)
        if (existing != null && !existing.staticKey.contentEquals(info.staticKey) && !existing.needsRepair) {
            throw dev.connect.core.session.crypto.KeyChangedException(info.nodeId)
        }
        // A fresh member adopts the first admin it pairs with; it never silently switches admins afterwards.
        if (!isAdmin && info.isAdmin && kvBytes("managing_admin_key") == null && info.adminKey != null) {
            kvPut("managing_admin_key", info.adminKey)
        }
        val peerAdminKey = if (info.isAdmin) info.adminKey else (info.adminKey ?: if (isAdmin) adminKey?.publicKey else null)
        peers.put(PeerRecord(info.nodeId, info.staticKey, info.displayName, info.platform, peerAdminKey, info.isAdmin, address, null,
            WallClock.nowMs(), WallClock.nowMs(), needsRepair = false))
        if (isAdmin) issueDefaultGrants(info.nodeId)
        audit.record(info.nodeId, "session.pair", "session.pair", "ALLOW", "paired")
        log.info("paired with ${info.displayName} (${info.nodeId})")
    }

    /** Remove a device; it must re-pair in person to come back. */
    suspend fun unpair(id: NodeId) {
        dialers.remove(id)?.cancel()
        runCatching { transport.disconnect(id, "unpaired") }
        grants.deleteInvolving(id)
        peers.remove(id)
        events.emit("device.removed", buildJsonObject { put("peer", id) })
    }

    // ------------------------------------------------------------------ grants

    fun managingAdminKey(): ByteArray? = if (isAdmin) adminKey?.publicKey else kvBytes("managing_admin_key")

    private fun canIssueOver(obj: NodeId): Boolean {
        val key = adminKey ?: return false
        if (!isAdmin) return false
        if (obj == selfId) return true
        return peers.get(obj)?.adminKey?.contentEquals(key.publicKey) == true
    }

    private fun issueDefaultGrants(peer: NodeId) {
        val key = adminKey ?: return
        for (cap in Capability.grantable.filter { it.defaultOn }) {
            for ((subject, obj) in listOf(selfId to peer, peer to selfId)) {
                if (!canIssueOver(obj) || grants.find(subject, obj, cap.wire) != null) continue
                grants.put(Grant.issue(subject, obj, cap.wire, cap.defaultMode, selfId, key))
            }
        }
        checker.invalidateCache()
    }

    /** Matrix cell edit (admin only). */
    suspend fun setGrant(subject: NodeId, obj: NodeId, cap: String, mode: GrantMode, expiresAtMs: Long? = null): Grant {
        require(Capability.isKnown(cap)) { "unknown capability $cap" }
        require(cap != Capability.ADMIN_GRANT.wire) { "admin.grant cannot be granted; transfer admin in person" }
        check(canIssueOver(obj)) { "this node cannot issue grants over $obj (admin only)" }
        val now = WallClock.nowMs()
        val g = Grant(Ulid.next(), subject, obj, cap, mode, now, expiresAtMs, selfId).signedWith(adminKey!!)
        grants.put(g)
        checker.invalidateCache()
        audit.record(subject, "cap.grant", cap, "ISSUED", "over $obj mode=$mode")
        listOf(subject, obj).filter { it != selfId && sessions.containsKey(it) }.forEach { sendCore(it, "cap.grant", Wire.body(g)) }
        events.emit("cap.changed", buildJsonObject { put("subject", subject); put("object", obj); put("cap", cap); put("mode", mode.name) })
        capsChanged(subject, obj)
        return g
    }

    suspend fun revokeGrant(subject: NodeId, obj: NodeId, cap: String) {
        check(canIssueOver(obj)) { "this node cannot revoke grants over $obj (admin only)" }
        grants.delete(subject, obj, cap)
        checker.invalidateCache()
        val r = Revocation(subject, obj, cap, WallClock.nowMs(), selfId).let { it.copy(signature = adminKey!!.sign(it.canonical())) }
        audit.record(subject, "cap.revoke", cap, "REVOKED", "over $obj")
        listOf(subject, obj).filter { it != selfId && sessions.containsKey(it) }.forEach { sendCore(it, "cap.revoke", Wire.body(r)) }
        events.emit("cap.revoked", buildJsonObject { put("subject", subject); put("object", obj); put("cap", cap) })
        capsChanged(subject, obj)
    }

    /** Tell plugins about a grant change that involves a connected peer, so in-flight work stops (or restarts) cleanly. */
    private fun capsChanged(vararg ids: NodeId) {
        val affected = ids.filter { it != selfId && sessions.containsKey(it) }.distinct()
        if (affected.isEmpty()) return
        scope.launch { affected.forEach { id -> handle(id)?.let { host.onCapsChanged(it) } } }
    }

    private suspend fun syncGrantsTo(peer: NodeId) {
        val list = grants.involving(peer).filter { it.issuedBy == selfId }
        sendCore(peer, "cap.sync", Wire.body(list))
    }

    private fun verifiedFromPeer(peer: NodeId, g: Grant): Boolean {
        val rec = peers.get(peer) ?: return false
        if (!rec.isAdmin || g.issuedBy != peer) return false
        val key = resolver.adminKeyFor(g.obj) ?: return false
        return g.verify(key)
    }

    /** Plugins see a deferred peer once its admin's grants arrived (or after [GRANT_SYNC_WAIT_MS] regardless). */
    private suspend fun releasePeerUp(peer: NodeId) {
        val pending = awaitingGrants.remove(peer) ?: return
        if (pending != kotlin.coroutines.coroutineContext[Job]) pending.cancel()
        sessionLock.withLock { if (sessions.containsKey(peer)) handle(peer)?.let { host.onPeerUp(it) } }
    }

    private suspend fun onCapSync(peer: NodeId, list: List<Grant>) {
        val valid = list.filter { verifiedFromPeer(peer, it) }
        db.transaction {
            grants.all().filter { it.issuedBy == peer }.forEach { grants.deleteById(it.id) }
            valid.forEach { grants.put(it) }
        }
        checker.invalidateCache()
        if (valid.size != list.size) log.warn("cap.sync from $peer: ${list.size - valid.size} grants failed verification")
        events.emit("cap.changed", buildJsonObject { put("from", peer); put("count", valid.size) })
        releasePeerUp(peer)
        capsChanged(*sessions.keys.toTypedArray())
    }

    private fun onCapGrant(peer: NodeId, g: Grant) {
        if (!verifiedFromPeer(peer, g)) { log.warn("rejected unverifiable grant from $peer"); return }
        grants.put(g); checker.invalidateCache()
        events.emit("cap.changed", buildJsonObject { put("subject", g.subject); put("object", g.obj); put("cap", g.cap); put("mode", g.mode.name) })
        capsChanged(g.subject, g.obj)
    }

    private fun onCapRevoke(peer: NodeId, r: Revocation) {
        val rec = peers.get(peer) ?: return
        val key = resolver.adminKeyFor(r.obj) ?: return
        if (!rec.isAdmin || !SigningKey.verify(key, r.canonical(), r.signature)) { log.warn("rejected unverifiable revocation from $peer"); return }
        grants.delete(r.subject, r.obj, r.cap); checker.invalidateCache()
        events.emit("cap.revoked", buildJsonObject { put("subject", r.subject); put("object", r.obj); put("cap", r.cap) })
        capsChanged(r.subject, r.obj)
    }

    /** Guest access sweep (FR-2.4). Expiry is also checked at use time; this just tidies and notifies UIs. */
    fun sweepExpired() {
        grants.expired(WallClock.nowMs()).forEach { g ->
            grants.deleteById(g.id)
            checker.invalidateCache()
            events.emit("cap.revoked", buildJsonObject { put("subject", g.subject); put("object", g.obj); put("cap", g.cap); put("reason", "expired") })
            capsChanged(g.subject, g.obj)
        }
    }

    /**
     * Panic revoke (FR-2.5): new admin key, delete all grants, mark every peer re-pair required, close every
     * session, audit. Recovery is re-pairing each device in person — the correct cost for a panic button.
     */
    suspend fun panic() {
        check(isAdmin) { "panic is an admin action" }
        adminKey = keys.rotateAdminKey()
        grants.deleteAll()
        checker.invalidateCache()
        peers.all().forEach { peers.put(it.copy(needsRepair = true)) }
        dialers.values.forEach { it.cancel() }; dialers.clear()
        sessions.keys.toList().forEach { runCatching { transport.disconnect(it, "panic") } }
        audit.record(selfId, "cap.panic", "admin.grant", "PANIC", "all grants revoked, admin key rotated")
        events.emit("cap.panic", buildJsonObject { put("node", selfId) })
    }

    fun matrix(): List<Grant> = grants.all()

    // ------------------------------------------------------------------ prompts

    private suspend fun askUser(peer: NodeId, cap: String, detail: String?): Boolean {
        val p = PendingPrompt(Ulid.next(), peer, peers.get(peer)?.displayName ?: peer, cap, detail, WallClock.nowMs())
        val d = CompletableDeferred<Boolean>()
        prompts[p.id] = p to d
        events.emit("cap.prompt", buildJsonObject {
            put("id", p.id); put("peer", peer); put("name", p.peerName); put("cap", cap); detail?.let { put("detail", it) }
        })
        val answer = withTimeoutOrNull(PROMPT_TIMEOUT_MS) { d.await() } ?: false
        prompts.remove(p.id)
        return answer
    }

    fun pendingPrompts(): List<PendingPrompt> = prompts.values.map { it.first }
    fun answerPrompt(id: String, allow: Boolean): Boolean = prompts[id]?.second?.complete(allow) ?: false

    /** Generic yes/no question from a plugin (e.g. "accept this file?"). */
    private suspend fun askPlugin(topic: String, data: JsonObject): Boolean {
        val id = Ulid.next()
        val d = CompletableDeferred<Boolean>()
        prompts[id] = PendingPrompt(id, data["peer"]?.let { (it as? JsonPrimitive)?.content } ?: "", "", topic, data.toString(),
            WallClock.nowMs()) to d
        events.emit(topic, JsonObject(data + ("promptId" to JsonPrimitive(id))))
        val answer = withTimeoutOrNull(PROMPT_TIMEOUT_MS) { d.await() } ?: false
        prompts.remove(id)
        return answer
    }

    // ------------------------------------------------------------------ plugin plumbing

    private fun contextFor(p: Plugin, pluginScope: CoroutineScope): PluginContext {
        val id = p.decl.id
        val dir = dataDir.resolve("plugins").resolve(id).also { Files.createDirectories(it) }
        val pdb by lazy { Db(dbFactory.open("plugin-$id")) }
        return PluginContext(
            selfId = selfId, scope = pluginScope,
            send = { to, env -> host.send(id, to, env) },
            storage = object : PluginStorage {
                override val db: Db get() = pdb
                override val dir: Path = dir
                override suspend fun <T> transaction(block: suspend () -> T): T = block()
            },
            config = config.plugin(id),
            events = events, clock = clock, privilege = privilege,
            log = object : Logger {
                override fun debug(msg: String) = log.debug("[$id] $msg")
                override fun info(msg: String) = log.info("[$id] $msg")
                override fun warn(msg: String, t: Throwable?) = log.warn("[$id] $msg", t)
                override fun error(msg: String, t: Throwable?) = log.error("[$id] $msg", t)
            },
            envelope = { type, cap, cls, payload, to, corr -> host.envelope(selfId, clock.nowMicros(), type, cap, cls, payload, to, corr) },
            peers = { sessions.keys.filter { host.isActiveFor(id, it) }.mapNotNull { handle(it) } },
            ask = ::askPlugin,
            isPaired = { peer -> peers.get(peer)?.needsRepair == false },
            reportHealth = { h -> host.report(id, h) },
        )
    }

    private fun featureBitmap(): String {
        var bits = 0
        host.plugins.forEachIndexed { i, p -> if (i < 16 && host.health(p.decl.id) !is dev.connect.core.plugin.PluginHealth.Failed) bits = bits or (1 shl i) }
        return Integer.toHexString(bits)
    }

    // ------------------------------------------------------------------ kv

    private fun kvBytes(k: String): ByteArray? = db.one("SELECT v FROM kv WHERE k=?", k) { it.bytes(0) }
    private fun kvString(k: String): String? = kvBytes(k)?.decodeToString()
    private fun kvPut(k: String, v: ByteArray) = db.exec("INSERT OR REPLACE INTO kv(k, v) VALUES (?, ?)", k, v)

    /** Persist the role so a config edit can't silently demote/promote. Changing role is an explicit action. */
    fun setRole(admin: Boolean) {
        kvPut("role", (if (admin) "admin" else "member").toByteArray())
        isAdmin = admin
        if (admin && adminKey == null) adminKey = keys.createAdminKey()
    }

    init { if (kvString("role") == null) kvPut("role", (if (isAdmin) "admin" else "member").toByteArray()) }

    companion object {
        const val DEFAULT_PORT = 47700
        const val PAIRING_TIMEOUT_MS = 120_000L
        const val PROMPT_TIMEOUT_MS = 60_000L
        const val RESPONDER_DIAL_DELAY_MS = 1_500L
        const val GRANT_SYNC_WAIT_MS = 3_000L
        private const val CAPS_CACHE_NANOS = 1_000_000_000L
    }
}
