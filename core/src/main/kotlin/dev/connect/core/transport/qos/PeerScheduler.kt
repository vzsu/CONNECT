package dev.connect.core.transport.qos

import dev.connect.core.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The physical side of one peer link. Implemented by the loopback simulator and by the socket transport.
 * All frames handed over here are final wire bytes (already encoded, encrypted, length-prefixed where needed).
 */
interface LinkIo {
    /** Best-effort, non-blocking datagram. Returns false when no datagram path exists. */
    fun sendDatagram(frame: ByteArray): Boolean

    /** Reliable, ordered. */
    suspend fun writeControl(frame: ByteArray)

    /** Reliable stream write of a slice of a bulk frame. */
    suspend fun writeBulk(bytes: ByteArray, off: Int, len: Int)
}

/**
 * Per-peer class scheduler — quic-streams-qos.md "The scheduler".
 *
 * Priority is structural rather than a loop over one output:
 *  1. REALTIME is sent synchronously from a depth-1 slot by whichever caller wins the drain flag. It never waits
 *     for anything else in the application and is never queued.
 *  2. CONTROL has its own ordered writer and its own stream, so bulk bytes can never sit in front of it.
 *  3. BULK has its own writer, sliced to 64 KB and gated by [BulkPacer] so the shared network queue stays short.
 *
 * No lock is shared between the realtime path and the bulk path.
 */
class PeerScheduler(
    private val io: LinkIo,
    val pacer: BulkPacer,
    scope: CoroutineScope,
    /** Called when datagrams are unavailable: realtime falls back to the control stream (newest only). */
    private val realtimeFallback: ((ByteArray) -> Unit)? = null,
) {
    private val realtime = RealtimeSlotSet<ByteArray>()
    private val draining = AtomicBoolean(false)
    private val control = Channel<ByteArray>(TransportConfig.CONTROL_CAPACITY)
    private val bulk = Channel<ByteArray>(1)

    val realtimeSent = AtomicLong()
    val controlSent = AtomicLong()
    val bulkBytesSent = AtomicLong()
    @Volatile var bulkActiveUntilNanos = 0L; private set

    private val jobs: List<Job> = listOf(
        scope.launch {
            for (f in control) {
                io.writeControl(f)
                controlSent.incrementAndGet()
            }
        },
        scope.launch {
            for (f in bulk) {
                var off = 0
                while (off < f.size) {
                    val n = minOf(TransportConfig.BULK_SLICE, f.size - off)
                    pacer.acquire(n)
                    bulkActiveUntilNanos = System.nanoTime() + 500_000_000L
                    io.writeBulk(f, off, n)
                    bulkBytesSent.addAndGet(n.toLong())
                    off += n
                }
            }
        },
    )

    val bulkActive: Boolean get() = System.nanoTime() < bulkActiveUntilNanos

    /** Overwrite semantics: if the previous datagram for [type] has not gone out yet, it is replaced. */
    fun sendRealtime(type: String, frame: ByteArray) {
        if (frame.size > TransportConfig.MAX_DATAGRAM) {
            if (TransportConfig.debug) throw IllegalArgumentException("realtime frame ${frame.size}B > ${TransportConfig.MAX_DATAGRAM}B")
            return // never fragment realtime; drop
        }
        realtime.slot(type).offer(frame)
        // Whoever wins the flag drains. Re-check after releasing so an offer that raced the release is never stranded
        // (a stranded final cursor position would leave the pointer short of where the mouse stopped).
        while (realtime.hasPending()) {
            if (!draining.compareAndSet(false, true)) return
            try {
                realtime.drain { f ->
                    if (io.sendDatagram(f)) realtimeSent.incrementAndGet()
                    else realtimeFallback?.invoke(f)
                }
            } finally {
                draining.set(false)
            }
        }
    }

    suspend fun sendControl(frame: ByteArray) = control.send(frame)
    fun trySendControl(frame: ByteArray): Boolean = control.trySend(frame).isSuccess
    suspend fun sendBulk(frame: ByteArray) = bulk.send(frame)

    val realtimeOverwritten: Long get() = realtime.overwritten

    fun close() {
        control.close(); bulk.close()
        jobs.forEach { it.cancel() }
    }
}
