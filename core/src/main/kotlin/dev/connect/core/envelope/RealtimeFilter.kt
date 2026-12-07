package dev.connect.core.envelope

/**
 * Receiver-side sequence and staleness filter for REALTIME messages (message-envelope.md).
 *
 * - `seq` <= highest seen for (sender, type) → drop (out-of-order position data is stale by definition).
 * - `now - ts` > staleness budget → drop. Disabled until the clock is synced (clock-sync.md "Behaviour before sync").
 *
 * Hot-path note: two-level map keyed by existing String instances; no allocation per accepted message once a
 * (sender, type) pair has been seen.
 */
class RealtimeFilter(private val stalenessBudgetMicros: Long = DEFAULT_STALENESS_US) {
    enum class Verdict { ACCEPT, DROP_DUPLICATE, DROP_OUT_OF_ORDER, DROP_STALE }

    private val highest = HashMap<String, HashMap<String, LongArray>>(8)

    @Volatile var accepted = 0L; private set
    @Volatile var dropped = 0L; private set
    @Volatile var duplicates = 0L; private set
    @Volatile var outOfOrder = 0L; private set
    @Volatile var stale = 0L; private set

    /**
     * @param localTsOfMessage the message's `ts` converted into the local frame, or null if the clock is not synced
     *   (then staleness is not enforced — better a slightly stale cursor than no input for two seconds).
     * @param nowLocalMicros now, in the local frame.
     */
    fun check(env: Envelope, localTsOfMessage: Long?, nowLocalMicros: Long): Verdict {
        val perSender = highest.getOrPut(env.from) { HashMap(8) }
        val slot = perSender.getOrPut(env.type) { longArrayOf(Long.MIN_VALUE) }
        val last = slot[0]
        if (env.seq == last) { dropped++; duplicates++; return Verdict.DROP_DUPLICATE }
        if (env.seq < last) { dropped++; outOfOrder++; return Verdict.DROP_OUT_OF_ORDER }
        slot[0] = env.seq // advance even when stale: anything older is staler still
        if (localTsOfMessage != null && nowLocalMicros - localTsOfMessage > stalenessBudgetMicros) {
            dropped++; stale++
            return Verdict.DROP_STALE
        }
        accepted++
        return Verdict.ACCEPT
    }

    /** Sequence numbers restart at 0 for every session. */
    fun resetPeer(from: String) { highest.remove(from) }

    companion object { const val DEFAULT_STALENESS_US = 50_000L }
}
