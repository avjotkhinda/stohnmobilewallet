package org.stohncoin.wallet.wallet

/**
 * A broadcast whose outcome is unknown: the request reached Core but no definite answer came back.
 *
 * Core may have accepted the payment, so the caller must record it as pending and must not retry
 * it. A refusal Core spelled out is not this ([CoreRpcException]): nothing was sent, and the user
 * can see the reason.
 */
class AmbiguousBroadcastException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * True when this error, or anything it wraps, came from a broadcast whose outcome is unknown.
 *
 * Ask the whole chain, not just the top: an unknown outcome can travel inside another exception
 * on its way to the screen, and showing it as a plain failure is what invites a second payment.
 */
fun Throwable.isAmbiguousBroadcast(): Boolean =
    generateSequence(this) { it.cause }.any { it is AmbiguousBroadcastException }
