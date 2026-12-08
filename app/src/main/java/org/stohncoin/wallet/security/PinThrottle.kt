package org.stohncoin.wallet.security

/**
 * Attempt throttling for the app-lock PIN.
 *
 * Policy: the first [FREE_ATTEMPTS] failures are free; every failure after that blocks further
 * attempts for a doubling backoff starting at [BASE_BACKOFF_MILLIS] and capped at
 * [MAX_BACKOFF_MILLIS]. A single success clears the counter.
 *
 * Kept as a pure state machine so the policy can be unit-tested and persisted verbatim.
 *
 * A block is recorded against two clocks. The wall clock survives a reboot but can be moved by
 * whoever holds the device, which is enough to cut a lockout short; a monotonic elapsed-time clock
 * cannot be moved by user space but restarts at boot. The elapsed deadline decides while the
 * elapsed clock is still ahead of the instant the block was set, so winding the device clock
 * forward or backward changes nothing. If the elapsed clock has gone backwards the device rebooted,
 * and the persisted wall deadline is the only evidence left - a limitation stated in `SECURITY.md`
 * rather than hidden.
 */
object PinThrottle {
    const val FREE_ATTEMPTS = 5
    const val BASE_BACKOFF_MILLIS = 30_000L
    const val MAX_BACKOFF_MILLIS = 15L * 60_000L

    data class State(
        val failures: Int = 0,
        val blockedUntilWall: Long = 0L,
        val blockedUntilElapsed: Long = 0L,
        val elapsedAnchor: Long = 0L
    )

    fun isBlocked(state: State, now: Long, elapsedNow: Long): Boolean =
        remainingMillis(state, now, elapsedNow) > 0L

    fun remainingMillis(state: State, now: Long, elapsedNow: Long): Long {
        if (state.blockedUntilWall <= 0L && state.blockedUntilElapsed <= 0L) return 0L
        // A missing elapsed deadline is a record written before that clock was tracked; it can only
        // be judged by the wall clock.
        val monotonicTrusted = state.blockedUntilElapsed > 0L && elapsedNow >= state.elapsedAnchor
        val remaining = if (monotonicTrusted) {
            state.blockedUntilElapsed - elapsedNow
        } else {
            state.blockedUntilWall - now
        }
        return remaining.coerceAtLeast(0L)
    }

    fun afterFailure(state: State, now: Long, elapsedNow: Long): State {
        val failures = state.failures + 1
        if (failures < FREE_ATTEMPTS) return State(failures = failures)
        val delay = backoffMillis(failures)
        return State(
            failures = failures,
            blockedUntilWall = now + delay,
            blockedUntilElapsed = elapsedNow + delay,
            elapsedAnchor = elapsedNow
        )
    }

    fun afterSuccess(): State = State()

    /** Backoff applied for the given cumulative failure count; zero while attempts are still free. */
    fun backoffMillis(failures: Int): Long {
        val over = failures - FREE_ATTEMPTS
        if (over < 0) return 0L
        var delay = BASE_BACKOFF_MILLIS
        repeat(over.coerceAtMost(16)) { delay = (delay * 2).coerceAtMost(MAX_BACKOFF_MILLIS) }
        return delay.coerceAtMost(MAX_BACKOFF_MILLIS)
    }
}
