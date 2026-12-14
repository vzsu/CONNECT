package dev.connect.plugins.media

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.CapabilityDenied
import dev.connect.core.plugin.PluginContext
import dev.connect.core.storage.ImageCache
import dev.connect.core.transport.PeerUnavailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Leading edge now, then at most one run per [gapMs] with the latest state (a burst of OS callbacks — title, then
 * artist, then artwork — becomes one message). Monotonic time, so a wall-clock step cannot hold anything back.
 */
internal class Coalescer(private val scope: CoroutineScope, private val gapMs: Long, private val action: suspend () -> Unit) {
    @Volatile private var lastNanos = Long.MIN_VALUE / 2
    @Volatile private var pending: Job? = null

    fun poke() {
        val now = System.nanoTime()
        val wait = gapMs - (now - lastNanos) / NANOS_PER_MS
        if (wait <= 0) {
            lastNanos = now
            scope.launch { action() }
            return
        }
        if (pending?.isActive == true) return
        pending = scope.launch {
            delay(wait)
            lastNanos = System.nanoTime()
            action()
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

/**
 * Everything the media plugin puts on the wire. State goes out **only when it changed** ([MediaBook.material]) —
 * never on a timer; receivers extrapolate the playhead from `positionUpdatedAt`.
 */
internal class Outbox(private val ctx: PluginContext, private val book: MediaBook, private val art: ImageCache) {
    @Volatile private var lastSent: MediaUpdate? = null
    private val broadcaster = Coalescer(ctx.scope, SEND_GAP_MS) { broadcastIfChanged() }

    /** Art we asked a peer for and have not received yet ("peer|hash"), so a burst of states asks once. */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    fun localChanged() = broadcaster.poke()

    fun forget(peer: NodeId) = asked.removeIf { it.startsWith("$peer|") }

    private suspend fun broadcastIfChanged() {
        val update = book.localUpdate()
        if (!MediaBook.material(lastSent, update, ctx.clock.nowMicros())) return
        lastSent = update
        // null = every up peer that holds media.read over us; the host skips the rest.
        send(null, MediaPlugin.STATE, MediaPlugin.READ, Wire.body(update))
    }

    suspend fun stateTo(peer: NodeId) = send(peer, MediaPlugin.STATE, MediaPlugin.READ, Wire.body(book.localUpdate()))

    suspend fun sync(peer: NodeId) = send(peer, MediaPlugin.SYNC, MediaPlugin.READ, Wire.body(SyncRequest()))

    suspend fun askArt(peer: NodeId, hash: String) {
        if (asked.add("$peer|$hash")) send(peer, MediaPlugin.ART_REQ, MediaPlugin.READ, Wire.body(ArtRequest(hash)))
    }

    /** Only the artwork of a session we are showing right now — the cache is not a catalogue for peers to browse. */
    suspend fun artTo(peer: NodeId, hash: String) {
        if (book.sessionsOf(ctx.selfId).none { it.artworkHash == hash }) return
        val bytes = art.get(hash) ?: return
        send(peer, MediaPlugin.ART, MediaPlugin.READ, Wire.body(ArtBlob(hash, bytes)))
    }

    fun received(peer: NodeId, hash: String) = asked.remove("$peer|$hash")

    /** A control command for [peer]. Throws [CapabilityDenied] when we do not hold `media.control` over it. */
    suspend fun command(peer: NodeId, cmd: MediaCommand) =
        ctx.send(peer, ctx.envelope(MediaPlugin.COMMAND, MediaPlugin.CONTROL, StreamClass.CONTROL, Wire.body(cmd), peer, null))

    private suspend fun send(to: NodeId?, type: String, cap: String, body: ByteArray) {
        try {
            ctx.send(to, ctx.envelope(type, cap, StreamClass.CONTROL, body, to, null))
        } catch (e: CapabilityDenied) {
            ctx.log.debug("$type not sent: ${e.message}") // revoked between the check and now; the grant event follows
        } catch (e: PeerUnavailable) {
            ctx.log.debug("$type not sent: ${e.message}") // went down; onPeerUp sends a fresh state
        }
    }

    private companion object {
        const val SEND_GAP_MS = 150L
    }
}
