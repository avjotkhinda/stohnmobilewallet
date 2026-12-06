package org.stohncoin.wallet.runtime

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
 */
object CoreShutdown {
    /** How long a stop waits for a starting Core's RPC before it goes around Core instead. */
    const val RPC_READY_WAIT_MILLIS = 10_000L

    private const val POLL_MILLIS = 250L

    /**
     * Runs [requestStop] until it is accepted or the wait runs out, and reports which happened.
     *
     * True means Core took the request and is shutting down on its own. False means there is no
     * RPC to ask — the run never opened its port, the port has already closed, or the process is
     * gone — so the caller has to stop the process itself: an unanswered request is not a Core
     * that is stopping, and destroying its launcher would only orphan it.
     */
    fun requestStop(
        stillRunning: () -> Boolean,
        requestStop: () -> Unit,
        waitMillis: Long = RPC_READY_WAIT_MILLIS,
        pollMillis: Long = POLL_MILLIS,
        now: () -> Long = { System.currentTimeMillis() },
        sleep: (Long) -> Unit = { Thread.sleep(it) }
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
