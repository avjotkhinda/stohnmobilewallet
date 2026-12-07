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
     * How long an accepted stop waits for Core to shut down and for its launcher to exit.
     *
     * Core flushes its chainstate on the way out: usually a second or two, longer on a large or
     * busy database. This wait is generous because nothing cuts the flush short — a Core that
     * accepted the request is never signalled — and it is bounded only so a Stop the user asked
     * for cannot hold the screen forever. Running out of it leaves Core to finish on its own; the
     * next start's lock recovery is what deals with a process that never does.
     */
    const val ACCEPTED_STOP_WAIT_MILLIS = 30_000L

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
