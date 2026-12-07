package org.stohncoin.wallet.runtime

import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wait a stop uses to reach a Core that is still starting. Giving up too early destroys the
 * PRoot launcher while Core is alive, which is how the data directory lock is left behind; never
 * giving up would hang the network switch, so the wait is bounded and says whether it reached Core.
 * The wait also has to end when its caller does: a network switch cancels the stop it interrupted,
 * and that cancellation must not be held behind the bound.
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
    fun aCoreThatAnswersAtOnceIsAskedOnce() = runBlocking {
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
    fun aStartingCoreIsAskedAgainUntilItsPortOpens() = runBlocking {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { true },
            // The port is not open yet: Core refuses the connection rather than the message.
            requestStop = {
                calls++
                if (calls < 3) throw IOException("Failed to connect to /127.0.0.1")
            },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertTrue(stopped)
        assertEquals(3, calls)
        assertEquals(listOf(250L, 250L), sleeps)
    }

    @Test
    fun aCoreThatNeverAnswersIsGivenUpOnAtTheBound() = runBlocking {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { true },
            requestStop = {
                calls++
                throw IOException("Failed to connect to /127.0.0.1")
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
    fun theFirstAcceptedStopWaitsTheStartingFigure() {
        // Nothing has been measured before the first accepted stop, so it uses the starting figure
        // rather than the ceiling: it is well above Core's ordinary flush and still far shorter
        // than the half minute an old constant held Stopping for.
        assertEquals(
            CoreShutdown.FIRST_ACCEPTED_STOP_WAIT_MILLIS,
            CoreShutdown.acceptedStopWaitMillis(CoreShutdown.AcceptedStopEvidence())
        )
        assertTrue(
            CoreShutdown.FIRST_ACCEPTED_STOP_WAIT_MILLIS <
                CoreShutdown.MAX_ACCEPTED_STOP_WAIT_MILLIS
        )
    }

    @Test
    fun theWaitComesFromTheLongestExitThisDeviceHasSeen() {
        val evidence = CoreShutdown.AcceptedStopEvidence().withExit(1_500L)

        assertEquals(4_500L, CoreShutdown.acceptedStopWaitMillis(evidence))
    }

    @Test
    fun aSlowerExitRaisesTheNextWait() {
        val quick = CoreShutdown.acceptedStopWaitMillis(
            CoreShutdown.AcceptedStopEvidence().withExit(1_500L)
        )
        val slow = CoreShutdown.acceptedStopWaitMillis(
            CoreShutdown.AcceptedStopEvidence().withExit(7_000L)
        )

        assertTrue("a slower exit must widen the wait ($quick -> $slow)", slow > quick)
    }

    @Test
    fun aStopThatOutlivedItsWaitDoublesTheNextOne() {
        val first = CoreShutdown.acceptedStopWaitMillis(CoreShutdown.AcceptedStopEvidence())
        val afterOne = CoreShutdown.acceptedStopWaitMillis(
            CoreShutdown.AcceptedStopEvidence().withOverrun()
        )
        val afterTwo = CoreShutdown.acceptedStopWaitMillis(
            CoreShutdown.AcceptedStopEvidence().withOverrun().withOverrun()
        )

        assertEquals(first * 2, afterOne)
        assertEquals(first * 4, afterTwo)
    }

    @Test
    fun theWaitNeverFallsBelowItsFloorOrRisesAboveTheCeiling() {
        val instant = CoreShutdown.AcceptedStopEvidence().withExit(10L)
        val hung = CoreShutdown.AcceptedStopEvidence().withExit(600_000L)
        val alwaysOverrun = CoreShutdown.AcceptedStopEvidence(overruns = 99)

        assertEquals(
            CoreShutdown.MIN_ACCEPTED_STOP_WAIT_MILLIS,
            CoreShutdown.acceptedStopWaitMillis(instant)
        )
        assertEquals(
            CoreShutdown.MAX_ACCEPTED_STOP_WAIT_MILLIS,
            CoreShutdown.acceptedStopWaitMillis(hung)
        )
        assertEquals(
            CoreShutdown.MAX_ACCEPTED_STOP_WAIT_MILLIS,
            CoreShutdown.acceptedStopWaitMillis(alwaysOverrun)
        )
        // Even at its widest the accepted wait stays bounded, so Stop cannot hold the screen.
        assertTrue(
            CoreShutdown.acceptedStopWaitMillis(alwaysOverrun) <=
                CoreShutdown.MAX_ACCEPTED_STOP_WAIT_MILLIS
        )
    }

    @Test
    fun evidenceSurvivesItsOwnEncoding() {
        val evidence = CoreShutdown.AcceptedStopEvidence().withExit(2_345L).withOverrun()

        assertEquals(evidence, CoreShutdown.AcceptedStopEvidence.decode(evidence.encode()))
    }

    @Test
    fun damagedEvidenceReadsAsNone() {
        assertEquals(
            CoreShutdown.AcceptedStopEvidence(),
            CoreShutdown.AcceptedStopEvidence.decode(null)
        )
        assertEquals(
            CoreShutdown.AcceptedStopEvidence(),
            CoreShutdown.AcceptedStopEvidence.decode("not a record")
        )
        assertEquals(
            CoreShutdown.AcceptedStopEvidence(),
            CoreShutdown.AcceptedStopEvidence.decode("1500")
        )
        assertEquals(
            CoreShutdown.AcceptedStopEvidence(),
            CoreShutdown.AcceptedStopEvidence.decode("-5,0")
        )
    }

    @Test
    fun aCoreThatAlreadyExitedIsNotAsked() = runBlocking {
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
    fun theWaitEndsWhenTheProcessGoesAwayMidWay() = runBlocking {
        var calls = 0

        val stopped = CoreShutdown.requestStop(
            stillRunning = { calls < 2 },
            requestStop = {
                calls++
                throw IOException("Failed to connect to /127.0.0.1")
            },
            now = { now() },
            sleep = { sleep(it) }
        )

        assertFalse(stopped)
        assertEquals(2, calls)
    }

    @Test(timeout = 10_000)
    fun aCancelledWaitLeavesAtOnceInsteadOfHoldingTheBound() = runBlocking {
        // A network switch cancels the stop it interrupted, during STARTING when the request is
        // still being refused. With a blocking sleep the switch would sit out the whole bound
        // before the other network could start; the wait has to end with the cancellation.
        var calls = 0
        val waiting = launch {
            CoreShutdown.requestStop(
                stillRunning = { true },
                requestStop = {
                    calls++
                    throw IOException("Failed to connect to /127.0.0.1")
                },
                waitMillis = 60_000L,
                sleep = { delay(it) }
            )
        }
        while (calls == 0) delay(5)

        val cancelledAt = System.currentTimeMillis()
        waiting.cancelAndJoin()
        val releasedIn = System.currentTimeMillis() - cancelledAt

        assertTrue("the cancelled wait released its caller in $releasedIn ms", releasedIn < 2_000L)
        assertTrue(waiting.isCancelled)
        val afterCancel = calls
        delay(400)
        assertEquals("a cancelled wait asks Core nothing more", afterCancel, calls)
    }
}
