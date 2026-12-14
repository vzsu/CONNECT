package dev.connect.plugins.input

import dev.connect.core.envelope.NodeId
import java.util.concurrent.ConcurrentHashMap

/**
 * Target-side bookkeeping, O(1) per event: the last applied sequence per peer for moves and scroll (latest-wins), and
 * what each peer holds down here so it can be released when that peer goes away.
 */
class InputGate {
    private val lastMove = ConcurrentHashMap<NodeId, Long>()
    private val lastScroll = ConcurrentHashMap<NodeId, Long>()
    private val held = ConcurrentHashMap<NodeId, MutableSet<Int>>()

    @Volatile var applied = 0L
        private set

    @Volatile var dropped = 0L
        private set

    fun freshMove(peer: NodeId, seq: Long) = fresh(lastMove, peer, seq)
    fun freshScroll(peer: NodeId, seq: Long) = fresh(lastScroll, peer, seq)

    private fun fresh(last: ConcurrentHashMap<NodeId, Long>, peer: NodeId, seq: Long): Boolean {
        val prev = last[peer] ?: Long.MIN_VALUE
        // A much smaller seq means the source restarted its counter: accept and resync.
        val ok = seq > prev || prev - seq > RESYNC_GAP
        if (ok) { last[peer] = seq; applied++ } else dropped++
        return ok
    }

    fun track(peer: NodeId, code: Int, down: Boolean) {
        val set = held.getOrPut(peer) { ConcurrentHashMap.newKeySet() }
        if (down) set += code else set -= code
    }

    fun peers(): List<NodeId> = held.keys.toList()

    /** Drops [peer]'s state and returns what it still held down. */
    fun forget(peer: NodeId): Set<Int> {
        lastMove.remove(peer); lastScroll.remove(peer)
        return held.remove(peer).orEmpty()
    }

    private companion object { const val RESYNC_GAP = 1_000_000L }
}
