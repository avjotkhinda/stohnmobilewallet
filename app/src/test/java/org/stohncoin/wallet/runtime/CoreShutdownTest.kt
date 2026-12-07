package org.stohncoin.wallet.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wait a stop uses to reach a Core that is still starting. Giving up too early destroys the
 * PRoot launcher while Core is alive, which is how the data directory lock is left behind; never
 * giving up would hang the network switch, so the wait is bounded and says whether it reached Core.
 */
class CoreShutdownTest {
    private var clock = 0L
    private val sleeps = mutableListOf<Long>()

    private fun now(): Long = clock

    private fun sleep(millis: Long) {
        sleeps += millis
        clock += millis
    }

    @Test
    fun aCoreThatAnswersAtOnceIsAskedOnce() {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { true },
            requestStop = { calls++ },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertTrue(stopped)
        assertEquals(1, calls)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun aStartingCoreIsAskedAgainUntilItsPortOpens() {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { true },
            // The port is not open yet: Core refuses the connection rather than the message.
            requestStop = {
                calls++
                if (calls < 3) throw java.io.IOException("Failed to connect to /127.0.0.1")
            },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertTrue(stopped)
        assertEquals(3, calls)
        assertEquals(listOf(250L, 250L), sleeps)
    }

    @Test
    fun aCoreThatNeverAnswersIsGivenUpOnAtTheBound() {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { true },
            requestStop = {
                calls++
                throw java.io.IOException("Failed to connect to /127.0.0.1")
            },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertFalse(stopped)
        assertEquals(CoreShutdown.RPC_READY_WAIT_MILLIS, clock)
        // One request per poll, plus the one made after the bound was reached.
        assertEquals(CoreShutdown.RPC_READY_WAIT_MILLIS / 250L + 1, calls.toLong())
    }

    @Test
    fun theWaitIsShortEnoughToBeAJerkinessNotAStall() {
        // A stop cannot outwait Core's index load: when the port is not open yet, what is left of the
        // load is seconds to tens of seconds, and the signal path stops Core in the meantime. The
        // grace only has to cover a port that opens just after the stop begins, so it stays within
        // a couple of seconds rather than holding Stopping for a start nobody can wait out.
        assertTrue(CoreShutdown.RPC_READY_WAIT_MILLIS <= 2_000L)
        assertTrue(CoreShutdown.RPC_READY_WAIT_MILLIS >= 1_000L)
    }

    @Test
    fun aCoreThatAlreadyExitedIsNotAsked() {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { false },
            requestStop = { calls++ },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertFalse(stopped)
        assertEquals(0, calls)
    }

    @Test
    fun theWaitEndsWhenTheProcessGoesAwayMidWay() {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { calls < 2 },
            requestStop = {
                calls++
                throw java.io.IOException("Failed to connect to /127.0.0.1")
            },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertFalse(stopped)
        assertEquals(2, calls)
    }
}
