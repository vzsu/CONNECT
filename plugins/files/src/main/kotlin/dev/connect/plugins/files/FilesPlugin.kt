package dev.connect.plugins.files

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.Hex
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.CapabilityDenied
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import dev.connect.core.session.crypto.Blake3Stream
import dev.connect.core.storage.Db
import dev.connect.core.time.WallClock
import dev.connect.core.transport.PeerUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Expands a leading `~` (alone, or followed by a path separator) to [home]. A `~` anywhere else is part of the name:
 * Windows 8.3 short names such as `C:\Users\CHAITA~1\AppData\Local\Temp` contain one.
 */
internal fun expandHome(path: String, home: String): String = when {
    path == "~" -> home
    path.startsWith("~/") || path.startsWith("~\\") -> home + path.substring(1)
    else -> path
}

/**
 * The `files` plugin — 04-features/file-transfer.md.
 *
 * Receiver is authority (tus): the sender never tracks progress, it asks with `file.have` and the receiver — the only
 * party that knows what actually hit the disk — answers. Manifests persist every 32 chunks or 2 s; on resume the tail
 * is re-verified against the `.part` file.
 */
class FilesPlugin(
    /** Destination for received files; on Android this is a SAF tree. Null → `[plugins.files] destination` or ~/Downloads/CONNECT. */
    private val destinationOverride: (() -> Destination?)? = null,
    private val sources: SourceResolver = PathSources,
) : Plugin {
    override val decl = PluginDecl(
        id = ID, version = 1,
        sends = TYPES, receives = TYPES,
    )

    /** Sender→receiver types need `file.recv` (we may send to the peer); replies need `file.send`. */
    override val typeCaps = mapOf(
        OFFER to RECV, CHUNK to RECV, DONE to RECV, CANCEL to RECV, PAUSE to RECV,
        ACCEPT to SEND, REJECT to SEND, HAVE to SEND, VERIFY to SEND,
    )

    private lateinit var ctx: PluginContext
    private lateinit var db: Db
    private lateinit var dest: Destination
    private var autoAccept = true

    // ------------------------------------------------------------------ sender state
    private class Outgoing(val id: String, val peer: NodeId, var state: TransferState) {
        val reply = Channel<Any>(Channel.UNLIMITED) // Accept / Reject / Have / Verify / Cancel / Pause from the receiver
        /** Stopped because `file.recv` over the peer was revoked; resumes by itself if it is granted again. */
        @Volatile var revoked = false
        @Volatile var bytes = 0L
        @Volatile var rate = 0L
        @Volatile var userPaused = false
        @Volatile var cancelled = false
    }
    private val outgoing = ConcurrentHashMap<String, Outgoing>()
    private val workers = ConcurrentHashMap<NodeId, Job>()
    private val wake = ConcurrentHashMap<NodeId, Channel<Unit>>()

    // ------------------------------------------------------------------ receiver state
    private class Incoming(val id: String, val peer: NodeId, val offer: FileOffer, var partRef: String?, val received: BitSet) {
        @Volatile var state: TransferState = TransferState.ACTIVE
        var part: PartFile? = null
        var hasher: Blake3Stream? = null
        @Volatile var hashChunk = -1 // read without the lock for progress
        @Volatile var hashNext = 0L
        var sinceSave = 0
        var lastSave = System.nanoTime() // monotonic: a wall-clock jump must not stall manifest saves
        var lastProgress = 0L
        var lastProgressBytes = 0L
        var rate = 0L
        var finalRef: String? = null
        var error: String? = null
        /** Chunk bytes processed since our last HAVE / VERIFY — compared with [Done.sent]. */
        @Volatile var roundBytes = 0L
        @Volatile var awaitingDone = false
        val lock = Mutex()
        fun bytesHeld(): Long {
            var b = 0L; var i = received.nextSetBit(0)
            while (i >= 0) { b += offer.chunkLength(i); i = received.nextSetBit(i + 1) }
            return b
        }
        /**
         * What the progress bar shows while bytes flow: verified chunks plus what has arrived of the chunk in flight.
         * Chunks average 1 MB — at 1 Mbit/s that is 8 s per chunk, and counting only verified chunks froze the bar.
         * Resume accounting never uses this: an unverified partial chunk is re-sent.
         */
        fun progressBytes(): Long {
            val c = hashChunk
            val partial = if (c >= 0 && !received.get(c)) (hashNext - offer.chunkBoundaries[c]).coerceAtLeast(0) else 0
            return bytesHeld() + partial
        }
    }
    private val incoming = ConcurrentHashMap<String, Incoming>()

    override suspend fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        db = ctx.storage.db
        db.migrate(ID, MIGRATIONS)
        autoAccept = ctx.config.bool("auto_accept", true)
        dest = destinationOverride?.invoke() ?: DirectoryDestination(
            ctx.config.stringOrNull("destination")?.takeIf { it.isNotBlank() }
                ?.let { java.nio.file.Paths.get(expandHome(it, System.getProperty("user.home"))) }
                ?: java.nio.file.Paths.get(System.getProperty("user.home"), "Downloads", "CONNECT"),
        )
        // Anything in flight when we died is now waiting for its peer; nothing is lost.
        db.exec("UPDATE outgoing SET state=? WHERE state IN (?,?)", TransferState.WAITING.name, TransferState.OFFERED.name, TransferState.ACTIVE.name)
        db.exec("UPDATE incoming SET state=? WHERE state=?", TransferState.WAITING.name, TransferState.ACTIVE.name)
        sweepStale()
        ctx.log.info("receiving into ${dest.description} (auto-accept ${if (autoAccept) "on" else "off"})")
    }

    override suspend fun onStop() {
        workers.values.forEach { it.cancel() }
        incoming.values.forEach { closePart(it, save = true) }
    }

    override suspend fun onPeerUp(peer: PeerHandle) { startWorker(peer.id); wake[peer.id]?.trySend(Unit) }

    override suspend fun onCapsChanged(peer: PeerHandle) {
        val maySend = RECV in peer.ourCaps
        outgoing.values.filter { it.peer == peer.id && !it.state.terminal }.forEach { o ->
            when {
                !maySend && o.state != TransferState.PAUSED -> stopRevoked(o)
                maySend && o.revoked -> { ctx.log.info("file.recv over ${peer.displayName} granted again — resuming ${o.id}"); o.revoked = false; resume(o.id) }
            }
        }
        if (RECV !in peer.caps) {
            incoming.values.filter { it.peer == peer.id && it.state == TransferState.ACTIVE }.forEach { inc ->
                inc.lock.withLock { closePart(inc, save = true); inc.state = TransferState.WAITING; inc.error = PERMISSION_REMOVED; saveManifest(inc) }
                emitState(viewOf(inc))
            }
        }
    }

    private fun stopRevoked(o: Outgoing) {
        o.revoked = true; o.userPaused = true
        o.reply.trySend(Pause(o.id)) // wakes a sendChunks loop at its next piece
        setOutState(o, TransferState.PAUSED, PERMISSION_REMOVED)
    }

    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) {
        workers.remove(peer)?.cancel()
        outgoing.values.filter { it.peer == peer && !it.state.terminal && it.state != TransferState.PAUSED }.forEach { setOutState(it, TransferState.WAITING) }
        incoming.values.filter { it.peer == peer && it.state == TransferState.ACTIVE }.forEach { inc ->
            inc.lock.withLock { closePart(inc, save = true); inc.state = TransferState.WAITING; saveManifest(inc) }
            emitState(viewOf(inc))
        }
    }

    // ------------------------------------------------------------------ commands (local API)

    override suspend fun command(name: String, args: JsonObject): JsonElement? = when (name) {
        "send" -> {
            val ref = args.str("path") ?: args.str("ref") ?: error("path required")
            val to = args.str("to") ?: error("to required")
            Json.encodeToJsonElement(send(ref, to))
        }
        "pause" -> { pause(args.str("id")!!); null }
        "resume" -> { resume(args.str("id")!!); null }
        "cancel" -> { cancel(args.str("id")!!); null }
        "list" -> Json.encodeToJsonElement(transfers())
        else -> error("unknown command $name")
    }

    override fun state(): JsonElement = buildJsonObject {
        put("destination", if (::dest.isInitialized) dest.description else "")
        put("transfers", JsonArray(transfers().map { Json.encodeToJsonElement(it) }))
    }

    fun transfers(): List<TransferView> {
        val out = db.query("SELECT transfer_id, peer, name, size, state, error, created_at FROM outgoing ORDER BY created_at DESC LIMIT 200") { r ->
            val id = r.str(0)!!
            val live = outgoing[id]
            TransferView(id, Direction.OUT, r.str(1)!!, r.str(2)!!, r.long(3)!!, live?.bytes ?: if (r.str(4) == "COMPLETE") r.long(3)!! else 0,
                live?.state ?: TransferState.valueOf(r.str(4)!!), live?.rate ?: 0, r.str(5), null, r.long(6) ?: 0)
        }
        val inc = db.query("SELECT transfer_id FROM incoming ORDER BY started_at DESC LIMIT 200") { it.str(0)!! }
            .mapNotNull { id -> (incoming[id] ?: loadIncoming(id))?.let { viewOf(it) } }
        // Newest first; ids are ULIDs (monotonic), so transfers created in the same millisecond keep their queue order.
        return (out + inc).sortedWith(compareByDescending<TransferView> { it.createdAt }.thenByDescending { it.transferId })
    }

    /** Queue [ref] for [to]. Returns at once; the per-peer worker sends in queue order. */
    fun send(ref: String, to: NodeId): TransferView {
        // An unknown id would sit QUEUED forever: no session for it will ever come up.
        require(ctx.isPaired(to)) { "not a paired device: $to" }
        val src = sources.resolve(ref) ?: throw IllegalArgumentException("no such file: $ref")
        val id = Ulid.next()
        val now = WallClock.nowMs()
        db.exec("INSERT INTO outgoing(transfer_id, peer, source_ref, name, size, mtime, state, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
            id, to, src.ref, src.name, src.size, src.modifiedAt, TransferState.QUEUED.name, now, now)
        outgoing[id] = Outgoing(id, to, TransferState.QUEUED)
        val v = TransferView(id, Direction.OUT, to, src.name, src.size, 0, TransferState.QUEUED, createdAt = now)
        emitState(v)
        wake[to]?.trySend(Unit)
        if (ctx.peers().any { it.id == to }) startWorker(to)
        return v
    }

    suspend fun pause(id: String) {
        outgoing[id]?.let { o -> o.userPaused = true; setOutState(o, TransferState.PAUSED); o.reply.trySend(Pause(id)); sendTo(o.peer, PAUSE, Pause(id)) }
        incoming[id]?.let { i ->
            i.lock.withLock { closePart(i, true); i.state = TransferState.PAUSED; saveManifest(i) }
            sendTo(i.peer, PAUSE, Pause(id)); emitState(viewOf(i))
        }
    }

    /** Resume a paused transfer, or retry a FAILED one (disk was full, folder re-picked) from what the receiver holds. */
    suspend fun resume(id: String) {
        val row = db.one("SELECT peer, state FROM outgoing WHERE transfer_id=?", id) { it.str(0)!! to TransferState.valueOf(it.str(1)!!) }
        if (row != null && row.second != TransferState.CANCELLED && row.second != TransferState.COMPLETE) {
            val o = outgoing.getOrPut(id) { Outgoing(id, row.first, row.second) }
            o.userPaused = false; o.cancelled = false; o.revoked = false
            setOutState(o, TransferState.QUEUED)
            wake[o.peer]?.trySend(Unit)
            if (ctx.peers().any { it.id == o.peer }) startWorker(o.peer)
        }
        incoming[id]?.let { i -> if (i.state == TransferState.PAUSED) { i.state = TransferState.WAITING; saveManifest(i); emitState(viewOf(i)) } }
    }

    suspend fun cancel(id: String) {
        outgoing[id]?.let { o -> o.cancelled = true; o.reply.trySend(Cancel(id)); setOutState(o, TransferState.CANCELLED); sendTo(o.peer, CANCEL, Cancel(id)) }
        (incoming[id] ?: loadIncoming(id))?.let { i ->
            i.lock.withLock { closePart(i, false); i.partRef?.let { dest.deletePart(it) }; i.state = TransferState.CANCELLED; saveManifest(i) }
            sendTo(i.peer, CANCEL, Cancel(id)); emitState(viewOf(i))
        }
    }

    // ------------------------------------------------------------------ sender

    private fun startWorker(peer: NodeId) {
        if (workers[peer]?.isActive == true) return
        val w = wake.getOrPut(peer) { Channel(Channel.CONFLATED) }
        // File reads, indexing and hashing are blocking work: keep them off the pool the message loop runs on.
        workers[peer] = ctx.scope.launch(Dispatchers.IO) {
            while (isActive) {
                val next = db.one(
                    "SELECT transfer_id FROM outgoing WHERE peer=? AND state IN (?,?) ORDER BY created_at, transfer_id LIMIT 1",
                    peer, TransferState.QUEUED.name, TransferState.WAITING.name,
                ) { it.str(0)!! }
                // Nothing to send, or the link is gone: sleep until onPeerUp / send() wakes us (or onPeerDown cancels).
                if (next == null || !sendOne(next, peer)) w.receive()
            }
        }
    }

    /** Runs one queued transfer. Returns false when the link to [peer] was lost and the worker should wait. */
    private suspend fun sendOne(id: String, peer: NodeId): Boolean {
        var linkUp = true
        try {
            runOutgoing(id, peer)
        } catch (c: CancellationException) {
            throw c
        } catch (e: CapabilityDenied) {
            // file-transfer.md "Capability revoked mid-transfer": stop, keep the manifest, say so.
            ctx.log.info("send $id stopped: ${e.message}")
            outgoing[id]?.let { stopRevoked(it) }
        } catch (e: PeerUnavailable) {
            linkUp = false; linkLost(id, peer, e)
        } catch (e: Exception) {
            linkUp = ctx.peers().any { it.id == peer }
            if (!linkUp) linkLost(id, peer, e)
            else { ctx.log.warn("send $id failed: ${e.message}", e); outgoing[id]?.let { failOut(it, e.message ?: e.toString()) } }
        }
        return linkUp
    }

    /**
     * The link went down under a send. That is onPeerDown's job, but the send can see it first: the transport throws
     * before the session's down event reaches the plugin. Not a failure: the transfer waits and resumes from the
     * receiver's manifest. (Seen on Windows: the receiver-kill test ended FAILED instead of WAITING.)
     */
    private fun linkLost(id: String, peer: NodeId, e: Exception) {
        ctx.log.info("send $id waiting: link to $peer lost (${e.message})")
        outgoing[id]?.let { if (!it.state.terminal && it.state != TransferState.PAUSED) setOutState(it, TransferState.WAITING) }
    }

    private suspend fun runOutgoing(id: String, peer: NodeId) {
        val row = db.one("SELECT source_ref, size, mtime FROM outgoing WHERE transfer_id=?", id) { Triple(it.str(0)!!, it.long(1)!!, it.long(2)!!) } ?: return
        val o = outgoing.getOrPut(id) { Outgoing(id, peer, TransferState.QUEUED) }
        while (o.reply.tryReceive().isSuccess) { /* drop replies from an earlier attempt */ }
        val src = sources.resolve(row.first)
        if (src == null) { failOut(o, "Source file is gone"); return }
        if (src.size != row.second || src.modifiedAt != row.third) {
            // file-transfer.md: "Source file modified mid-send → abort, re-index, new transferId".
            failOut(o, "File changed, restarting")
            send(row.first, peer)
            return
        }
        val idx = indexOf(src)
        val offer = FileOffer(id, src.name, src.size, src.mime, idx.rootHash, idx.hashes, idx.boundaries, src.modifiedAt)
        setOutState(o, TransferState.OFFERED)
        // Large offers (10 GB ≈ 10k chunk hashes) go BULK: CONTROL frames over 64 KB would block cursor-adjacent traffic.
        val offerBytes = Wire.encodeBody(FileOffer.serializer(), offer)
        sendRaw(peer, OFFER, offerBytes, if (offerBytes.size > 64 * 1024) StreamClass.BULK else StreamClass.CONTROL, id)

        when (val r = awaitReply(o, ACCEPT_TIMEOUT_MS)) {
            is Accept -> {}
            is Reject -> { setOutState(o, TransferState.REJECTED, r.reason); return }
            is Cancel, is Pause -> return
            else -> { setOutState(o, TransferState.WAITING); return } // timed out: retry next time the peer is up
        }
        val have = when (val r = awaitReply(o, ACCEPT_TIMEOUT_MS)) { is Have -> BitSet.valueOf(r.bitmap); else -> return }
        setOutState(o, TransferState.ACTIVE)
        var missing = (0 until offer.chunks).filter { !have.get(it) }
        o.bytes = (0 until offer.chunks).filter { have.get(it) }.sumOf { offer.chunkLength(it).toLong() }
        var rounds = 0
        src.openRandom().use { reader ->
            while (true) {
                if (!sendChunks(o, peer, offer, missing, reader)) return
                sendTo(peer, DONE, Done(id, offer.rootHash, missing.sumOf { offer.chunkLength(it).toLong() }))
                when (val v = awaitReply(o, VERIFY_TIMEOUT_MS)) {
                    is Verify -> {
                        if (v.ok) {
                            o.bytes = offer.size
                            setOutState(o, TransferState.COMPLETE)
                            ctx.events.emit(
                                "files.complete",
                                buildJsonObject { put("transferId", id); put("peer", peer); put("name", offer.name); put("direction", "out") },
                            )
                            return
                        }
                        if (++rounds > 3) { failOut(o, v.reason ?: "verification failed"); return }
                        missing = v.missing.toList()
                        ctx.log.warn("top-up round $rounds for $id: ${missing.size} chunk(s)")
                    }
                    else -> return
                }
            }
        }
    }

    /** Sends [chunks] as ≤ 256 KB BULK pieces. Suspends on the paced bulk writer — this is the backpressure. */
    private suspend fun sendChunks(o: Outgoing, peer: NodeId, offer: FileOffer, chunks: List<Int>, reader: RandomReader): Boolean {
        val buf = ByteArray(PIECE)
        var lastTick = System.nanoTime(); var tickBytes = o.bytes
        for (i in chunks) {
            val start = offer.chunkBoundaries[i]
            val len = offer.chunkLength(i)
            var done = 0
            while (done < len || (len == 0 && done == 0)) {
                if (o.cancelled || o.userPaused) return false
                o.reply.tryReceive().getOrNull()?.let { if (it is Cancel || it is Pause) return false }
                val n = minOf(pieceFor(peer), len - done) // per piece: the paced rate can drop 10x within a tick
                var got = 0
                while (got < n) {
                    val r = reader.read(start + done + got, buf, got, n - got)
                    if (r < 0) throw java.io.IOException("source truncated")
                    got += r
                }
                val hdr = Wire.encodeBody(ChunkHeader.serializer(), ChunkHeader(offer.transferId, i, start + done, n))
                val payload = ByteArray(2 + hdr.size + n)
                payload[0] = (hdr.size ushr 8).toByte(); payload[1] = hdr.size.toByte()
                System.arraycopy(hdr, 0, payload, 2, hdr.size)
                System.arraycopy(buf, 0, payload, 2 + hdr.size, n)
                sendRaw(peer, CHUNK, payload, StreamClass.BULK, offer.transferId)
                done += n; o.bytes += n
                if (len == 0) break
                val now = System.nanoTime()
                if (now - lastTick > PROGRESS_INTERVAL_NS) {
                    o.rate = (o.bytes - tickBytes) * 1_000_000_000L / (now - lastTick)
                    lastTick = now; tickBytes = o.bytes
                    progress(offer.transferId, peer, "out", o.bytes, offer.size, o.rate)
                }
            }
        }
        return true
    }

    /**
     * A piece is what the receiver sees arrive in one go, so it is sized to ~⅛ s at the paced rate: a 256 KB piece
     * is 2 ms on a LAN but 5 s at 400 kbit/s, and the receiver's progress would sit still that long.
     */
    private fun pieceFor(peer: NodeId): Int {
        val bps = ctx.peers().firstOrNull { it.id == peer }?.link?.bandwidthBps ?: 0
        return if (bps <= 0) PIECE else (bps / 8 / 8).toInt().coerceIn(MIN_PIECE, PIECE)
    }

    private suspend fun awaitReply(o: Outgoing, timeoutMs: Long): Any? = withTimeoutOrNull(timeoutMs) { o.reply.receive() }

    /** Index cache keyed (path, size, mtime): re-sending the same file is instant. */
    private fun indexOf(src: FileSource): FastCdc.Index {
        db.one("SELECT idx FROM index_cache WHERE source_ref=? AND size=? AND mtime=?", src.ref, src.size, src.modifiedAt) { it.bytes(0) }
            ?.let { return Wire.decodeBody(CachedIndex.serializer(), it).toIndex(src.size) }
        val t0 = System.nanoTime()
        val idx = src.openStream().use { FastCdc.index(it) }
        ctx.log.info("indexed ${src.name}: ${idx.chunks} chunks in ${(System.nanoTime() - t0) / 1_000_000} ms")
        db.exec("DELETE FROM index_cache WHERE source_ref=?", src.ref)
        db.exec("INSERT INTO index_cache(source_ref, size, mtime, idx) VALUES (?,?,?,?)", src.ref, src.size, src.modifiedAt,
            Wire.encodeBody(CachedIndex.serializer(), CachedIndex(idx.boundaries, idx.hashes, idx.rootHash)))
        return idx
    }

    private fun setOutState(o: Outgoing, s: TransferState, error: String? = null) {
        o.state = s
        db.exec("UPDATE outgoing SET state=?, error=?, updated_at=? WHERE transfer_id=?", s.name, error, WallClock.nowMs(), o.id)
        db.one("SELECT name, size, created_at FROM outgoing WHERE transfer_id=?", o.id) { Triple(it.str(0)!!, it.long(1)!!, it.long(2)!!) }?.let {
            emitState(TransferView(o.id, Direction.OUT, o.peer, it.first, it.second, o.bytes, s, o.rate, error, createdAt = it.third))
        }
        if (s == TransferState.FAILED || s == TransferState.REJECTED) {
            ctx.events.emit("files.failed", buildJsonObject { put("transferId", o.id); put("peer", o.peer); error?.let { put("error", it) } })
        }
    }

    private fun failOut(o: Outgoing, reason: String) = setOutState(o, TransferState.FAILED, reason)

    // ------------------------------------------------------------------ receiver

    override suspend fun handle(peer: PeerHandle, env: Envelope) {
        when (env.type) {
            OFFER -> onOffer(peer.id, Wire.decodeBody(FileOffer.serializer(), env.payload))
            CHUNK -> onChunk(peer.id, env.payload)
            DONE -> onDone(peer.id, Wire.decodeBody(Done.serializer(), env.payload))
            ACCEPT -> Wire.decodeBody(Accept.serializer(), env.payload).let { forward(peer.id, it.transferId, it) }
            REJECT -> Wire.decodeBody(Reject.serializer(), env.payload).let { forward(peer.id, it.transferId, it) }
            HAVE -> Wire.decodeBody(Have.serializer(), env.payload).let { forward(peer.id, it.transferId, it) }
            VERIFY -> Wire.decodeBody(Verify.serializer(), env.payload).let { forward(peer.id, it.transferId, it) }
            CANCEL -> onCancel(peer.id, Wire.decodeBody(Cancel.serializer(), env.payload))
            PAUSE -> onPause(peer.id, Wire.decodeBody(Pause.serializer(), env.payload))
        }
    }

    private fun forward(peer: NodeId, id: String, msg: Any) {
        val o = outgoing[id] ?: return
        if (o.peer == peer) o.reply.trySend(msg)
    }

    private suspend fun onOffer(peer: NodeId, offer: FileOffer) {
        val id = offer.transferId
        if (!offer.valid()) { sendTo(peer, REJECT, Reject(id, "malformed offer")); return }
        val existing = incoming[id] ?: loadIncoming(id)
        if (existing != null) {
            if (existing.peer != peer) { sendTo(peer, REJECT, Reject(id, "transfer id collision")); return }
            when (existing.state) {
                // The sender offers an id again only once its previous attempt ended (timeout, revoked cap, a
                // dropped stream we haven't noticed yet). Rejecting would strand a transfer we hold most of.
                TransferState.ACTIVE -> ctx.log.info("re-offer of $id while active — resuming from the manifest")
                TransferState.COMPLETE -> { sendTo(peer, ACCEPT, Accept(id)); sendTo(peer, HAVE, Have(id, fullBitmap(offer.chunks))); return }
                TransferState.CANCELLED, TransferState.REJECTED -> { sendTo(peer, REJECT, Reject(id, "cancelled")); return }
                TransferState.PAUSED -> { sendTo(peer, REJECT, Reject(id, "paused by receiver")); return }
                else -> {}
            }
            resumeIncoming(existing)
            return
        }
        // New transfer. Ask first unless auto-accept is on.
        if (!autoAccept) {
            val ok = ctx.ask("files.incoming", buildJsonObject {
                put("peer", peer); put("transferId", id); put("name", Names.sanitize(offer.name)); put("size", offer.size)
            })
            if (!ok) { sendTo(peer, REJECT, Reject(id, "declined")); return }
        }
        dest.usableSpace()?.let { free ->
            if (free < offer.size) {
                sendTo(peer, REJECT, Reject(id, "Not enough space — ${human(offer.size)} needed"))
                ctx.events.emit("files.failed", buildJsonObject { put("transferId", id); put("error", "Not enough space — ${human(offer.size)} needed") })
                return
            }
        }
        val inc = Incoming(id, peer, offer, null, BitSet(offer.chunks))
        // Dedup: we already hold a file with this root hash → complete in one round trip and zero bytes.
        val dup = db.one("SELECT final_ref, size FROM done_hashes WHERE root_hash=?", Hex.encode(offer.rootHash)) { it.str(0)!! to it.long(1)!! }
        if (dup != null && dest.exists(dup.first, dup.second)) {
            inc.received.set(0, offer.chunks)
            inc.finalRef = dup.first
            inc.state = TransferState.ACTIVE
            incoming[id] = inc; insertManifest(inc)
            sendTo(peer, ACCEPT, Accept(id, "dedup")); sendTo(peer, HAVE, Have(id, fullBitmap(offer.chunks)))
            return
        }
        inc.lock.withLock {
            val part = dest.createPart(offer.name, offer.size)
            inc.part = part; inc.partRef = part.ref
            incoming[id] = inc; insertManifest(inc)
        }
        sendTo(peer, ACCEPT, Accept(id))
        inc.roundBytes = 0
        sendTo(peer, HAVE, Have(id, inc.received.toByteArray()))
        emitState(viewOf(inc))
    }

    /** Resume: reopen the `.part`, re-verify the tail past the last persisted bit, tell the sender what we hold. */
    private suspend fun resumeIncoming(inc: Incoming) {
        inc.lock.withLock {
            val part = inc.part ?: inc.partRef?.let { dest.reopenPart(it) }
            if (part == null) {
                // The .part is gone (user deleted it, SAF revoked): start over under the same id.
                inc.received.clear()
                val fresh = dest.createPart(inc.offer.name, inc.offer.size)
                inc.part = fresh; inc.partRef = fresh.ref
            } else {
                inc.part = part
                val recovered = reverifyTail(inc, part)
                if (recovered > 0) ctx.log.info("resume ${inc.id}: recovered $recovered chunk(s) written after the last manifest save")
            }
            inc.state = TransferState.ACTIVE; inc.hasher = null; inc.hashChunk = -1
            saveManifest(inc)
        }
        sendTo(inc.peer, ACCEPT, Accept(inc.id))
        inc.roundBytes = 0
        sendTo(inc.peer, HAVE, Have(inc.id, inc.received.toByteArray()))
        emitState(viewOf(inc))
    }

    /** Chunks after the highest persisted bit may be on disk but unrecorded (we save every 32 chunks / 2 s). */
    private fun reverifyTail(inc: Incoming, part: PartFile): Int {
        val o = inc.offer
        val hi = inc.received.previousSetBit(o.chunks - 1)
        var recovered = 0
        val buf = ByteArray(PIECE)
        for (i in (hi + 1) until minOf(o.chunks, hi + 1 + TAIL_WINDOW)) {
            if (inc.received.get(i)) continue
            val h = Blake3Stream()
            var off = 0L; val len = o.chunkLength(i)
            while (off < len) {
                val n = part.read(o.chunkBoundaries[i] + off, buf, 0, minOf(PIECE.toLong(), len - off).toInt())
                if (n <= 0) break
                h.update(buf, 0, n); off += n
            }
            if (off == len.toLong() && h.digest().contentEquals(o.chunkHash(i))) { inc.received.set(i); recovered++ }
        }
        return recovered
    }

    private suspend fun onChunk(peer: NodeId, payload: ByteArray) {
        val hl = ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff)
        val h = Wire.decodeBody(ChunkHeader.serializer(), payload.copyOfRange(2, 2 + hl))
        val inc = incoming[h.transferId] ?: return
        if (inc.peer != peer || inc.state != TransferState.ACTIVE) return
        val o = inc.offer
        if (h.index !in 0 until o.chunks) return
        val cStart = o.chunkBoundaries[h.index]; val cLen = o.chunkLength(h.index)
        if (h.offset < cStart || h.length < 0 || h.offset + h.length > cStart + cLen || 2 + hl + h.length != payload.size) return
        inc.lock.withLock {
            inc.roundBytes += h.length
            val part = inc.part ?: return
            try {
                part.write(h.offset, payload, 2 + hl, h.length)
            } catch (e: java.io.IOException) {
                // file-transfer.md "Disk full": FAILED, `.part` kept (chunks already verified stay valid for a retry).
                inc.state = TransferState.FAILED
                inc.error = if (isNoSpace(e)) "Not enough space — ${human(o.size - inc.bytesHeld())} needed" else "Write failed: ${e.message}"
                runCatching { part.force() }
                saveManifest(inc); closePart(inc, false)
                ctx.events.emit("files.failed", buildJsonObject { put("transferId", inc.id); put("peer", peer); put("error", inc.error!!) })
                sendTo(peer, CANCEL, Cancel(inc.id, inc.error!!, failed = true))
                emitState(viewOf(inc)); return
            }
            // Incremental chunk hash: pieces of one chunk arrive in order on the ordered bulk stream.
            if (h.offset == cStart) { inc.hasher = Blake3Stream(); inc.hashChunk = h.index; inc.hashNext = cStart }
            if (inc.hashChunk == h.index && inc.hashNext == h.offset) {
                inc.hasher!!.update(payload, 2 + hl, h.length)
                inc.hashNext += h.length
                if (inc.hashNext == cStart + cLen) {
                    // Mismatch → discard: the bit stays clear and the chunk is re-requested in `file.verify`.
                    if (inc.hasher!!.digest().contentEquals(o.chunkHash(h.index))) inc.received.set(h.index)
                    else ctx.log.warn("chunk ${h.index} of ${inc.id} failed its hash — will be re-requested")
                    inc.hasher = null; inc.hashChunk = -1
                    inc.sinceSave++
                    val now = System.nanoTime()
                    if (inc.sinceSave >= SAVE_EVERY_CHUNKS || now - inc.lastSave >= SAVE_EVERY_MS * 1_000_000L) {
                        part.force() // data reaches the disk BEFORE the manifest claims it
                        saveManifest(inc); inc.sinceSave = 0; inc.lastSave = now
                    }
                }
            }
            val now = System.nanoTime()
            if (now - inc.lastProgress > PROGRESS_INTERVAL_NS) {
                val held = inc.progressBytes()
                if (inc.lastProgress != 0L) inc.rate = (held - inc.lastProgressBytes) * 1_000_000_000L / (now - inc.lastProgress)
                inc.lastProgress = now; inc.lastProgressBytes = held
                progress(inc.id, peer, "in", held, o.size, inc.rate)
            }
        }
    }

    private suspend fun onDone(peer: NodeId, d: Done) {
        val inc = incoming[d.transferId] ?: return
        if (inc.peer != peer) return
        if (d.sent < 0 || inc.roundBytes >= d.sent) { finishRound(inc, peer); return }
        // DONE overtook chunks still queued on the bulk stream. Wait for them off the dispatch path (blocking here
        // would stall the very chunks we are waiting for), giving up on 5 s without progress.
        if (inc.awaitingDone) return
        inc.awaitingDone = true
        ctx.scope.launch {
            try {
                var last = inc.roundBytes; var idleSince = System.nanoTime()
                while (inc.roundBytes < d.sent && inc.state == TransferState.ACTIVE) {
                    delay(10)
                    if (inc.roundBytes != last) {
                        last = inc.roundBytes; idleSince = System.nanoTime()
                    } else if (System.nanoTime() - idleSince > DONE_GRACE_NS) {
                        break
                    }
                }
                if (inc.state == TransferState.ACTIVE) finishRound(inc, peer)
            } finally {
                inc.awaitingDone = false
            }
        }
    }

    private suspend fun finishRound(inc: Incoming, peer: NodeId) {
        val o = inc.offer
        if (inc.finalRef != null && inc.state == TransferState.ACTIVE && inc.partRef == null) { // dedup path
            completeIncoming(inc, inc.finalRef!!); sendTo(peer, VERIFY, Verify(inc.id, true)); return
        }
        var verify: Verify
        inc.lock.withLock {
            val part = inc.part ?: return
            part.force(); saveManifest(inc)
            val missing = (0 until o.chunks).filter { !inc.received.get(it) }
            if (missing.isNotEmpty()) {
                inc.roundBytes = 0 // the top-up round starts now
                verify = Verify(inc.id, false, missing.toIntArray())
            } else if (!rootHashOf(part, o.size).contentEquals(o.rootHash)) {
                // All chunks verified but the whole doesn't: this is a real bug somewhere. Clear and resend everything.
                ctx.log.error("ROOT HASH MISMATCH on ${inc.id} with every chunk verified — requesting a full resend", null)
                inc.received.clear(); saveManifest(inc); inc.roundBytes = 0
                verify = Verify(inc.id, false, (0 until o.chunks).toList().toIntArray(), "Verification failed, retrying")
            } else {
                val finalRef = dest.finalize(part, o.name)
                inc.part = null
                completeIncoming(inc, finalRef)
                verify = Verify(inc.id, true)
            }
        }
        sendTo(peer, VERIFY, verify)
    }

    private fun completeIncoming(inc: Incoming, finalRef: String) {
        inc.finalRef = finalRef; inc.state = TransferState.COMPLETE
        saveManifest(inc)
        db.exec("INSERT OR REPLACE INTO done_hashes(root_hash, final_ref, size) VALUES (?,?,?)", Hex.encode(inc.offer.rootHash), finalRef, inc.offer.size)
        emitState(viewOf(inc))
        ctx.events.emit("files.complete", buildJsonObject {
            put("transferId", inc.id); put("peer", inc.peer); put("name", inc.offer.name); put("direction", "in"); put("location", finalRef)
        })
    }

    private fun rootHashOf(part: PartFile, size: Long): ByteArray {
        val h = Blake3Stream(); val buf = ByteArray(PIECE); var off = 0L
        while (off < size) { val n = part.read(off, buf, 0, minOf(PIECE.toLong(), size - off).toInt()); if (n <= 0) break; h.update(buf, 0, n); off += n }
        return h.digest()
    }

    private suspend fun onCancel(peer: NodeId, c: Cancel) {
        outgoing[c.transferId]?.takeIf { it.peer == peer }?.let { o ->
            o.cancelled = true; o.reply.trySend(c)
            setOutState(o, if (c.failed) TransferState.FAILED else TransferState.CANCELLED, c.reason)
        }
        (incoming[c.transferId] ?: loadIncoming(c.transferId))?.takeIf { it.peer == peer && !it.state.terminal }?.let { i ->
            i.lock.withLock {
                closePart(i, false); i.partRef?.let { dest.deletePart(it) }
                i.state = TransferState.CANCELLED; i.error = c.reason; saveManifest(i)
            }
            emitState(viewOf(i))
        }
    }

    private suspend fun onPause(peer: NodeId, p: Pause) {
        outgoing[p.transferId]?.takeIf { it.peer == peer }?.let { o -> o.reply.trySend(p); setOutState(o, TransferState.WAITING) }
        incoming[p.transferId]?.takeIf { it.peer == peer && it.state == TransferState.ACTIVE }?.let { i ->
            i.lock.withLock { closePart(i, true); i.state = TransferState.WAITING; saveManifest(i) }
            emitState(viewOf(i))
        }
    }

    private fun closePart(inc: Incoming, save: Boolean) {
        inc.part?.let { runCatching { if (save) it.force() }; runCatching { it.close() } }
        inc.part = null
        inc.hasher = null; inc.hashChunk = -1
    }

    // ------------------------------------------------------------------ persistence

    private fun insertManifest(inc: Incoming) {
        db.exec(
            "INSERT OR REPLACE INTO incoming(transfer_id, peer, offer, part_ref, received, started_at, last_activity_at, state, final_ref, error) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?)",
            inc.id, inc.peer, Wire.encodeBody(FileOffer.serializer(), inc.offer), inc.partRef, inc.received.toByteArray(),
            WallClock.nowMs(), WallClock.nowMs(), inc.state.name, inc.finalRef, inc.error)
    }

    private fun saveManifest(inc: Incoming) {
        db.exec("UPDATE incoming SET part_ref=?, received=?, last_activity_at=?, state=?, final_ref=?, error=? WHERE transfer_id=?",
            inc.partRef, inc.received.toByteArray(), WallClock.nowMs(), inc.state.name, inc.finalRef, inc.error, inc.id)
    }

    private fun loadIncoming(id: String): Incoming? = db.one(
        "SELECT peer, offer, part_ref, received, state, final_ref, error FROM incoming WHERE transfer_id=?", id,
    ) { r ->
        Incoming(id, r.str(0)!!, Wire.decodeBody(FileOffer.serializer(), r.bytes(1)!!), r.str(2), BitSet.valueOf(r.bytes(3) ?: ByteArray(0))).also {
            it.state = TransferState.valueOf(r.str(4)!!); it.finalRef = r.str(5); it.error = r.str(6)
        }
    }?.also { incoming.putIfAbsent(id, it) }?.let { incoming[id] }

    /** Incomplete manifests idle for 7 days are swept and their `.part` deleted (file-transfer.md "Persistence"). */
    private fun sweepStale() {
        val cutoff = WallClock.nowMs() - ctx.config.long("stale_days", 7) * 86_400_000L
        db.query("SELECT transfer_id, part_ref FROM incoming WHERE state IN (?,?) AND last_activity_at < ?",
            TransferState.WAITING.name, TransferState.PAUSED.name, cutoff) { it.str(0)!! to it.str(1) }.forEach { (id, ref) ->
            ref?.let { dest.deletePart(it) }
            db.exec("UPDATE incoming SET state=?, error=? WHERE transfer_id=?", TransferState.FAILED.name, "expired after idle", id)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun viewOf(i: Incoming) = TransferView(i.id, Direction.IN, i.peer, Names.sanitize(i.offer.name), i.offer.size,
        when (i.state) { TransferState.COMPLETE -> i.offer.size; TransferState.ACTIVE -> i.progressBytes(); else -> i.bytesHeld() },
        i.state, i.rate, i.error, i.finalRef,
        dev.connect.core.envelope.Ulid.timestampMs(i.id))

    private fun emitState(v: TransferView) = ctx.events.emit("files.state", Json.encodeToJsonElement(v) as JsonObject)

    private fun progress(id: String, peer: NodeId, dir: String, bytes: Long, total: Long, rate: Long) =
        ctx.events.emit("files.progress", buildJsonObject {
            put("transferId", id); put("peer", peer); put("direction", dir); put("bytes", bytes); put("total", total); put("rate", rate)
        })

    private suspend fun sendTo(peer: NodeId, type: String, body: Any) {
        @Suppress("UNCHECKED_CAST")
        val bytes = when (body) {
            is Accept -> Wire.encodeBody(Accept.serializer(), body)
            is Reject -> Wire.encodeBody(Reject.serializer(), body)
            is Have -> Wire.encodeBody(Have.serializer(), body)
            is Done -> Wire.encodeBody(Done.serializer(), body)
            is Verify -> Wire.encodeBody(Verify.serializer(), body)
            is Cancel -> Wire.encodeBody(Cancel.serializer(), body)
            is Pause -> Wire.encodeBody(Pause.serializer(), body)
            else -> error("not a files message: $body")
        }
        sendRaw(peer, type, bytes, StreamClass.CONTROL, null)
    }

    private suspend fun sendRaw(peer: NodeId, type: String, payload: ByteArray, cls: StreamClass, corr: String?) {
        try {
            ctx.send(peer, ctx.envelope(type, typeCaps.getValue(type), cls, payload, peer, corr))
        } catch (e: dev.connect.core.plugin.CapabilityDenied) {
            throw e
        } catch (e: Exception) {
            ctx.log.debug("send $type to $peer failed: ${e.message}")
            if (type == CHUNK || type == OFFER) throw e
        }
    }

    private fun fullBitmap(n: Int) = BitSet(n).also { it.set(0, n) }.toByteArray()
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    companion object {
        const val ID = "files"
        const val OFFER = "file.offer"; const val ACCEPT = "file.accept"; const val REJECT = "file.reject"
        const val HAVE = "file.have"; const val CHUNK = "file.chunk"; const val DONE = "file.done"
        const val VERIFY = "file.verify"; const val CANCEL = "file.cancel"; const val PAUSE = "file.pause"
        val TYPES = listOf(OFFER, ACCEPT, REJECT, HAVE, CHUNK, DONE, VERIFY, CANCEL, PAUSE)
        const val RECV = "file.recv"; const val SEND = "file.send"
        /** file-transfer.md "Failure modes" — what the user sees when the cap goes away mid-transfer. */
        const val PERMISSION_REMOVED = "Permission removed"
        const val PIECE = 256 * 1024
        const val MIN_PIECE = 16 * 1024
        const val SAVE_EVERY_CHUNKS = 32
        const val SAVE_EVERY_MS = 2_000L
        const val TAIL_WINDOW = 64
        const val DONE_GRACE_NS = 5_000_000_000L
        const val PROGRESS_INTERVAL_NS = 250_000_000L // ≤ 4 progress events per second per transfer
        const val ACCEPT_TIMEOUT_MS = 120_000L
        const val VERIFY_TIMEOUT_MS = 600_000L

        /** ENOSPC from a desktop file, a SAF document (ErrnoException) or Windows ("not enough space on the disk"). */
        fun isNoSpace(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(5).any { t ->
            val m = t.message?.lowercase() ?: return@any false
            "no space left" in m || "enospc" in m || "not enough space" in m || "disk full" in m
        }

        fun human(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
            b >= 1L shl 10 -> "%.1f KB".format(b / (1L shl 10).toDouble())
            else -> "$b B"
        }

        val MIGRATIONS: List<List<String>> = listOf(listOf(
            """CREATE TABLE IF NOT EXISTS outgoing(transfer_id TEXT PRIMARY KEY, peer TEXT NOT NULL, source_ref TEXT NOT NULL,
               name TEXT NOT NULL, size INTEGER NOT NULL, mtime INTEGER NOT NULL, state TEXT NOT NULL, error TEXT,
               created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS incoming(transfer_id TEXT PRIMARY KEY, peer TEXT NOT NULL, offer BLOB NOT NULL,
               part_ref TEXT, received BLOB, started_at INTEGER NOT NULL, last_activity_at INTEGER NOT NULL,
               state TEXT NOT NULL, final_ref TEXT, error TEXT)""",
            """CREATE TABLE IF NOT EXISTS index_cache(source_ref TEXT NOT NULL, size INTEGER NOT NULL, mtime INTEGER NOT NULL,
               idx BLOB NOT NULL, PRIMARY KEY(source_ref, size, mtime))""",
            """CREATE TABLE IF NOT EXISTS done_hashes(root_hash TEXT PRIMARY KEY, final_ref TEXT NOT NULL, size INTEGER NOT NULL)""",
        ))
    }
}

@kotlinx.serialization.Serializable
internal class CachedIndex(val boundaries: LongArray, val hashes: ByteArray, val rootHash: ByteArray) {
    fun toIndex(size: Long) = FastCdc.Index(size, boundaries, hashes, rootHash)
}
