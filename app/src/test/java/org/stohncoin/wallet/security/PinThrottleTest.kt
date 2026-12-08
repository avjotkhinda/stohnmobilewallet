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
        repeat(PinThrottle.FREE_ATTEMPTS - 1) {
            state = PinThrottle.afterFailure(state, now, elapsed)
            assertFalse("attempt ${state.failures} should still be allowed", PinThrottle.isBlocked(state, now, elapsed))
            assertEquals(0L, PinThrottle.remainingMillis(state, now, elapsed))
        }
    }

    @Test
    fun reachingTheLimitBlocksForTheBaseBackoff() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }
        assertTrue(PinThrottle.isBlocked(state, now, elapsed))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, PinThrottle.remainingMillis(state, now, elapsed))
        assertFalse(
            "the block must expire",
            PinThrottle.isBlocked(state, now + PinThrottle.BASE_BACKOFF_MILLIS, elapsed + PinThrottle.BASE_BACKOFF_MILLIS)
        )
    }

    @Test
    fun backoffDoublesAndIsCapped() {
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS * 2, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 1))
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS * 4, PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + 2))
        repeat(200) { extra ->
            val delay = PinThrottle.backoffMillis(PinThrottle.FREE_ATTEMPTS + extra)
            assertTrue("backoff must never exceed the cap", delay <= PinThrottle.MAX_BACKOFF_MILLIS)
            assertTrue("backoff must never be negative", delay >= 0L)
        }
        assertEquals("delays below the free limit carry no penalty", 0L, PinThrottle.backoffMillis(0))
    }

    @Test
    fun successClearsTheCounter() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }
        assertTrue(PinThrottle.isBlocked(state, now, elapsed))
        val cleared = PinThrottle.afterSuccess()
        assertEquals(0, cleared.failures)
        assertFalse(PinThrottle.isBlocked(cleared, now, elapsed))
    }

    @Test
    fun repeatedFailuresExtendTheBlock() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }
        val extended = PinThrottle.afterFailure(state, now, elapsed)
        assertTrue(PinThrottle.remainingMillis(extended, now, elapsed) > PinThrottle.remainingMillis(state, now, elapsed))
    }

    @Test
    fun windingTheWallClockForwardDoesNotLiftTheBlock() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }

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
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }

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
    fun aRestartedElapsedClockFallsBackToThePersistedWallDeadline() {
        var state = PinThrottle.State()
        repeat(PinThrottle.FREE_ATTEMPTS) { state = PinThrottle.afterFailure(state, now, elapsed) }

        // After a reboot the monotonic clock starts near zero, so only the wall deadline is left.
        assertTrue(PinThrottle.isBlocked(state, now + 1_000L, 1L))
        assertFalse(PinThrottle.isBlocked(state, now + PinThrottle.BASE_BACKOFF_MILLIS, 1L))
    }

    @Test
    fun aRecordWithoutAMonotonicDeadlineIsJudgedByTheWallClock() {
        // A block persisted by an earlier release has no elapsed fields; it must still be honoured.
        val legacy = PinThrottle.State(failures = PinThrottle.FREE_ATTEMPTS, blockedUntilWall = now + 1_000L)

        assertTrue(PinThrottle.isBlocked(legacy, now, elapsed))
        assertFalse(PinThrottle.isBlocked(legacy, now + 1_000L, elapsed))
    }
}
