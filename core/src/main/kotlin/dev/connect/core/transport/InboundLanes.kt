package dev.connect.core.transport

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Inbound frames in two lanes — quic-streams-qos.md "realtime never waits behind bulk", on the receive side too.
 *
 * REALTIME and CONTROL share an ordered priority lane ([Transport.incoming]); BULK has its own
 * ([Transport.incomingBulk]). The node consumes them in separate coroutines, so handling a bulk frame (decrypting,
 * hashing, writing, fsync) never delays a cursor event. Order within a lane is arrival order: no frame is ever
 * re-queued (the old single queue re-emitted overflow from fresh coroutines, which reordered frames under load).
 *
 * [bulkCapacity] bounds the bulk lane where the reader may block (a socket reader: blocking it is TCP flow control).
 * The loopback delivers every class from one simulator thread, which must not block, so it passes UNLIMITED.
 */
class InboundLanes(bulkCapacity: Int = 64) {
    private val priority = Channel<Pair<NodeId, Envelope>>(Channel.UNLIMITED)
    private val bulk = Channel<Pair<NodeId, Envelope>>(bulkCapacity)

    /**
     * Arrival time of clock-sync messages (clock-sync.md: t2 and t4 are taken "on receive"). The node handles a
     * message only when the lane gets to it; at session start that was 30–240 ms later on a 4-core Windows laptop, and
     * the wait went into one leg of every initial sample, skewing the offset well past the path asymmetry.
     */
    private val arrivals = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** System.nanoTime() when the clock message [envId] arrived, once; null for anything else. */
    fun takeArrivalNanos(envId: String): Long? = arrivals.remove(envId)

    /** @param mayBlock true on a dedicated stream-reader thread: a full bulk lane then pushes back on the sender. */
    fun offer(peer: NodeId, env: Envelope, mayBlock: Boolean) {
        if (env.type.startsWith(CLOCK_PREFIX)) {
            if (arrivals.size > MAX_ARRIVALS) arrivals.clear() // only reachable if the node stops consuming
            arrivals[env.id] = System.nanoTime()
        }
        if (env.cls != StreamClass.BULK) priority.trySend(peer to env)
        else if (mayBlock) bulk.trySendBlocking(peer to env)
        else bulk.trySend(peer to env)
    }

    /** Single consumer each. */
    val priorityFlow: Flow<Pair<NodeId, Envelope>> = priority.receiveAsFlow()
    val bulkFlow: Flow<Pair<NodeId, Envelope>> = bulk.receiveAsFlow()

    private companion object {
        const val CLOCK_PREFIX = "clock."
        const val MAX_ARRIVALS = 1024
    }
}
