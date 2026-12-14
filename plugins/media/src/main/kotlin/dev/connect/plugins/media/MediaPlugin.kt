package dev.connect.plugins.media

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import dev.connect.core.plugin.PluginHealth
import dev.connect.core.storage.ImageCache
import dev.connect.core.time.WallClock
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Media (notifications-media-calls.md §2): what is playing on every device, with transport controls both ways.
 *
 * Grants, in capability-model.md's direction (granted *over* the device the music plays on):
 * - `media.read` over the phone lets the PC see what the phone plays — `media.state` and `media.art` are report types,
 *   so the host checks that the **receiver** holds it over the sender.
 * - `media.control` over the phone lets the PC play/pause/skip it — `media.command` is checked the ordinary way.
 * Both are persistent but **off for a newly paired device**.
 *
 * Privacy: titles, artists and artwork are never logged, audited or persisted beyond the size-capped artwork cache.
 */
class MediaPlugin(private val source: MediaSource) : Plugin {
    override val decl = PluginDecl(id = ID, version = 1, sends = TYPES, receives = TYPES)
    override val typeCaps = mapOf(STATE to READ, ART to READ, SYNC to READ, ART_REQ to READ, COMMAND to CONTROL)
    override val reportTypes = setOf(STATE, ART)

    private lateinit var hub: MediaHub

    override suspend fun onStart(ctx: PluginContext) {
        hub = MediaHub(ctx, source)
        ctx.scope.launch { source.status.collect { hub.statusChanged(it) } }
        ctx.scope.launch { source.sessions.collect { hub.local(it) } }
        source.start(ctx.scope)
    }

    override suspend fun onStop() = source.close()

    override suspend fun onPeerUp(peer: PeerHandle) = hub.peerUp(peer)

    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) = hub.peerDown(peer)

    override suspend fun onCapsChanged(peer: PeerHandle) = hub.capsChanged(peer)

    override suspend fun handle(peer: PeerHandle, env: Envelope) = hub.handle(peer, env)

    override fun state(): JsonElement = hub.view()

    override suspend fun command(name: String, args: JsonObject): JsonElement? = hub.command(name, args)

    companion object {
        const val ID = "media"
        const val STATE = "media.state"
        const val COMMAND = "media.command"
        const val SYNC = "media.sync"
        const val ART_REQ = "media.artReq"
        const val ART = "media.art"
        const val READ = "media.read"
        const val CONTROL = "media.control"
        val TYPES = listOf(STATE, COMMAND, SYNC, ART_REQ, ART)

        /** The local API event: the whole view, on every change. */
        const val EVENT = "media.changed"
        const val EVENT_GAP_MS = 100L

        /** At most this many sessions per device (§2: "do not show six players at once" — and do not ship them either). */
        const val MAX_SESSIONS = 8
        const val MAX_TEXT = 256
    }
}

/** The plugin's state and behaviour, kept apart from the [Plugin] callbacks. */
internal class MediaHub(private val ctx: PluginContext, private val source: MediaSource) {
    private val art = ImageCache(ctx.storage.dir.resolve("art"))
    private val book = MediaBook(ctx.selfId)
    private val out = Outbox(ctx, book, art)
    private val notifier = Coalescer(ctx.scope, MediaPlugin.EVENT_GAP_MS) { ctx.events.emit(MediaPlugin.EVENT, view()) }

    @Volatile private var status: SourceStatus = SourceStatus.None

    /** Peers that hold `media.read` over us and have been sent our state. */
    private val sharedWith = ConcurrentHashMap.newKeySet<NodeId>()

    fun statusChanged(s: SourceStatus) {
        status = s
        ctx.reportHealth(
            when (s) {
                is SourceStatus.NeedsPermission -> PluginHealth.Degraded(s.reason)
                is SourceStatus.Unavailable -> PluginHealth.Degraded(s.reason)
                else -> PluginHealth.Ok
            },
        )
        notifier.poke()
    }

    fun local(list: List<LocalSession>) {
        val nowMicros = ctx.clock.nowMicros()
        val nowNanos = System.nanoTime()
        val states = list.take(MediaPlugin.MAX_SESSIONS).map { it.toWire(nowMicros, nowNanos, art) }
        book.put(ctx.selfId, "", states, WallClock.nowMs()) { it.positionUpdatedAt }
        out.localChanged()
        notifier.poke()
    }

    suspend fun peerUp(peer: PeerHandle) {
        if (MediaPlugin.READ in peer.caps && sharedWith.add(peer.id)) out.stateTo(peer.id)
        notifier.poke()
    }

    fun peerDown(peer: NodeId) {
        sharedWith.remove(peer)
        out.forget(peer)
        book.remove(peer)
        notifier.poke()
    }

    /** A grant changed mid-session: start or stop sharing, fetch or drop their state. */
    suspend fun capsChanged(peer: PeerHandle) {
        if (MediaPlugin.READ !in peer.caps) sharedWith.remove(peer.id)
        else if (sharedWith.add(peer.id)) out.stateTo(peer.id)
        if (MediaPlugin.READ !in peer.ourCaps) book.remove(peer.id)
        else if (peer.id !in book.devices()) out.sync(peer.id)
        notifier.poke()
    }

    suspend fun handle(peer: PeerHandle, env: Envelope) {
        when (env.type) {
            MediaPlugin.STATE -> remote(peer, env)
            MediaPlugin.SYNC -> out.stateTo(peer.id)
            MediaPlugin.ART_REQ -> out.artTo(peer.id, Wire.read<ArtRequest>(env.payload).hash)
            MediaPlugin.ART -> Wire.read<ArtBlob>(env.payload).let {
                out.received(peer.id, it.hash)
                if (art.putVerified(it.hash, it.bytes)) notifier.poke()
            }
            MediaPlugin.COMMAND -> Wire.read<MediaCommand>(env.payload).let { c ->
                // Only our own sessions: a stale id from before a track change falls back to "current".
                source.command(c.sessionId?.takeIf { book.has(ctx.selfId, it) }, c)
            }
        }
    }

    /** `media.state` from a peer. Its timestamps are in the peer's clock; anchor them in ours. */
    private suspend fun remote(peer: PeerHandle, env: Envelope) {
        val update = Wire.read<MediaUpdate>(env.payload)
        val states = update.sessions.take(MediaPlugin.MAX_SESSIONS).map { it.sanitized() }
        val synced = ctx.clock.isSynced(peer.id)
        val received = ctx.clock.nowMicros()
        book.put(peer.id, peer.displayName, states, WallClock.nowMs()) { s ->
            // Unsynced (the first second of a session): anchor at arrival, aged by how old it was when sent.
            if (synced) ctx.clock.toLocal(peer.id, s.positionUpdatedAt) else received - (env.ts - s.positionUpdatedAt)
        }
        states.mapNotNull { it.artworkHash }.filter { !art.has(it) }.forEach { out.askArt(peer.id, it) }
        notifier.poke()
    }

    fun view(): JsonElement =
        Json.encodeToJsonElement(buildView(book, art, ctx.peers(), ctx.clock.nowMicros(), WallClock.nowMs()).copy(source = status.json()))

    suspend fun command(name: String, args: JsonObject): JsonElement = when (name) {
        "control" -> control(args)
        "art" -> args.text("hash")?.let { h -> art.get(h)?.let { artJson(h, it) } } ?: JsonNull
        "sync" -> {
            out.sync(args.text("device") ?: throw IllegalArgumentException("device required"))
            JsonNull
        }
        else -> throw IllegalArgumentException("unknown media command $name")
    }

    /** `{device?, sessionId?, action, positionMs?, volume?}` — device omitted or ours runs locally. */
    private suspend fun control(args: JsonObject): JsonElement {
        val device = args.text("device") ?: ctx.selfId
        val cmd = parseCommand(args)
        val ok = if (device == ctx.selfId) {
            source.command(cmd.sessionId, cmd)
        } else {
            out.command(device, cmd)
            true
        }
        return buildJsonObject { put("ok", ok) }
    }
}

internal fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
