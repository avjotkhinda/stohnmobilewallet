package org.stohncoin.wallet.wallet

import org.json.JSONArray
import org.json.JSONObject
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * High-level wallet operations delegated to Stohn Core JSON-RPC.
 *
 * Every amount crossing this boundary is a `Long` of satoshis; Core's decimal coin values are
 * converted once on the way in and once on the way out, never through `Double` arithmetic.
 *
 * Passphrases arrive as a caller-owned [CharArray] and are wiped here once Core has the request, so
 * the mutable copy never outlives the call. One immutable copy is unavoidable: `org.json` takes a
 * [String], so [encrypt], [changePassphrase] and [unlock] each build `String(passphrase)`, which the
 * JSON body then embeds as text and hands to the socket as bytes. Those copies cannot be wiped and
 * live until the collector reclaims them. `SECURITY.md` records that boundary; no call site should
 * add another one by holding a passkey in a String of its own.
 */
class WalletRpc(private val runtime: RuntimeBackend, private val walletName: String? = null) {
    suspend fun walletInfo(): WalletInfoSnapshot = runtime.rpcCall("getwalletinfo", walletName = walletName).let { r ->
        WalletInfoSnapshot(
            balanceSatoshis = Amounts.fromJsonCoin(r.optDouble("balance", 0.0)),
            unconfirmedSatoshis = Amounts.fromJsonCoin(r.optDouble("unconfirmed_balance", 0.0)),
            immatureSatoshis = Amounts.fromJsonCoin(r.optDouble("immature_balance", 0.0)),
            txCount = r.optInt("txcount", 0),
            encrypted = r.has("unlocked_until")
        )
    }

    suspend fun newAddress(label: String = "Stohn Wallet"): String =
        runtime.rpcString("getnewaddress", JSONArray().put(label), walletName)

    data class FeeEstimate(
        val feeSatoshis: Long,
        val totalSatoshis: Long,
        val recipientSatoshis: Long
    )

    /** Uses Core's wallet coin-selection/funding path; never treats a fee-rate as a fee. */
    suspend fun estimateFee(
        address: String,
        amountSatoshis: Long,
        subtractFeeFromAmount: Boolean,
        confTarget: Int? = null,
        inputs: List<Utxo> = emptyList()
    ): FeeEstimate {
        require(address.isNotBlank()) { "Recipient address is required" }
        require(amountSatoshis in 1..Amounts.MAX_SATOSHIS) { "Amount must be a positive number of satoshis" }
        val selectedTotal = inputs.sumOf { it.amountSatoshis }
        require(inputs.isEmpty() || subtractFeeFromAmount || selectedTotal >= amountSatoshis) {
            "Selected coins ($selectedTotal satoshis) cannot cover amount ($amountSatoshis satoshis) plus fee"
        }
        val inputsArr = JSONArray()
        for (u in inputs) inputsArr.put(JSONObject().put("txid", u.txid).put("vout", u.vout))
        val options = JSONObject().put("replaceable", true).put("lockUnspents", false)
        if (subtractFeeFromAmount) options.put("subtractFeeFromOutputs", JSONArray().put(0))
        // conf_target asks Core to fund against its own feerate estimate for a confirmation target;
        // it is the documented way to express "economy" vs "priority" without inventing a rate.
        if (confTarget != null && confTarget > 0) {
            options.put("conf_target", confTarget)
            options.put("estimate_mode", "conservative")
        }
        val outputs = JSONObject().put(address, Amounts.toJsonCoin(amountSatoshis))
        val result = try {
            runtime.rpcCall(
                "walletcreatefundedpsbt",
                JSONArray().put(inputsArr).put(outputs).put(0).put(options).put(true),
                walletName
            )
        } catch (t: Throwable) {
            error("Selected coins ($selectedTotal satoshis) cannot cover amount ($amountSatoshis satoshis) plus fee: ${t.message.orEmpty()}")
        }
        val rawFee = result.optDouble("fee", Double.NaN)
        require(rawFee.isFinite() && rawFee >= 0.0) { "Core did not return a valid transaction fee" }
        val fee = Amounts.fromJsonCoin(rawFee)
        val recipient = if (subtractFeeFromAmount) amountSatoshis - fee else amountSatoshis
        require(recipient > 0L) { "Amount is too small to cover the transaction fee" }
        return FeeEstimate(
            feeSatoshis = fee,
            totalSatoshis = if (subtractFeeFromAmount) amountSatoshis else amountSatoshis + fee,
            recipientSatoshis = recipient
        )
    }

    suspend fun send(
        address: String,
        amountSatoshis: Long,
        subtractFeeFromAmount: Boolean,
        comment: String = "",
        confTarget: Int? = null,
        inputs: List<Utxo> = emptyList()
    ): String {
        require(address.isNotBlank()) { "Recipient address is required" }
        require(amountSatoshis in 1..Amounts.MAX_SATOSHIS) { "Amount must be a positive number of satoshis" }
        if (inputs.isEmpty()) {
            val params = JSONArray()
                .put(address)
                .put(Amounts.toJsonCoin(amountSatoshis))
                .put(comment)
                .put("")
                .put(subtractFeeFromAmount)
            if (confTarget != null && confTarget > 0) {
                // sendtoaddress: replaceable, conf_target, estimate_mode
                params.put(true).put(confTarget).put("conservative")
            }
            return runtime.rpcString("sendtoaddress", params, walletName)
        }
        // Coin control: build, sign and broadcast a transaction spending only the selected inputs.
        val inputsArr = JSONArray()
        for (u in inputs) inputsArr.put(JSONObject().put("txid", u.txid).put("vout", u.vout))
        val outputs = JSONObject().put(address, Amounts.toJsonCoin(amountSatoshis))
        val options = JSONObject().put("replaceable", true).put("lockUnspents", false)
        if (subtractFeeFromAmount) options.put("subtractFeeFromOutputs", JSONArray().put(0))
        if (confTarget != null && confTarget > 0) {
            options.put("conf_target", confTarget)
            options.put("estimate_mode", "conservative")
        }
        val selectedTotal = inputs.sumOf { it.amountSatoshis }
        val funded = try {
            runtime.rpcCall(
                "walletcreatefundedpsbt",
                JSONArray().put(inputsArr).put(outputs).put(0).put(options).put(true),
                walletName
            )
        } catch (t: Throwable) {
            error("Selected coins ($selectedTotal satoshis) cannot cover amount ($amountSatoshis satoshis) plus fee: ${t.message.orEmpty()}")
        }
        val psbt = funded.optString("psbt")
        require(psbt.isNotBlank()) { "Core did not return a funded transaction" }
        val processed = runtime.rpcCall("walletprocesspsbt", JSONArray().put(psbt), walletName)
        val signed = processed.optString("psbt", psbt)
        val finalized = runtime.rpcCall("finalizepsbt", JSONArray().put(signed), walletName)
        require(finalized.optBoolean("complete", false)) { "Transaction could not be finalized" }
        val hex = finalized.optString("hex")
        require(hex.isNotBlank()) { "Core did not return a finalized transaction" }
        return runtime.rpcString("sendrawtransaction", JSONArray().put(hex), walletName)
    }

    data class Utxo(
        val txid: String,
        val vout: Int,
        val address: String,
        val amountSatoshis: Long,
        val confirmations: Int,
        val spendable: Boolean
    )

    suspend fun unspent(minConfirmations: Int = 1): List<Utxo> {
        val result = runtime.rpcArray("listunspent", JSONArray().put(minConfirmations).put(9999999), walletName)
        return buildList {
            for (i in 0 until result.length()) result.optJSONObject(i)?.let { item ->
                val txid = item.optString("txid")
                if (txid.isBlank()) return@let
                add(
                    Utxo(
                        txid = txid,
                        vout = item.optInt("vout", 0),
                        address = item.optString("address", ""),
                        amountSatoshis = Amounts.fromJsonCoin(item.optDouble("amount", 0.0)),
                        confirmations = item.optInt("confirmations", 0),
                        spendable = item.optBoolean("spendable", true)
                    )
                )
            }
        }
    }

    suspend fun transactions(count: Int = 25): List<WalletTransaction> {
        val result = runtime.rpcArray("listtransactions", JSONArray().put("*").put(count).put(0).put(true), walletName)
        return buildList {
            for (i in 0 until result.length()) result.optJSONObject(i)?.let { item ->
                WalletTransaction(
                    txid = item.optString("txid"),
                    category = item.optString("category"),
                    amountSatoshis = Amounts.fromJsonCoin(item.optDouble("amount", 0.0)),
                    feeSatoshis = Amounts.fromJsonCoin(item.optDouble("fee", 0.0)),
                    confirmations = item.optInt("confirmations", 0),
                    address = item.optString("address", ""),
                    time = item.optLong("timereceived", item.optLong("time", 0L))
                ).takeIf { it.txid.isNotBlank() }?.let(::add)
            }
        }
    }

    /** One connected peer as Core reports it in `getpeerinfo`. */
    data class PeerInfo(
        val address: String,
        val inbound: Boolean,
        val pingMillis: Int?,
        val startingHeight: Long?,
        val syncedHeaders: Long?,
        val syncedBlocks: Long?
    )

    /**
     * The peers Core is connected to right now. This names the connections behind the peer count,
     * which is what tells a stall of "no peers" apart from peers that are simply behind.
     */
    suspend fun peerInfo(): List<PeerInfo> {
        val result = runtime.rpcArray("getpeerinfo")
        return buildList {
            for (i in 0 until result.length()) result.optJSONObject(i)?.let { item ->
                val address = item.optString("addr").takeIf { it.isNotBlank() }
                    ?: item.optString("addrlocal").takeIf { it.isNotBlank() }
                    ?: return@let
                val pingSeconds = item.optDouble("pingtime", 0.0)
                add(
                    PeerInfo(
                        address = address,
                        inbound = item.optBoolean("inbound", false),
                        // Core reports pingtime in seconds and leaves it 0 until it has measured one.
                        pingMillis = if (pingSeconds.isFinite() && pingSeconds > 0.0) (pingSeconds * 1000.0).toInt() else null,
                        startingHeight = item.optLong("startingheight", -1L).takeIf { it >= 0L },
                        syncedHeaders = item.optLong("synced_headers", -1L).takeIf { it >= 0L },
                        syncedBlocks = item.optLong("synced_blocks", -1L).takeIf { it >= 0L }
                    )
                )
            }
        }
    }

    suspend fun encrypt(passphrase: CharArray): String {
        require(passphrase.isNotEmpty()) { "Passphrase is required" }
        try {
            return runtime.rpcString("encryptwallet", JSONArray().put(String(passphrase)), walletName)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    suspend fun changePassphrase(oldPassphrase: CharArray, newPassphrase: CharArray) {
        require(oldPassphrase.isNotEmpty() && newPassphrase.isNotEmpty()) { "Passphrase is required" }
        try {
            runtime.rpcVoid("walletpassphrasechange", JSONArray().put(String(oldPassphrase)).put(String(newPassphrase)), walletName)
        } finally {
            oldPassphrase.fill('\u0000')
            newPassphrase.fill('\u0000')
        }
    }

    suspend fun unlock(passphrase: CharArray, seconds: Int = 120) {
        require(passphrase.isNotEmpty()) { "Passphrase is required" }
        try {
            runtime.rpcVoid("walletpassphrase", JSONArray().put(String(passphrase)).put(seconds), walletName)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    suspend fun lock() = runtime.rpcVoid("walletlock", walletName = walletName)

    data class WalletInfoSnapshot(
        val balanceSatoshis: Long,
        val unconfirmedSatoshis: Long,
        val immatureSatoshis: Long,
        val txCount: Int,
        val encrypted: Boolean
    )

    data class WalletTransaction(
        val txid: String,
        val category: String,
        val amountSatoshis: Long,
        val feeSatoshis: Long,
        val confirmations: Int,
        val address: String,
        val time: Long
    )
}
