package dev.connect.core.time

import java.util.ServiceLoader

/**
 * Fine timer resolution for the whole process, where the OS needs asking.
 *
 * Measured on Windows 11 with JDK 21: every timed wait (`LockSupport.parkNanos`, `Thread.sleep`, coroutine `delay`,
 * a `ScheduledExecutorService`) of 0.5–2 ms takes 15.5 ms at p50. A windowless process (the daemon, a test JVM) is
 * power-throttled and its `timeBeginPeriod` request is ignored. That one tick is most of NFR-1's 25 ms budget. It
 * also makes the bulk pacer read its own wake-up lag as queueing delay and collapse.
 *
 * Providers are found with [ServiceLoader] (as [dev.connect.core.session.crypto.SecretStoreProvider] is), so core
 * stays free of platform code: platform-windows registers one; on Linux and Android nothing is needed.
 */
interface TimerResolutionProvider {
    fun available(): Boolean

    /** Requests ~1 ms timers for this process. Returns a human-readable description of what was done. */
    fun request(): String
}

object TimerResolution {
    @Volatile private var result: String? = null

    /** Idempotent and cheap after the first call. Never throws: a coarse timer is slower, not broken. */
    fun request(): String = result ?: synchronized(this) {
        result ?: runCatching {
            ServiceLoader.load(TimerResolutionProvider::class.java).firstOrNull { it.available() }?.request()
                ?: "default (no provider needed)"
        }.getOrElse { "default (request failed: ${it.message})" }.also { result = it }
    }
}
