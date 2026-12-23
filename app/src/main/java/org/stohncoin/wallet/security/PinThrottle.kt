package org.stohncoin.wallet.security

/**
 * Attempt throttling for the app-lock PIN.
 *
 * Policy: the first [FREE_ATTEMPTS] failures are free; every failure after that blocks further
 * attempts for a doubling backoff starting at [BASE_BACKOFF_MILLIS] and capped at
 * [MAX_BACKOFF_MILLIS]. A single success clears the counter.
 *
 * The three values are a security decision and are pinned by `PinThrottleTest`. This test branch
 * carries the proposed values from the decision table in `docs/APP_LOCK_DEVICE_MATRIX.md`
 * (8 free attempts, a 60-second first delay, a 60-minute cap) so rows 1–5 of the device matrix
 * can be run against them. Do not merge this branch: the values stay conservative until the
 * on-device matrix has run and passed.
 *
 * Kept as a pure state machine so the policy can be unit-tested and persisted verbatim.
 *
 * A block is recorded against two clocks. The wall clock survives a reboot but can be moved by
 * whoever holds the device, which is enough to cut a lockout short; a monotonic elapsed-time clock
 * cannot be moved by user space but restarts at boot. The elapsed deadline decides while the
 * elapsed clock is still ahead of the instant the block was set, so winding the device clock
 * forward or backward changes nothing.
 *
 * If the elapsed clock has gone backwards the device rebooted, so the time served before the
 * reboot cannot be measured. The block is then re-served from boot time: uptime counts towards it
 * whatever the wall clock claims, so a reboot followed by a clock change cannot shorten a block,
 * and the result never exceeds the block the failure recorded, so moving the clock backward cannot
 * extend one either. This is the weaker half of the policy and `SECURITY.md` says so.
 *
 * A reboot is recorded once it is seen ([State.elapsedStale]), because after it the persisted
 * elapsed deadline describes a previous boot. Without that record the deadline would look valid
 * again as soon as today's uptime passes the old anchor, and the block would be re-armed for its
 * full delay part-way through being served. A stale deadline is therefore never consulted; the
 * block is measured from uptime until it runs out, so one reboot costs one block, not two.
 */
object PinThrottle {
    const val FREE_ATTEMPTS = 8
    const val BASE_BACKOFF_MILLIS = 60_000L
    const val MAX_BACKOFF_MILLIS = 60L * 60_000L

    data class State(
        val failures: Int = 0,
        val blockedUntilWall: Long = 0L,
        val blockedUntilElapsed: Long = 0L,
        val elapsedAnchor: Long = 0L,
        /** True once a reboot has been observed: the elapsed deadline belongs to an earlier boot. */
        val elapsedStale: Boolean = false
    )

    fun isBlocked(state: State, now: Long, elapsedNow: Long): Boolean =
        remainingMillis(state, now, elapsedNow) > 0L

    fun remainingMillis(state: State, now: Long, elapsedNow: Long): Long {
        if (state.blockedUntilWall <= 0L && state.blockedUntilElapsed <= 0L) return 0L
        // A missing elapsed deadline is a record written before that clock was tracked; it can only
        // be judged by the wall clock.
        if (state.blockedUntilElapsed <= 0L) return (state.blockedUntilWall - now).coerceAtLeast(0L)
        if (!state.elapsedStale && elapsedNow >= state.elapsedAnchor) {
            return (state.blockedUntilElapsed - elapsedNow).coerceAtLeast(0L)
        }
        // The elapsed clock went backwards, so the device rebooted and whatever part of the block
        // had already been served is unknowable. Serve it again from boot: uptime spent since the
        // reboot counts even when the wall clock has been moved past the deadline, and the wall
        // clock is still believed when it asks for longer. Capping at the recorded delay keeps a
        // clock moved backwards from stretching the block without bound. The same arithmetic runs
        // while the deadline stays stale, which is what stops the old anchor from re-arming the
        // block once uptime grows past it.
        val delay = (state.blockedUntilElapsed - state.elapsedAnchor).coerceAtLeast(0L)
        val sinceBoot = (delay - elapsedNow).coerceAtLeast(0L)
        val wallRemaining = (state.blockedUntilWall - now).coerceAtLeast(0L)
        return maxOf(wallRemaining, sinceBoot).coerceAtMost(delay)
    }

    fun afterFailure(state: State, now: Long, elapsedNow: Long): State {
        val failures = state.failures + 1
        // The failure itself is free at the limit: FREE_ATTEMPTS bad PINs cost nothing, the next blocks.
        if (failures <= FREE_ATTEMPTS) return State(failures = failures)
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
        // The first failure past the free attempts is the first to block, and it gets the base
        // delay rather than double it.
        val over = failures - FREE_ATTEMPTS - 1
        if (over < 0) return 0L
        var delay = BASE_BACKOFF_MILLIS
        repeat(over.coerceAtMost(16)) { delay = (delay * 2).coerceAtMost(MAX_BACKOFF_MILLIS) }
        return delay.coerceAtMost(MAX_BACKOFF_MILLIS)
    }
}
