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
