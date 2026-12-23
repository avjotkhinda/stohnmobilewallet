package org.stohncoin.wallet.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinThrottleTest {
    private val now = 1_000_000L
    private val elapsed = 5_000L

    @Test
    fun attemptsBelowTheLimitAreNotBlocked() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) {
            state = PinThrottle.afterFailure(state, now, elapsed)
            assertFalse("attempt ${state.failures} should still be allowed", PinThrottle.isBlocked(state, now, elapsed))
            assertEquals(0L, PinThrottle.remainingMillis(state, now, elapsed))
        }
    }

    @Test
    fun theFailureAfterTheLimitBlocksForTheBaseBackoff() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) {
            state = PinThrottle.afterFailure(state, now, elapsed)
            assertFalse(
                "failure ${state.failures} is inside the free attempts",
                PinThrottle.isBlocked(state, now, elapsed)
            )
        }
        state = PinThrottle.afterFailure(state, now, elapsed)
        assertTrue(PinThrottle.isBlocked(state, now, elapsed))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, PinThrottle.remainingMillis(state, now, elapsed))
        assertFalse(
            "the block must expire",
            PinThrottle.isBlocked(state, now + PinThrottle.BASE_BACKOFF_MILLIS, elapsed + PinThrottle.BASE_BACKOFF_MILLIS)
        )
    }

    @Test
    fun backoffDoublesAndIsCapped() {
        assertEquals("the free attempts carry no delay", 0L, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 1))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS * 2, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 2))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS * 4, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 3))
        repeat(200) { extra ->
            val delay = PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 1 + extra)
            assertTrue("backoff must never exceed the cap", delay <= PinThrottle.MAX_BACKOFF_MILLIS)
            assertTrue("backoff must never be negative", delay >= 0L)
        }
        assertEquals("delays below the free limit carry no penalty", 0L, PinThrottle.backoffMillis(0))
    }

    @Test
    fun thePolicyValuesArePinned() {
        // Reviewed in docs/APP_LOCK_DEVICE_MATRIX.md. Raising the free attempts or shortening a
        // delay is a security decision, so it has to change a test, not only a constant.
        // Proposed values on the test branch for rows 1-5 of the device matrix. Do not merge.
        assertEquals(8, PinThrottle.FREE_ATTEMPTS)
        assertEquals(60_000L, PinThrottle.BASE_BACKOFF_MILLIS)
        assertEquals(60L * 60_000L, PinThrottle.MAX_BACKOFF_MILLIS)
    }

    @Test
    fun theDelayLadderIsPinned() {
        val expected = listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_920_000L, 3_600_000L)
        expected.forEachIndexed { index, delay ->
            assertEquals(
                "delay after failure ${PinThrottle.FREE_ATTEMPTS + 1 + index}",
                delay,
                PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 1 + index)
            )
        }
        // Past the cap every failure costs the same one hour, so the rate never improves for an attacker.
        assertEquals(3_600_000L, PinThrottle.backoffMillis(20))
        assertEquals(3_600_000L, PinThrottle.backoffMillis(200))
    }

    @Test
    fun twentyGuessesAccumulateToAtLeastSevenHours() {
        var total = 0L
        for (failures in (PinThrottle.FREE_ATTEMPTS + 1)..20) {
            total += PinThrottle.backoffMillis(failures)
        }
        assertEquals("20 guesses are 8 free and 12 blocked", 25_380_000L, total)
        assertTrue("20 guesses cost only ${total / 60_000} minutes", total >= 7L * 60L * 60_000L)
    }

    @Test
    fun successClearsTheCounter() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, elapsed) }
        assertTrue(PinThrottle.isBlocked(state, now, elapsed))
        val cleared = PinThrottle.afterSuccess()
        assertEquals(0, cleared.failures)
        assertFalse(PinThrottle.isBlocked(cleared, now, elapsed))
    }

    @Test
    fun repeatedFailuresExtendTheBlock() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, elapsed) }
        val extended = PinThrottle.afterFailure(state, now, elapsed)
        assertTrue(PinThrottle.remainingMillis(extended, now, elapsed) > PinThrottle.remainingMillis(state, now, elapsed))
    }

    @Test
    fun windingTheWallClockForwardDoesNotLiftTheBlock() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, elapsed) }

        // A day later by the wall clock, one second later by the monotonic clock.
        val movedForward = now + 24L * 60L * 60L * 1_000L
        assertTrue(
            "moving the device clock forward must not shorten a lockout",
            PinThrottle.isBlocked(state, movedForward, elapsed + 1_000L)
        )
    }

    @Test
    fun windingTheWallClockBackwardDoesNotExtendTheBlock() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, elapsed) }

        // The delay genuinely elapsed, whatever the wall clock now claims.
        val movedBackward = now - 24L * 60L * 60L * 1_000L
        assertFalse(
            "moving the device clock backward must not lock the user out",
            PinThrottle.isBlocked(
                state,
                movedBackward,
                elapsed + PinThrottle.BASE_BACKOFF_MILLIS
            )
        )
    }

    @Test
    fun aRestartedElapsedClockReServesTheBlockFromBoot() {
        // A device that had been up for ten minutes when the block was set.
        val uptime = 600_000L
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, uptime) }

        // Rebooted: the elapsed clock starts near zero, and the block is served from uptime.
        assertTrue(PinThrottle.isBlocked(state, now + 1_000L, 1L))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS - 1L, PinThrottle.remainingMillis(state, now + 1_000L, 1L))

        // With the wall clock untouched, either measure still holding the block keeps it: uptime
        // catches up first, the wall deadline second, and the wall clock asks for 29 seconds more.
        assertEquals(
            PinThrottle.BASE_BACKOFF_MILLIS - 1_000L,
            PinThrottle.remainingMillis(state, now + 1_000L, PinThrottle.BASE_BACKOFF_MILLIS)
        )
        assertFalse(
            "the block must lift once neither clock still has time left on it",
            PinThrottle.isBlocked(state, now + PinThrottle.BASE_BACKOFF_MILLIS, PinThrottle.BASE_BACKOFF_MILLIS)
        )
    }

    @Test
    fun aRebootFollowedByAForwardClockJumpStillServesTheBlock() {
        val uptime = 600_000L
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, uptime) }

        // The attack this guards against: reboot, then move the clock past the wall deadline.
        val movedForward = now + 24L * 60L * 60L * 1_000L
        assertTrue(
            "a reboot plus a clock change must not lift a lockout",
            PinThrottle.isBlocked(state, movedForward, 1L)
        )
        assertEquals(
            PinThrottle.BASE_BACKOFF_MILLIS - 1L,
            PinThrottle.remainingMillis(state, movedForward, 1L)
        )
    }

    @Test
    fun aRebootedBlockLiftsOnlyAfterItsDelayHasBeenServedAsUptime() {
        val uptime = 600_000L
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, uptime) }

        // The wall clock is useless here, so the uptime served since the reboot is the measure.
        val movedForward = now + 24L * 60L * 60L * 1_000L
        val halfServed = PinThrottle.BASE_BACKOFF_MILLIS / 2
        assertEquals(halfServed, PinThrottle.remainingMillis(state, movedForward, halfServed))
        assertEquals(0L, PinThrottle.remainingMillis(state, movedForward, PinThrottle.BASE_BACKOFF_MILLIS))
        assertTrue(PinThrottle.isBlocked(state, movedForward, PinThrottle.BASE_BACKOFF_MILLIS - 1L))
    }

    @Test
    fun aRebootedBlockIsNotReArmedWhenUptimePassesTheOldAnchor() {
        // Blocked after 20 seconds of uptime, for the base 60 second delay.
        val anchor = 20_000L
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, anchor) }
        // AppAuthManager records the reboot the first time it sees the clock go backwards.
        val stale = state.copy(elapsedStale = true)
        val movedForward = now + 24L * 60L * 60L * 1_000L

        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS - 1L, PinThrottle.remainingMillis(stale, movedForward, 1L))
        // At the old anchor the deadline must not be believed again: the uptime already served
        // counts, so 20 seconds of it leaves the rest of the delay, not a fresh full one.
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS - anchor, PinThrottle.remainingMillis(stale, movedForward, anchor))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS - 25_000L, PinThrottle.remainingMillis(stale, movedForward, 25_000L))
        assertEquals(0L, PinThrottle.remainingMillis(stale, movedForward, PinThrottle.BASE_BACKOFF_MILLIS))
        assertFalse(PinThrottle.isBlocked(stale, movedForward, PinThrottle.BASE_BACKOFF_MILLIS))

        // Never grows across the crossing, and never beyond the delay it recorded.
        var previous = Long.MAX_VALUE
        var uptimeSoFar = 0L
        while (uptimeSoFar <= PinThrottle.BASE_BACKOFF_MILLIS * 2) {
            val remaining = PinThrottle.remainingMillis(stale, movedForward, uptimeSoFar)
            assertTrue("remaining grew at uptime $uptimeSoFar", remaining <= previous)
            assertTrue("remaining exceeded the delay at uptime $uptimeSoFar", remaining <= PinThrottle.BASE_BACKOFF_MILLIS)
            previous = remaining
            uptimeSoFar += 1_000L
        }
    }

    @Test
    fun aRebootNeverHoldsTheBlockLongerThanTheDelayItRecorded() {
        val uptime = 600_000L
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { state = PinThrottle.afterFailure(state, now, uptime) }

        // A clock moved a year backwards must not turn a 60 second block into a year-long one.
        val movedBackward = now - 365L * 24L * 60L * 60L * 1_000L
        val remaining = PinThrottle.remainingMillis(state, movedBackward, 1L)
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, remaining)
        assertTrue(remaining <= PinThrottle.MAX_BACKOFF_MILLIS)
    }

    @Test
    fun aRecordWithoutAMonotonicDeadlineIsJudgedByTheWallClock() {
        // A block persisted by an earlier release has no elapsed fields; it must still be honoured.
        val legacy = PinThrottle.State(failures = PinThrottle.FREE_ATTEMPTS + 1, blockedUntilWall = now + 1_000L)

        assertTrue(PinThrottle.isBlocked(legacy, now, elapsed))
        assertFalse(PinThrottle.isBlocked(legacy, now + 1_000L, elapsed))
    }
}
