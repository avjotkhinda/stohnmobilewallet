package org.stohncoin.wallet.core

import org.stohncoin.wallet.wallet.WalletRpc

/**
 * The two node operations the send screen performs, and nothing else.
 *
 * [NodeController] is the production implementation. Keeping the screen behind this seam is what lets
 * its UI be driven by a scripted gateway: no node, no RPC socket, no wallet, but the same composable
 * the user presses.
 */
interface SendGateway {
    suspend fun estimateFee(
        address: String,
        amountSatoshis: Long,
        subtractFeeFromAmount: Boolean,
        confTarget: Int? = null,
        inputs: List<WalletRpc.Utxo> = emptyList()
    ): WalletRpc.FeeEstimate

    /** Signs and broadcasts the exact funded transaction [estimate] quoted. */
    suspend fun send(
        estimate: WalletRpc.FeeEstimate,
        passphrase: CharArray?
    ): String

    /**
     * Payments Core may have accepted without telling the app, newest last.
     *
     * Empty by default so a scripted gateway does not have to model persistence; the production
     * gateway reads the record before returning it, so a payment the wallet now reports is gone
     * from the list.
     */
    suspend fun pendingSends(): List<PendingSend> = emptyList()

    /**
     * Asks the wallet again, then forgets the pending payments this fresh check did not report.
     *
     * This is the user's own decision, not a guess: the records exist to stop a second payment, so
     * only an explicit resolve may drop one. The check is the gate: a wallet that cannot answer
     * resolves nothing, and the records stay, so a payment that may exist is never hidden.
     *
     * Returns the records that remain, which is empty after a check the wallet answered. The
     * default resolves nothing, so a scripted gateway cannot clear a record by accident.
     */
    suspend fun resolvePendingSends(): List<PendingSend> = pendingSends()
}
