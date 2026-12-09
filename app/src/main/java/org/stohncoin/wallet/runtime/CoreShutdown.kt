package org.stohncoin.wallet.runtime

import kotlinx.coroutines.delay

/**
 * Reaches a Core that has not opened its RPC port yet.
 *
 * Core answers RPC only once its chain index is loaded, so a stop or a network switch that arrives
 * during STARTING finds nothing to ask. Destroying the PRoot launcher at that moment does not take
 * Core with it: the orphan keeps the data directory lock, and every later start then dies on it
 * until something clears the process. A stop therefore keeps asking, for a bounded time, so the run
 * that is seconds away from answering still shuts down the way Core intends; when the port never
 * opens the caller stops the process itself instead of giving up on it.
 *
 * The clock and the sleep are parameters, so the wait is a unit test rather than a timing test.
 * The default sleep is a coroutine delay, so a stop that is cancelled stops waiting at once instead
 * of holding the caller for what is left of the bound.
 */
object CoreShutdown {
    /**
     * How long a stop waits for a starting Core's RPC before it goes around Core instead.
     *
     * Short on purpose. Core binds its RPC port in one step once its chain index is loaded, so a
     * stop that arrives during STARTING meets either a port that answers on the first attempt or an
     * index load with seconds to tens of seconds left, and no bounded wait covers the second. Ten
     * seconds therefore bought nothing but ten more seconds of *Stopping* on every early stop,
     * while the signal path below is what stops Core either way. Eight polls at [POLL_MILLIS] are
     * still enough for a port that opens just after the stop begins.
     */
    const val RPC_READY_WAIT_MILLIS = 2_000L

    /**
     * The wait the first accepted stop uses, before this device has measured one.
     *
     * Core flushes its chainstate on its way out, usually in a second or two. Nothing can know
     * this device's figure before a stop has been timed, so the first stop gets a few seconds of
     * room over that usual flush rather than the ceiling. Running out is not a cut-off either:
     * nothing ever signals a Core that accepted the request, so a first stop that outlives this
     * is left to finish and its measurement raises the next wait.
     */
    const val FIRST_ACCEPTED_STOP_WAIT_MILLIS = 6_000L

    /** No accepted stop waits less than this, however fast this device's exits have been. */
    const val MIN_ACCEPTED_STOP_WAIT_MILLIS = 3_000L

    /**
     * The ceiling for an accepted stop's wait.
     *
     * A Stop the user asked for must not hold *Stopping* indefinitely, and a Core left running
     * past this is finished by the next start's lock recovery rather than cut off here.
     */
    const val MAX_ACCEPTED_STOP_WAIT_MILLIS = 30_000L

    /** Room over the longest exit seen, because a chainstate flush grows with the database. */
    private const val EXIT_HEADROOM = 3

    /** Overruns kept; each one doubles the wait, and more than this many say nothing new. */
    private const val MAX_OVERRUNS = 3

    /**
     * What this app has measured of Core leaving after it accepted a stop: the longest exit it
     * has seen, and how often a stop outlived its wait. The caller persists it, so a measurement
     * outlives the process that took it.
     */
    data class AcceptedStopEvidence(
        val longestExitMillis: Long = 0L,
        val overruns: Int = 0
    ) {
        fun withExit(millis: Long) =
            AcceptedStopEvidence(maxOf(longestExitMillis, millis), overruns)

        fun withOverrun() = copy(overruns = (overruns + 1).coerceAtMost(MAX_OVERRUNS))

        fun encode(): String = "$longestExitMillis,$overruns"

        companion object {
            /**
             * A missing or damaged record reads as no evidence, so the next stop starts from
             * [FIRST_ACCEPTED_STOP_WAIT_MILLIS] instead of a bound assembled from part of a line.
             */
            fun decode(raw: String?): AcceptedStopEvidence {
                val parts = raw?.split(',')
                val exit = parts?.getOrNull(0)?.toLongOrNull()
                val overruns = parts?.getOrNull(1)?.toIntOrNull()
                if (parts?.size != 2 || exit == null || overruns == null) {
                    return AcceptedStopEvidence()
                }
                if (exit < 0L || overruns < 0) return AcceptedStopEvidence()
                return AcceptedStopEvidence(exit, overruns.coerceAtMost(MAX_OVERRUNS))
            }
        }
    }

    /**
     * How long an accepted stop waits, from what this app has measured rather than a guess.
     *
     * The longest exit seen gets [EXIT_HEADROOM], so a chainstate that grew since the measurement
     * does not run past it, and every stop that outlived its wait doubles the result: the wait
     * only grows when a measurement says it was too short. It stays between
     * [MIN_ACCEPTED_STOP_WAIT_MILLIS] and [MAX_ACCEPTED_STOP_WAIT_MILLIS], and before any
     * measurement at all it is [FIRST_ACCEPTED_STOP_WAIT_MILLIS].
     */
    fun acceptedStopWaitMillis(evidence: AcceptedStopEvidence): Long {
        val exit = evidence.longestExitMillis.coerceIn(0L, MAX_ACCEPTED_STOP_WAIT_MILLIS)
        val base = if (exit == 0L) FIRST_ACCEPTED_STOP_WAIT_MILLIS else exit * EXIT_HEADROOM
        return (base shl evidence.overruns)
            .coerceIn(MIN_ACCEPTED_STOP_WAIT_MILLIS, MAX_ACCEPTED_STOP_WAIT_MILLIS)
    }

    private const val POLL_MILLIS = 250L

    /**
     * Runs [requestStop] until it is accepted or the wait runs out, and reports which happened.
     *
     * True means Core took the request and is shutting down on its own. False means there is no
     * RPC to ask — the run never opened its port, the port has already closed, or the process is
     * gone — so the caller has to stop the process itself: an unanswered request is not a Core
     * that is stopping, and destroying its launcher would only orphan it.
     *
     * The wait between attempts is a coroutine delay rather than a blocking sleep, so a caller that
     * is cancelled — a network switch, a screen the user left — leaves the wait at once instead of
     * sitting out the rest of the bound. That is what lets the other network start as soon as the
     * request is refused or accepted.
     */
    suspend fun requestStop(
        stillRunning: () -> Boolean,
        requestStop: () -> Unit,
        waitMillis: Long = RPC_READY_WAIT_MILLIS,
        pollMillis: Long = POLL_MILLIS,
        now: () -> Long = { System.currentTimeMillis() },
        sleep: suspend (Long) -> Unit = { delay(it) }
    ): Boolean {
        val deadline = now() + waitMillis
        while (true) {
            if (!stillRunning()) return false
            if (runCatching(requestStop).isSuccess) return true
            if (now() >= deadline) return false
            sleep(pollMillis)
        }
    }
}
