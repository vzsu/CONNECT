package dev.connect.platform.android.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serialises service resolution. Before Android 14, `NsdManager.resolveService` handles **one resolve at a time**: a
 * second concurrent call fails with `FAILURE_ALREADY_ACTIVE`, and a naive implementation silently loses every device
 * found while another was resolving — on a LAN with three CONNECT nodes, discovery then "sometimes works". This queue
 * runs one resolve at a time, retries the busy case with backoff, gives up on a resolve that never calls back, and
 * collapses duplicate submissions for the same service name. Plain coroutines, so it is unit-tested on the JVM.
 */
class ResolveQueue<T>(
    private val scope: CoroutineScope,
    private val key: (T) -> String,
    private val resolve: suspend (T) -> Outcome,
    private val retryDelayMs: Long = 250,
    private val maxAttempts: Int = 5,
    private val timeoutMs: Long = 8_000,
) {
    enum class Outcome { RESOLVED, BUSY, FAILED }

    private val lock = Mutex()
    private val pending = LinkedHashMap<String, T>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var worker: Job? = null

    fun start() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            for (ignored in wake) {
                while (true) {
                    val next = lock.withLock { pending.entries.firstOrNull()?.also { pending.remove(it.key) } } ?: break
                    runOne(next.value)
                }
            }
        }
    }

    private suspend fun runOne(item: T) {
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            when (withTimeoutOrNull(timeoutMs) { resolve(item) } ?: Outcome.FAILED) {
                Outcome.RESOLVED, Outcome.FAILED -> return
                Outcome.BUSY -> delay(retryDelayMs * attempt)
            }
        }
    }

    /** Queue [item]; a newer submission for the same key replaces an older one still waiting. */
    suspend fun submit(item: T) {
        lock.withLock { pending[key(item)] = item }
        wake.trySend(Unit)
    }

    /** The service disappeared before we got to it. */
    suspend fun cancel(key: String) { lock.withLock { pending.remove(key) } }

    suspend fun size() = lock.withLock { pending.size }

    fun stop() { worker?.cancel(); worker = null }
}
