package dev.connect.core.time

/**
 * The only reader of the wall clock in core, plugins and the daemon (`checkWallClock` enforces it). Wall time is for
 * timestamps that are stored or shown — lastSeen, created_at, grant expiry, audit rows. Anything that measures an
 * interval uses System.nanoTime() instead, so a wall-clock jump (NTP, the user, a timezone bug) breaks nothing:
 * 09-testing/strategy.md `CLOCK_JUMP`.
 */
object WallClock {
    /** Test hook: the chaos suite moves the wall clock by an hour mid-session through this. */
    @Volatile var skewMs: Long = 0

    fun nowMs(): Long = System.currentTimeMillis() + skewMs
}
