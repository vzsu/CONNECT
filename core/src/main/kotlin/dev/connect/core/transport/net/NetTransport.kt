package dev.connect.core.transport.net

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.FrameDecoder
import dev.connect.core.envelope.Framing
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.Logger
import dev.connect.core.session.crypto.DatagramCipher
import dev.connect.core.session.crypto.HandshakeFailed
import dev.connect.core.session.crypto.HandshakeIo
import dev.connect.core.session.crypto.HandshakeResult
import dev.connect.core.session.crypto.Identity
import dev.connect.core.session.crypto.NoiseHandshake
import dev.connect.core.session.crypto.StreamCipher
import dev.connect.core.session.crypto.secureRandom
import dev.connect.core.transport.ConnectingTransport
import dev.connect.core.transport.InboundLanes
import dev.connect.core.transport.KeyCheck
import dev.connect.core.transport.PairingAttempt
import dev.connect.core.transport.PairingInfo
import dev.connect.core.transport.PairingRejected
import dev.connect.core.transport.PeerAddress
import dev.connect.core.transport.PeerLinkStats
import dev.connect.core.transport.PeerUnavailable
import dev.connect.core.transport.SessionHooks
import dev.connect.core.transport.TransportConfig
import dev.connect.core.transport.TransportStats
import dev.connect.core.transport.qos.BulkPacer
import dev.connect.core.transport.qos.LinkIo
import dev.connect.core.transport.qos.PeerScheduler
import dev.connect.core.transport.qos.RttTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** First message on every encrypted link, in both directions (never sent in clear). */
@Serializable
internal data class LinkHello(val listenPort: Int, val udpPort: Int, val recvTag: Long, val transportVersion: Int = 1)

/** First message on a pairing connection, inside the XX-encrypted channel. */
@Serializable
internal data class PairHello(val info: PairingInfo, val listenPort: Int)

/**
 * The LAN socket transport — ADR-004 (the fallback that ADR-001 names if QUIC fails its Phase 0 gate):
 *
 *  - **CONTROL**: one TCP connection per peer, `TCP_NODELAY`, encrypted records. Carries nothing but control
 *    traffic, so no bulk byte can ever sit in front of a control message (no head-of-line blocking between classes).
 *  - **BULK**: a *second* TCP connection per peer with a deliberately small send buffer, fed in 64 KB slices by the
 *    latency-feedback [BulkPacer], so the shared Wi-Fi queue stays short for everyone else.
 *  - **REALTIME**: UDP datagrams (depth-1 newest-wins slot per type, never retransmitted). If UDP is blocked (some
 *    firewalls), realtime falls back to the control stream, newest only.
 *
 * Every byte on every channel is authenticated-encrypted with keys from a Noise handshake: XX for first pairing (with
 * a 6-digit SAS both humans compare), IK for every reconnect. Keys are separated per channel and direction via HKDF.
 *
 * Wire: a TCP connection starts with one kind byte — `P` pair, `C` control, `B` bulk, `Z` reachability probe — then
 * 4-byte BE length-prefixed handshake messages, then 4-byte BE length-prefixed encrypted records. A record's plaintext
 * starts with a tag byte: [REC_ENVELOPE] one envelope, [REC_BULK] a slice of a framed bulk stream, [REC_KEEPALIVE].
 * A UDP packet is `[recvTag:8][counter:8][ciphertext]`, the tag being the receiver's random per-link id.
 */
class NetTransport(
    private val identity: Identity,
    private val preferredPort: Int = DEFAULT_PORT,
    private val log: Logger,
    /** How many consecutive ports to try if [preferredPort] is taken. */
    private val portAttempts: Int = 11,
    private val bindAddress: InetAddress? = null,
) : ConnectingTransport {
    override val selfId: NodeId = identity.nodeId
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var hooks: SessionHooks
    private var server: ServerSocket? = null
    private var udp: DatagramSocket? = null
    @Volatile private var stopped = false
    private val linksById = ConcurrentHashMap<NodeId, Link>()
    private val byTag = ConcurrentHashMap<Long, Link>()
    private val generation = AtomicLong()
    private val _links = MutableStateFlow<Set<NodeId>>(emptySet())
    override val links: StateFlow<Set<NodeId>> = _links
    private val lanes = InboundLanes()
    override val incoming: Flow<Pair<NodeId, Envelope>> = lanes.priorityFlow
    override val incomingBulk: Flow<Pair<NodeId, Envelope>> = lanes.bulkFlow
    override fun arrivalNanos(envId: String): Long? = lanes.takeArrivalNanos(envId)

    override val listenPort: Int get() = server?.localPort ?: 0
    val udpPort: Int get() = udp?.localPort ?: 0

    override fun setHooks(hooks: SessionHooks) { this.hooks = hooks }

    // ------------------------------------------------------------------ lifecycle

    override suspend fun start() = withContext(Dispatchers.IO) {
        dev.connect.core.time.TimerResolution.request() // pacer ticks and realtime timers (see TimerResolution)
        var lastError: Exception? = null
        for (i in 0 until portAttempts) {
            val port = if (preferredPort == 0) 0 else preferredPort + i
            try {
                val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(bindAddress, port), 64) }
                val us = try {
                    DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(bindAddress, ss.localPort)) }
                } catch (e: IOException) {
                    ss.close(); throw e
                }
                us.receiveBufferSize = 1 shl 20
                server = ss; udp = us
                break
            } catch (e: IOException) { lastError = e }
        }
        val ss = server ?: throw IOException("no free port in $preferredPort..${preferredPort + portAttempts - 1}", lastError)
        log.info("listening on TCP/UDP ${ss.localPort}")
        scope.launch { acceptLoop(ss) }
        scope.launch { udpLoop(udp!!) }
        scope.launch { watchdog() }
        Unit
    }

    override suspend fun stop() {
        stopped = true
        linksById.values.toList().forEach { runCatching { sendBye(it, "shutdown") }; closeLink(it, "shutdown") }
        runCatching { server?.close() }
        runCatching { udp?.close() }
        scope.cancel()
    }

    // ------------------------------------------------------------------ the Transport contract

    override suspend fun send(peer: NodeId, env: Envelope) {
        val l = linksById[peer] ?: throw PeerUnavailable(peer)
        val bytes = Wire.encode(env)
        when (env.cls) {
            StreamClass.REALTIME -> l.scheduler.sendRealtime(env.type, bytes)
            StreamClass.CONTROL -> l.scheduler.sendControl(bytes)
            StreamClass.BULK -> l.scheduler.sendBulk(Framing.prefix(bytes))
        }
    }

    override fun stats() = TransportStats(linksById.mapValues { (_, l) ->
        PeerLinkStats(
            rttMicros = l.rtt.last, baselineRttMicros = l.rtt.baseline,
            realtimeSent = l.scheduler.realtimeSent.get(), realtimeOverwritten = l.scheduler.realtimeOverwritten,
            controlSent = l.scheduler.controlSent.get(), bulkBytesSent = l.scheduler.bulkBytesSent.get(),
            bytesReceived = l.bytesIn.get(), datagramsAvailable = l.udpVerified,
            pacerRateBps = l.scheduler.pacer.rateBps, pacerHeadroom = l.scheduler.pacer.headroomFraction,
            path = "${l.remoteHost.hostAddress} tcp+${if (l.udpVerified) "udp" else "tcp-fallback"}" +
                if (l.bulkReady.isCompleted) "" else " (bulk on control)",
        )
    })

    override fun pacer(peer: NodeId): BulkPacer? = linksById[peer]?.scheduler?.pacer

    override fun linkGeneration(peer: NodeId): Long = linksById[peer]?.gen ?: 0L

    override suspend fun disconnect(peer: NodeId, reason: String) {
        val l = linksById[peer] ?: return
        runCatching { sendBye(l, reason) }
        closeLink(l, reason)
    }

    private fun sendBye(l: Link, reason: String) {
        val bye = Envelope(id = Ulid.next(), from = selfId, to = l.peer, type = "session.bye", cap = "session.pair",
            cls = StreamClass.CONTROL, payload = reason.encodeToByteArray())
        l.writeRecord(l.control, REC_ENVELOPE, Wire.encode(bye))
    }

    // ------------------------------------------------------------------ dialing

    override suspend fun probe(address: PeerAddress, timeoutMs: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { s -> s.connect(InetSocketAddress(address.host, address.port), timeoutMs); s.getOutputStream().write(KIND_PROBE) }
            true
        }.getOrDefault(false)
    }

    private fun dial(address: PeerAddress, kind: Int): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(address.host, address.port), CONNECT_TIMEOUT_MS)
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = HANDSHAKE_TIMEOUT_MS
            s.getOutputStream().apply { write(kind); flush() }
            return s
        } catch (e: Exception) { s.close(); throw e }
    }

    override suspend fun connect(peer: NodeId, staticKey: ByteArray, address: PeerAddress): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(!stopped) { "transport stopped" }
            linksById[peer]?.let { if (!it.closed) return@runCatching }
            val s = dial(address, KIND_CONTROL)
            try {
                val io = SocketHandshakeIo(s)
                val r = NoiseHandshake.ikInitiator(identity, staticKey, io)
                if (r.remoteNodeId != peer) throw HandshakeFailed("dialled $peer but reached ${r.remoteNodeId}")
                val link = establish(s, io, r, outgoing = true)
                if (link != null) {
                    hooks.onConnected(peer, address)
                    scope.launch { openBulk(link) }
                }
            } catch (e: Exception) { s.close(); throw e }
        }.onFailure { log.debug("connect $peer@$address failed: ${it.message}") }
    }

    private fun openBulk(link: Link) {
        try {
            val s = dial(PeerAddress(link.remoteHost.hostAddress, link.peerListenPort), KIND_BULK)
            s.sendBufferSize = BULK_SNDBUF
            val out = DataOutputStream(s.getOutputStream())
            out.writeLong(link.peerRecvTag); out.flush()
            s.soTimeout = 0 // liveness is the control link's job (keepalive + watchdog)
            link.attachBulk(s)
            link.writeRecord(link.bulk!!, REC_KEEPALIVE, EMPTY) // proves we hold the bulk key
            link.bulkReady.complete(Unit)
            scope.launch { readLoop(link, link.bulk!!) }
        } catch (e: Exception) {
            log.warn("bulk connection to ${link.peer} failed (${e.message}); bulk will share the control connection")
        }
    }

    // ------------------------------------------------------------------ pairing

    override suspend fun pair(address: PeerAddress): PairingAttempt = withContext(Dispatchers.IO) {
        val s = dial(address, KIND_PAIR)
        try {
            val io = SocketHandshakeIo(s)
            val r = NoiseHandshake.xxInitiator(identity, io)
            pairingAttempt(s, io, r, initiator = true, dialled = address)
        } catch (e: Exception) { s.close(); throw e }
    }

    private suspend fun pairingAttempt(s: Socket, io: SocketHandshakeIo, r: HandshakeResult, initiator: Boolean, dialled: PeerAddress?): NetPairing {
        // Reuse the handshake's buffered streams: the peer's first record may already sit in their read-ahead buffer.
        val ch = RecordChannel(s, StreamCipher(r.sendKey("pair")), StreamCipher(r.recvKey("pair")), io.input, io.output)
        ch.write(Wire.encodeBody(PairHello.serializer(), PairHello(hooks.localPairingInfo(), listenPort)))
        val theirs = Wire.decodeBody(PairHello.serializer(), ch.read() ?: throw HandshakeFailed("pairing peer closed"))
        if (theirs.info.nodeId != r.remoteNodeId) throw HandshakeFailed("pairing identity mismatch")
        if (hooks.checkKey(r.remoteNodeId, r.remoteStatic) == KeyCheck.CHANGED) {
            throw dev.connect.core.session.crypto.KeyChangedException(r.remoteNodeId)
        }
        val info = theirs.info.copy(staticKey = r.remoteStatic)
        val address = dialled ?: PeerAddress(s.inetAddress.hostAddress, theirs.listenPort)
        return NetPairing(Ulid.next(), r.sas, info, initiator, address, ch, s)
    }

    private inner class NetPairing(
        override val id: String,
        override val sas: String,
        override val peer: PairingInfo,
        override val initiator: Boolean,
        override val address: PeerAddress,
        private val ch: RecordChannel,
        private val socket: Socket,
    ) : PairingAttempt {
        private val theirDecision = CompletableDeferred<Boolean>()
        init {
            socket.soTimeout = 0
            scope.launch {
                val d = runCatching { ch.read()?.firstOrNull() == DECISION_OK }.getOrDefault(false)
                theirDecision.complete(d)
            }
        }

        override suspend fun confirm(): Boolean = withContext(Dispatchers.IO) {
            try {
                ch.write(byteArrayOf(DECISION_OK))
                val ok = withTimeoutOrNull(PAIR_TIMEOUT_MS) { theirDecision.await() } ?: false
                if (ok) hooks.onPaired(peer, address)
                ok
            } catch (e: IOException) {
                false
            } finally {
                delay(200) // let the decision flush before closing
                socket.close()
            }
        }

        override suspend fun reject() = withContext(Dispatchers.IO) {
            runCatching { ch.write(byteArrayOf(DECISION_NO)) }
            socket.close()
        }
    }

    // ------------------------------------------------------------------ accepting

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (scope.isActive) {
            val s = try { runInterruptible { ss.accept() } } catch (e: IOException) { if (ss.isClosed) return else continue }
            scope.launch { runCatching { handleInbound(s) }.onFailure { e -> log.warn("inbound from ${s.inetAddress} refused: ${e.message}"); s.close() } }
        }
    }

    private suspend fun handleInbound(s: Socket) {
        s.tcpNoDelay = true
        s.keepAlive = true
        s.soTimeout = HANDSHAKE_TIMEOUT_MS
        when (s.getInputStream().read()) {
            KIND_PROBE, -1 -> s.close()
            KIND_PAIR -> {
                val io = SocketHandshakeIo(s)
                val r = NoiseHandshake.xxResponder(identity, io)
                val attempt = pairingAttempt(s, io, r, initiator = false, dialled = null)
                hooks.onIncomingPairing(attempt)
            }
            KIND_CONTROL -> {
                val io = SocketHandshakeIo(s)
                val r = NoiseHandshake.ikResponder(identity, hooks.trustedKeys(), io)
                val check = hooks.checkKey(r.remoteNodeId, r.remoteStatic)
                if (check != KeyCheck.KNOWN) throw HandshakeFailed("${r.remoteNodeId} is $check — refusing session")
                val link = establish(s, io, r, outgoing = false)
                if (link != null) hooks.onConnected(link.peer, PeerAddress(link.remoteHost.hostAddress, link.peerListenPort))
            }
            KIND_BULK -> {
                val tag = DataInputStream(s.getInputStream()).readLong()
                val link = byTag[tag] ?: throw IOException("bulk connection for unknown link")
                if (link.remoteHost != s.inetAddress) throw IOException("bulk connection from a different host")
                s.sendBufferSize = BULK_SNDBUF
                s.soTimeout = 0
                link.attachBulk(s)
                // The first record must decrypt under the bulk key; readLoop drops the link's bulk socket if not.
                scope.launch { readLoop(link, link.bulk!!, verifyFirst = true) }
            }
            else -> s.close()
        }
    }

    /** Post-handshake: exchange [LinkHello]s, register (with simultaneous-open tie-break), start the reader. */
    private fun establish(s: Socket, io: SocketHandshakeIo, r: HandshakeResult, outgoing: Boolean): Link? {
        val recvTag = secureRandom.nextLong()
        val ctl = RecordChannel(s, StreamCipher(r.sendKey("control")), StreamCipher(r.recvKey("control")), io.input, io.output)
        ctl.write(byteArrayOf(REC_ENVELOPE) + Wire.encodeBody(LinkHello.serializer(), LinkHello(listenPort, udpPort, recvTag)))
        val first = ctl.read() ?: throw IOException("peer closed during link setup")
        val theirs = Wire.decodeBody(LinkHello.serializer(), first.copyOfRange(1, first.size))
        s.soTimeout = 0
        val link = Link(r.remoteNodeId, r, outgoing, s.inetAddress, theirs.listenPort, theirs.udpPort, theirs.recvTag, recvTag, ctl)
        if (!register(link)) { s.close(); return null }
        scope.launch { readLoop(link, ctl) }
        link.prober = scope.launch { probeLoop(link) }
        log.info("link up: ${r.remoteNodeId} via ${s.inetAddress.hostAddress} (${if (outgoing) "outgoing" else "incoming"})")
        return link
    }

    @Synchronized
    private fun register(link: Link): Boolean {
        if (stopped) return false
        val existing = linksById[link.peer]
        if (existing != null && !existing.closed) {
            val simultaneous = System.nanoTime() - existing.establishedAtNanos < SIMULTANEOUS_WINDOW_MS * 1_000_000L &&
                existing.outgoing != link.outgoing
            if (simultaneous) {
                // Both sides dialled at once: keep the connection initiated by the smaller node id. Both ends compute
                // the same answer, so exactly one connection survives.
                val keepOutgoing = selfId < link.peer
                if (link.outgoing != keepOutgoing) return false
            }
            closeLink(existing, "replaced")
        }
        linksById[link.peer] = link
        byTag[link.recvTag] = link
        _links.value = linksById.keys.toSet()
        return true
    }

    private fun closeLink(link: Link, reason: String) {
        if (link.closed) return
        link.closed = true
        link.prober?.cancel()
        link.scheduler.close()
        link.control.closeQuietly()
        link.bulk?.closeQuietly()
        byTag.remove(link.recvTag, link)
        synchronized(this) {
            if (linksById.remove(link.peer, link)) _links.value = linksById.keys.toSet()
        }
        log.info("link down: ${link.peer} ($reason)")
    }

    // ------------------------------------------------------------------ reading

    private fun readLoop(link: Link, ch: RecordChannel, verifyFirst: Boolean = false) {
        val decoder = FrameDecoder()
        var first = verifyFirst
        try {
            while (!link.closed) {
                val rec = ch.read() ?: break
                link.lastRxNanos = System.nanoTime()
                link.bytesIn.addAndGet(rec.size.toLong())
                if (first) { first = false; if (ch === link.bulk) link.bulkReady.complete(Unit) }
                if (rec.isEmpty()) continue
                when (rec[0]) {
                    REC_KEEPALIVE -> {}
                    REC_ENVELOPE -> onEnvelope(link, decode(rec, 1) ?: continue, viaUdp = false)
                    REC_BULK -> {
                        decoder.push(rec, 1, rec.size - 1)
                        while (true) { val f = decoder.next() ?: break; onEnvelope(link, decode(f, 0) ?: continue, viaUdp = false) }
                    }
                }
            }
        } catch (e: Exception) {
            if (!link.closed) log.debug("read ${link.peer}: ${e.message}")
        }
        if (ch === link.control) closeLink(link, "connection closed")
        else if (!link.closed) { ch.closeQuietly(); log.warn("bulk connection to ${link.peer} dropped") }
    }

    private fun decode(b: ByteArray, off: Int): Envelope? =
        runCatching { Wire.decode(if (off == 0) b else b.copyOfRange(off, b.size)) }.getOrNull()

    private suspend fun udpLoop(sock: DatagramSocket) {
        val buf = ByteArray(2048)
        while (scope.isActive && !sock.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try { runInterruptible { sock.receive(p) } } catch (e: IOException) { if (sock.isClosed) return else continue }
            if (p.length < 8 + 8 + 16) continue
            var tag = 0L
            for (i in 0 until 8) tag = (tag shl 8) or (buf[i].toLong() and 0xff)
            val link = byTag[tag] ?: continue
            val pt = link.dgram.open(buf, 0, p.length, 8) ?: continue
            link.lastRxNanos = System.nanoTime()
            link.bytesIn.addAndGet(p.length.toLong())
            if (p.address == link.remoteHost) link.udpPeerAddr = p.socketAddress
            val env = decode(pt, 0) ?: continue
            onEnvelope(link, env, viaUdp = true)
        }
    }

    private fun onEnvelope(link: Link, env: Envelope, viaUdp: Boolean) {
        if (env.from != link.peer) return
        when (env.type) {
            PROBE -> {
                val echo = Wire.encode(env.copy(type = ECHO, from = selfId, to = link.peer))
                if (viaUdp) link.rawDatagram(echo) else link.scheduler.trySendControl(echo)
                return
            }
            ECHO -> {
                val now = System.nanoTime() / 1000
                val rtt = now - env.ts
                if (rtt in 0..10_000_000) {
                    link.rtt.add(now, rtt)
                    link.scheduler.pacer.onLatencySample(rtt, link.rtt.baseline, sentAtMicros = env.ts)
                }
                if (viaUdp && !link.udpVerified) { link.udpVerified = true; log.info("UDP realtime path to ${link.peer} verified") }
                return
            }
        }
        lanes.offer(link.peer, env, mayBlock = !viaUdp) // stream readers run on their own IO coroutine
    }

    // ------------------------------------------------------------------ probes, keepalive, dead-peer detection

    private suspend fun probeLoop(link: Link) {
        var n = 0L
        var lastKeepalive = System.nanoTime()
        while (scope.isActive && !link.closed) {
            val now = System.nanoTime()
            val env = Envelope(id = "p${n++}", from = selfId, to = link.peer, type = PROBE, cap = "", cls = StreamClass.REALTIME,
                seq = n, ts = now / 1000)
            val bytes = Wire.encode(env)
            if (link.udpVerified) link.scheduler.sendRealtime(PROBE, bytes)
            else {
                link.rawDatagram(bytes) // try to verify the UDP path
                link.scheduler.trySendControl(bytes) // and measure RTT on the control stream meanwhile
            }
            if (now - lastKeepalive > TransportConfig.KEEPALIVE_MS * 1_000_000) {
                lastKeepalive = now
                runCatching { link.writeRecord(link.control, REC_KEEPALIVE, EMPTY) }
            }
            val start = System.nanoTime()
            do delay(PROBE_ACTIVE_MS)
            while (!link.closed && !link.scheduler.bulkActive && System.nanoTime() - start < PROBE_IDLE_MS * 1_000_000)
        }
    }

    private suspend fun watchdog() {
        while (scope.isActive) {
            delay(1000)
            val now = System.nanoTime()
            linksById.values.forEach { l ->
                if (now - l.lastRxNanos > TransportConfig.DEAD_AFTER_MS * 1_000_000) closeLink(l, "timeout")
            }
        }
    }

    // ------------------------------------------------------------------ per-peer link

    private inner class Link(
        val peer: NodeId,
        result: HandshakeResult,
        val outgoing: Boolean,
        val remoteHost: InetAddress,
        val peerListenPort: Int,
        peerUdpPort: Int,
        val peerRecvTag: Long,
        val recvTag: Long,
        val control: RecordChannel,
    ) {
        val gen = generation.incrementAndGet()
        val establishedAtNanos = System.nanoTime()
        @Volatile var closed = false
        @Volatile var lastRxNanos = System.nanoTime()
        @Volatile var udpVerified = false
        @Volatile var udpPeerAddr: SocketAddress = InetSocketAddress(remoteHost, peerUdpPort)
        @Volatile var bulk: RecordChannel? = null
        val bulkReady = CompletableDeferred<Unit>()
        private val bulkKeys = result.sendKey("bulk") to result.recvKey("bulk")
        val dgram = DatagramCipher(result.sendKey("udp"), result.recvKey("udp"))
        private val header = ByteArray(8).also { for (i in 0 until 8) it[i] = (peerRecvTag ushr (56 - 8 * i)).toByte() }
        val rtt = RttTracker()
        val bytesIn = AtomicLong()
        var prober: Job? = null

        val scheduler: PeerScheduler = PeerScheduler(object : LinkIo {
            override fun sendDatagram(frame: ByteArray): Boolean = udpVerified && rawDatagram(frame)
            override suspend fun writeControl(frame: ByteArray) = writeRecord(control, REC_ENVELOPE, frame)
            override suspend fun writeBulk(bytes: ByteArray, off: Int, len: Int) {
                // Wait briefly for the bulk connection; if it never comes, bulk shares the control connection.
                if (!bulkReady.isCompleted) withTimeoutOrNull(BULK_WAIT_MS) { bulkReady.await() }
                val ch = bulk?.takeIf { bulkReady.isCompleted && !it.isClosed } ?: control
                writeRecord(ch, REC_BULK, bytes, off, len)
            }
        }, BulkPacer(), scope, realtimeFallback = { f -> fallbackRealtime(f) })

        private fun fallbackRealtime(f: ByteArray) { scheduler.trySendControl(f) }

        fun attachBulk(s: Socket) {
            bulk?.closeQuietly()
            bulk = RecordChannel(s, StreamCipher(bulkKeys.first), StreamCipher(bulkKeys.second))
        }

        fun rawDatagram(frame: ByteArray): Boolean {
            val sock = udp ?: return false
            return try {
                val pkt = dgram.seal(frame, header)
                sock.send(DatagramPacket(pkt, pkt.size, udpPeerAddr))
                true
            } catch (_: IOException) { false }
        }

        fun writeRecord(ch: RecordChannel, tag: Byte, data: ByteArray, off: Int = 0, len: Int = data.size) {
            val rec = ByteArray(1 + len)
            rec[0] = tag
            System.arraycopy(data, off, rec, 1, len)
            ch.write(rec)
        }
    }

    companion object {
        const val DEFAULT_PORT = 47700
        const val PROBE = "session.rtprobe"
        const val ECHO = "session.rtecho"
        private const val KIND_PAIR = 'P'.code
        private const val KIND_CONTROL = 'C'.code
        private const val KIND_BULK = 'B'.code
        private const val KIND_PROBE = 'Z'.code
        private const val REC_ENVELOPE: Byte = 0
        private const val REC_BULK: Byte = 1
        private const val REC_KEEPALIVE: Byte = 2
        private const val DECISION_OK: Byte = 1
        private const val DECISION_NO: Byte = 0
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val PAIR_TIMEOUT_MS = 120_000L
        private const val SIMULTANEOUS_WINDOW_MS = 5000L
        private const val BULK_WAIT_MS = 3000L
        private const val PROBE_ACTIVE_MS = 10L
        private const val PROBE_IDLE_MS = 1000L
        /** "Small-buffer" bulk socket: the pacer, not a deep kernel buffer, decides how much is in flight. */
        const val BULK_SNDBUF = 128 * 1024
        private val EMPTY = ByteArray(0)
    }
}

/** Length-prefixed handshake messages on a fresh socket. */
private class SocketHandshakeIo(s: Socket) : HandshakeIo {
    val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
    val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))

    override suspend fun send(msg: ByteArray) = withContext(Dispatchers.IO) {
        output.writeInt(msg.size); output.write(msg); output.flush()
    }

    override suspend fun receive(): ByteArray = withContext(Dispatchers.IO) {
        val n = input.readInt()
        if (n !in 0..65_535) throw HandshakeFailed("handshake message length $n")
        ByteArray(n).also { input.readFully(it) }
    }
}

/** Encrypted, length-prefixed records over one TCP socket. Writes are serialised so the implicit nonce stays in order. */
private class RecordChannel(
    private val socket: Socket,
    private val tx: StreamCipher,
    private val rx: StreamCipher,
    private val input: DataInputStream = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024)),
    private val output: DataOutputStream = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024)),
) : Closeable {
    private val writeLock = Any()
    val isClosed: Boolean get() = socket.isClosed

    fun write(pt: ByteArray) {
        synchronized(writeLock) {
            val ct = tx.seal(pt)
            output.writeInt(ct.size)
            output.write(ct)
            output.flush()
        }
    }

    /** Next record's plaintext, null on clean EOF. Throws on tampering. */
    fun read(): ByteArray? {
        val n = try { input.readInt() } catch (_: java.io.EOFException) { return null }
        if (n < 16 || n > Framing.MAX_FRAME + 64) throw IOException("record length $n")
        val ct = ByteArray(n)
        input.readFully(ct)
        return rx.open(ct) ?: throw IOException("record failed authentication")
    }

    override fun close() = socket.close()
    fun closeQuietly() { runCatching { socket.close() } }
}
