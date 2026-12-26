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
        inputs: List<WalletRpc.Utxo> = emptyList(),
        feeRateSatPerKb: Long? = null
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
     * Resolves the one pending payment [intent], after asking the wallet again.
     *
     * The user names the record and confirms its amount and address, and nothing else is dropped,
     * so several open payments can be resolved one at a time. The check is the gate: a wallet that
     * cannot answer resolves nothing, and every record stays, so a payment that may exist is never
     * hidden. Returns the records that remain; the default keeps everything, so a scripted gateway
     * cannot clear a record by accident.
     */
    suspend fun resolvePendingSend(intent: PendingSend): List<PendingSend> = pendingSends()

    /**
     * Payments retired by older builds and not dismissed yet, newest last.
     *
     * They no longer block a send, but they may still exist on the network, so the send screen
     * names them until the user reads the warning and dismisses it. Empty by default.
     */
    fun retiredSends(): List<PendingSend> = emptyList()

    /** Forgets the retired records, after the user has read the warning. */
    fun dismissRetiredSends() = Unit

    /**
     * True while the record of earlier payments cannot be read at all.
     *
     * The form is blocked in that state, so the screen has to be able to say why. False by
     * default, so a scripted gateway models a healthy wallet.
     */
    fun isPendingSendsCorrupt(): Boolean = false

    /**
     * Clears a record that cannot be read, after the user checked Transactions and confirmed.
     *
     * True only when it was actually cleared. The wallet is asked once more first, so a node that
     * cannot answer keeps the block; false by default, so a scripted gateway cannot clear one by
     * accident.
     */
    suspend fun discardCorruptPendingSends(): Boolean = false
}

/**
 * The operations the transaction details screen performs to replace a stuck pending payment.
 *
 * Separate from [SendGateway] so a screen that only shows transactions does not need the send
 * flow, and existing send test doubles do not have to model fee bumps.
 */
interface FeeBumpGateway {
    /**
     * Asks Core to build the replacement transaction and returns the old/new fee preview.
     * A null [feeRateSatPerKb] lets Core choose the fee; a value sets it in satoshis per kB.
     * An encrypted wallet needs its [passphrase] because Core requires an unlocked wallet for
     * `psbtbumpfee`; the gateway wipes the array and locks the wallet again before returning.
     */
    suspend fun prepareFeeBump(
        txid: String,
        feeRateSatPerKb: Long? = null,
        passphrase: CharArray? = null
    ): WalletRpc.FeeBumpQuote

    /** Signs and broadcasts the previewed replacement transaction; returns its txid. */
    suspend fun sendFeeBump(quote: WalletRpc.FeeBumpQuote, passphrase: CharArray?): String
}

/** A send was refused because the wallet has no passkey, so its file is not encrypted. */
class WalletEncryptionRequiredException : IllegalStateException(
    "Set a wallet passkey before sending"
)
