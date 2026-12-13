package edu.cornell.cs.multilist.sharing

/** Schedules foreground sync attempts against a monotonic millisecond clock. */
class SyncCadence {
    private var lastInteraction = 0L
    private var lastAttempt = -MIN_INTERVAL
    private var nextAttempt = 0L

    /** Return to the minimum interval after a user interaction or resume. */
    fun interacted(now: Long) {
        lastInteraction = now
        nextAttempt = minOf(nextAttempt, lastAttempt + MIN_INTERVAL)
    }

    /** Back off by the current idle time, up to five minutes. */
    fun attempted(now: Long) {
        lastAttempt = now
        val idleInterval = maxOf(MIN_INTERVAL, now - lastInteraction)
        nextAttempt = now + minOf(MAX_INTERVAL, idleInterval)
    }

    /** Return the delay until the next automatic attempt. */
    fun delay(now: Long): Long = maxOf(0L, nextAttempt - now)

    private companion object {
        const val MIN_INTERVAL = 5_000L
        const val MAX_INTERVAL = 5 * 60_000L
    }
}
