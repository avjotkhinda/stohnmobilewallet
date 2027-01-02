package org.stohncoin.wallet.wallet

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.stohncoin.wallet.runtime.CoreRpcException
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * High-level wallet operations delegated to Stohn Core JSON-RPC.
 *
 * Every amount crossing this boundary is a `Long` of satoshis; Core's decimal coin values are
 * converted once on the way in and once on the way out, never through `Double` arithmetic.
 *
 * Passphrases arrive as a caller-owned [CharArray] and are wiped here once Core has the request, so
 * the mutable copy never outlives the call. [encrypt], [changePassphrase] and [unlock] pass the
 * array to the backend, which writes the passphrase straight into the JSON request bytes without
 * building an immutable [String] copy. The request bytes are wiped after the socket write. The
 * remaining boundary is the text-field [String] the user typed, described in `SECURITY.md`; no
 * call site should add another copy by holding a passkey in a [String] of its own.
 */
class WalletRpc(private val runtime: RuntimeBackend, private val walletName: String? = null) {
    suspend fun walletInfo(): WalletInfoSnapshot = runtime.rpcCall("getwalletinfo", walletName = walletName).let { r ->
        WalletInfoSnapshot(
            balanceSatoshis = Amounts.fromJsonCoin(r.optDouble("balance", 0.0)),
            unconfirmedSatoshis = Amounts.fromJsonCoin(r.optDouble("unconfirmed_balance", 0.0)),
            immatureSatoshis = Amounts.fromJsonCoin(r.optDouble("immature_balance", 0.0)),
            txCount = r.optInt("txcount", 0),
            encrypted = r.has("unlocked_until"),
            // Core reports 0 when the encrypted wallet is locked and a Unix time while it is
            // unlocked. An unencrypted wallet has no field, which is 0 here and is not a lock
            // failure.
            unlockedUntil = r.optLong("unlocked_until", 0L)
        )
    }

    suspend fun newAddress(label: String = "Stohn Wallet"): String =
        runtime.rpcString("getnewaddress", JSONArray().put(label), walletName)

    /**
     * Existing receiving addresses in the wallet, without Core's internal change addresses.
     *
     * Core marks change addresses with `ischange`; when that lookup is unavailable, only
     * explicitly labelled addresses are imported.
     */
    suspend fun receivingAddresses(): List<String> {
        val result = runtime.rpcArray("listreceivedbyaddress", JSONArray().put(0).put(true), walletName)
        val candidates = LinkedHashMap<String, String>()
        for (i in 0 until result.length()) {
            val item = result.optJSONObject(i) ?: continue
            val address = item.optString("address").trim()
            if (address.isEmpty()) continue
            candidates.putIfAbsent(address, item.optString("label").trim())
        }
        return candidates.keys.filter { address ->
            val info = runCatching {
                runtime.rpcCall("getaddressinfo", JSONArray().put(address), walletName)
            }.getOrNull()
            if (info != null) !info.optBoolean("ischange", false)
            else candidates[address].orEmpty().isNotBlank()
        }
    }

    /** Total received per wallet address, including addresses with no payments yet. */
    suspend fun receivedByAddress(): Map<String, Long> {
        val result = runtime.rpcArray("listreceivedbyaddress", JSONArray().put(0).put(true), walletName)
        val totals = LinkedHashMap<String, Long>()
        for (i in 0 until result.length()) {
            val item = result.optJSONObject(i) ?: continue
            val address = item.optString("address").trim()
            if (address.isEmpty()) continue
            val rawAmount = (item.opt("amount") as? Number)?.toDouble() ?: continue
            val amount = runCatching { Amounts.fromJsonCoin(rawAmount) }.getOrNull() ?: continue
            totals[address] = (totals[address] ?: 0L) + amount
        }
        return totals
    }

    data class FeeEstimate(
        val feeSatoshis: Long,
        val totalSatoshis: Long,
        val recipientSatoshis: Long,
        /**
         * The funded transaction Core built for this quote. Sending signs and broadcasts this
         * exact PSBT, so the fee and outputs the user confirmed are the ones that move funds.
         */
        val fundedPsbt: String = "",
        /** The address the quote pays, kept so a lost broadcast can be recorded as pending. */
        val address: String = ""
    )

    /**
     * A replacement transaction Core built for a stuck payment. The PSBT and both fees come from
     * `psbtbumpfee`, so the preview the user confirms is the transaction that gets signed.
     */
    data class FeeBumpQuote(
        val txid: String,
        val psbt: String,
        val oldFeeSatoshis: Long,
        val newFeeSatoshis: Long
    )

    /** Uses Core's wallet coin-selection/funding path; never treats a fee-rate as a fee. */
    suspend fun estimateFee(
        address: String,
        amountSatoshis: Long,
        subtractFeeFromAmount: Boolean,
        confTarget: Int? = null,
        inputs: List<Utxo> = emptyList(),
        feeRateSatPerKb: Long? = null
    ): FeeEstimate {
        require(address.isNotBlank()) { "Recipient address is required" }
        require(amountSatoshis in 1..Amounts.MAX_SATOSHIS) { "Amount must be a positive number of satoshis" }
        val selectedTotal = inputs.sumOf { it.amountSatoshis }
        require(inputs.isEmpty() || subtractFeeFromAmount || selectedTotal >= amountSatoshis) {
            "Selected coins ($selectedTotal satoshis) cannot cover amount ($amountSatoshis satoshis) plus fee"
        }
        val inputsArr = JSONArray()
        for (u in inputs) inputsArr.put(JSONObject().put("txid", u.txid).put("vout", u.vout))
        // Every funding request asks Core for a replaceable (RBF) transaction.
        val options = JSONObject().put("replaceable", true).put("lockUnspents", false)
        if (subtractFeeFromAmount) options.put("subtractFeeFromOutputs", JSONArray().put(0))
        // A custom rate is sent as Core's documented fee_rate option in sat/vB, converted exactly
        // from satoshis per kB. It replaces conf_target, so Core will not mix an estimate with it.
        if (feeRateSatPerKb != null) {
            options.put("fee_rate", Amounts.feeRateSatPerKbToSatPerVb(feeRateSatPerKb))
        } else if (confTarget != null && confTarget > 0) {
            // conf_target asks Core to fund against its own feerate estimate for a confirmation target.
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
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            // A full disk or a failed wallet database write is not a coin-selection answer; keep
            // it visible so the send screen reports storage instead of telling the user to add coins.
            if (t.reportsStorageFailure()) throw t
            error("Selected coins ($selectedTotal satoshis) cannot cover amount ($amountSatoshis satoshis) plus fee: ${t.message.orEmpty()}")
        }
        val rawFee = result.optDouble("fee", Double.NaN)
        require(rawFee.isFinite() && rawFee >= 0.0) { "Core did not return a valid transaction fee" }
        val fee = Amounts.fromJsonCoin(rawFee)
        val recipient = if (subtractFeeFromAmount) amountSatoshis - fee else amountSatoshis
        require(recipient > 0L) { "Amount is too small to cover the transaction fee" }
        val psbt = result.optString("psbt")
        require(psbt.isNotBlank()) { "Core did not return a funded transaction" }
        return FeeEstimate(
            feeSatoshis = fee,
            totalSatoshis = if (subtractFeeFromAmount) amountSatoshis else amountSatoshis + fee,
            recipientSatoshis = recipient,
            fundedPsbt = psbt,
            address = address
        )
    }

    /**
     * Signs and broadcasts the exact transaction [estimate] quoted.
     *
     * The quote and the spend are the same funded PSBT, so coin selection and fee cannot move
     * between the confirmation the user sees and the bytes that reach the network. Nothing here
     * rebuilds a transaction from address and amount; a missing quote is refused.
     */
    suspend fun send(estimate: FeeEstimate): String = broadcastHex(finalize(estimate))

    /**
     * Signs and finalizes the quoted transaction, and returns its raw hex without broadcasting.
     *
     * The caller needs the bytes before the broadcast when it has to record which transaction the
     * payment is: the txid comes from these bytes, so a lost reply can be matched exactly later.
     */
    suspend fun finalize(estimate: FeeEstimate): String {
        val psbt = estimate.fundedPsbt
        require(psbt.isNotBlank()) { "No funded transaction to send; estimate the fee again" }
        return finalizePsbt(psbt)
    }

    /**
     * Asks Core for a replacement PSBT of a stuck outgoing payment. Core chooses the higher fee
     * from its own estimate, keeps the recipient and amount, and reports both fees.
     */
    suspend fun prepareFeeBump(txid: String, feeRateSatPerKb: Long? = null): FeeBumpQuote {
        val original = txid.trim()
        require(original.isNotBlank()) { "Transaction ID is required" }
        val options = JSONObject().put("replaceable", true)
        // A custom rate uses Core's documented fee_rate option in sat/vB. Without it Core picks
        // the replacement fee from its own estimate.
        if (feeRateSatPerKb != null) {
            options.put("fee_rate", Amounts.feeRateSatPerKbToSatPerVb(feeRateSatPerKb))
        }
        val result = runtime.rpcCall("psbtbumpfee", JSONArray().put(original).put(options), walletName)
        val psbt = result.optString("psbt")
        require(psbt.isNotBlank()) { "Core did not return a replacement transaction" }
        val rawOldFee = result.optDouble("origfee", Double.NaN)
        val rawNewFee = result.optDouble("fee", Double.NaN)
        require(rawOldFee.isFinite() && rawOldFee >= 0.0) { "Core did not return the original transaction fee" }
        require(rawNewFee.isFinite() && rawNewFee >= 0.0) { "Core did not return the new transaction fee" }
        val oldFee = Amounts.fromJsonCoin(rawOldFee)
        val newFee = Amounts.fromJsonCoin(rawNewFee)
        require(newFee > oldFee) { "Core did not return a higher fee" }
        return FeeBumpQuote(original, psbt, oldFee, newFee)
    }

    /** Signs and finalizes the exact replacement transaction [quote] previewed. */
    suspend fun finalizeFeeBump(quote: FeeBumpQuote): String {
        require(quote.psbt.isNotBlank()) { "No replacement transaction to send; try again" }
        return finalizePsbt(quote.psbt)
    }

    /** Signs and broadcasts the replacement transaction [quote] Core built for a stuck payment. */
    suspend fun sendFeeBump(quote: FeeBumpQuote): String = broadcastHex(finalizeFeeBump(quote))

    private suspend fun finalizePsbt(psbt: String): String {
        require(psbt.isNotBlank()) { "No transaction to finalize" }
        val processed = runtime.rpcCall("walletprocesspsbt", JSONArray().put(psbt), walletName)
        val signed = processed.optString("psbt", psbt)
        val finalized = runtime.rpcCall("finalizepsbt", JSONArray().put(signed), walletName)
        require(finalized.optBoolean("complete", false)) { "Transaction could not be finalized" }
        val hex = finalized.optString("hex")
        require(hex.isNotBlank()) { "Core did not return a finalized transaction" }
        return hex
    }

    /** Broadcasts a transaction [finalize] already produced. */
    suspend fun broadcastHex(hex: String): String {
        require(hex.isNotBlank()) { "No finalized transaction to broadcast" }
        return broadcast(hex)
    }

    /**
     * Broadcasts [hex], and keeps the "did it happen" question out of the caller's hands.
     *
     * A refusal Core spelled out ([CoreRpcException]) means nothing was sent, so it is rethrown as
     * it is. Anything else - a dropped socket, a timeout, an empty reply - is ambiguous: Core may
     * have accepted the payment. The caller records it as pending and does not retry, because a
     * retry is what would pay twice.
     */
    private suspend fun broadcast(hex: String): String = try {
        runtime.rpcString("sendrawtransaction", JSONArray().put(hex), walletName)
    } catch (t: CoreRpcException) {
        // "already in mempool" and "already in block chain" are refusals that mean the payment
        // exists. They are not failures, and they are not unknown either: the transaction is on
        // the network, so the caller reports it as sent.
        if (t.isAlreadyKnownBroadcast()) throw PaymentAlreadyKnownException("Core already has this transaction: ${t.message}", t)
        throw t
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        throw AmbiguousBroadcastException(
            "Core did not confirm the broadcast (${t.message ?: t.javaClass.simpleName}); " +
                "the payment may have been sent",
            t
        )
    }

    /** Core's refusal wording that means this exact transaction is already on the network. */
    internal fun CoreRpcException.isAlreadyKnownBroadcast(): Boolean {
        val text = message?.lowercase() ?: return false
        return text.contains("already in mempool") ||
            text.contains("txn-already-in-mempool") ||
            text.contains("already in block chain") ||
            text.contains("already-in-chain")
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

    /** Finds one wallet transaction by exact txid, or null when Core does not know it. An RPC
     * failure other than a definite "not found" is thrown, so a node that cannot answer never
     * looks like a payment that does not exist. */
    suspend fun transaction(txid: String): WalletTransaction? {
        val result = try {
            runtime.rpcCall("gettransaction", JSONArray().put(txid).put(true), walletName)
        } catch (t: CoreRpcException) {
            val text = t.message?.lowercase().orEmpty()
            if (text.contains("invalid or non-wallet transaction") || text.contains("no such transaction") ||
                text.contains("not found")
            ) return null
            throw t
        }
        val foundTxid = result.optString("txid", "")
        if (foundTxid.isBlank()) return null
        val details = result.optJSONArray("details")
        var category = if (result.optDouble("amount", 0.0) < 0.0) "send" else "receive"
        var address = result.optString("address", "")
        var amount = result.optDouble("amount", 0.0)
        if (details != null) {
            for (i in 0 until details.length()) {
                val entry = details.optJSONObject(i) ?: continue
                val entryCategory = entry.optString("category")
                if (entryCategory.isNotBlank()) category = entryCategory
                if (entry.optString("address").isNotBlank()) address = entry.optString("address")
                if (entry.has("amount")) amount = entry.optDouble("amount", amount)
                if (category == "send") break
            }
        }
        return WalletTransaction(
            txid = foundTxid,
            category = category,
            amountSatoshis = Amounts.fromJsonCoin(amount),
            feeSatoshis = Amounts.fromJsonCoin(result.optDouble("fee", 0.0)),
            confirmations = result.optInt("confirmations", 0),
            address = address,
            time = result.optLong("timereceived", result.optLong("time", 0L)),
            replaceable = parseReplaceable(result.optString("bip125-replaceable", "")),
            abandoned = result.optBoolean("abandoned", false),
            conflicts = parseConflictTxids(result.optJSONArray("walletconflicts"))
        )
    }

    private fun parseConflictTxids(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val txid = array.optString(i, "").trim()
            if (txid.isNotEmpty()) out += txid
        }
        return out
    }

    internal fun parseReplaceable(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "yes" -> true
        "no" -> false
        else -> null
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
                    time = item.optLong("timereceived", item.optLong("time", 0L)),
                    replaceable = parseReplaceable(item.optString("bip125-replaceable", "")),
                    abandoned = item.optBoolean("abandoned", false),
                    conflicts = parseConflictTxids(item.optJSONArray("walletconflicts"))
                ).takeIf { it.txid.isNotBlank() }?.let(::add)
            }
        }.reversed()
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
        try {
            require(passphrase.isNotEmpty()) { "Passphrase is required" }
            return runtime.rpcPassphraseString("encryptwallet", listOf(passphrase), walletName = walletName)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    suspend fun changePassphrase(oldPassphrase: CharArray, newPassphrase: CharArray) {
        try {
            require(oldPassphrase.isNotEmpty() && newPassphrase.isNotEmpty()) { "Passphrase is required" }
            require(!oldPassphrase.contentEquals(newPassphrase)) { "New passphrase must be different from the old passphrase" }
            runtime.rpcPassphraseVoid(
                "walletpassphrasechange",
                listOf(oldPassphrase, newPassphrase),
                walletName = walletName
            )
        } finally {
            oldPassphrase.fill('\u0000')
            newPassphrase.fill('\u0000')
        }
    }

    suspend fun unlock(passphrase: CharArray, seconds: Int = 120) {
        try {
            require(passphrase.isNotEmpty()) { "Passphrase is required" }
            runtime.rpcPassphraseVoid(
                "walletpassphrase",
                listOf(passphrase),
                trailing = listOf(seconds),
                walletName = walletName
            )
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
        val encrypted: Boolean,
        /** Unix time until which Core keeps the encrypted wallet unlocked; 0 when locked. */
        val unlockedUntil: Long = 0L
    )

    companion object {
        /**
         * The txid Core would report for [rawHex]: the double SHA-256 of its bytes, byte-reversed.
         *
         * A SegWit transaction serializes a marker, a flag and the witness stack around the same
         * inputs and outputs. Its txid is the hash of the witness-stripped form (version, inputs,
         * outputs and locktime), not of the full bytes — hashing the full bytes gives the wtxid,
         * which Core does not use for wallet lookups. The witness is parsed and checked but left
         * out of the hash.
         *
         * Computed here so the pending record can name its exact transaction before the broadcast,
         * when Core has not answered yet and the reply may never arrive.
         */
        internal fun transactionIdOf(rawHex: String): String {
            require(rawHex.length % 2 == 0 && rawHex.isNotEmpty()) { "Invalid transaction hex" }
            val bytes = ByteArray(rawHex.length / 2)
            for (i in bytes.indices) {
                val hi = Character.digit(rawHex[i * 2], 16)
                val lo = Character.digit(rawHex[i * 2 + 1], 16)
                require(hi >= 0 && lo >= 0) { "Invalid transaction hex" }
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return txidOfBytes(bytes)
        }

        /** Parses a serialized transaction and hashes its witness-stripped form. */
        private fun txidOfBytes(bytes: ByteArray): String {
            var pos = 0
            fun invalid(): Nothing = throw IllegalArgumentException("Invalid transaction hex")
            fun need(count: Long) {
                if (count < 0L || count > bytes.size - pos) invalid()
            }
            fun readVarInt(): Long {
                need(1)
                val first = bytes[pos++].toInt() and 0xff
                return when (first) {
                    0xfd -> {
                        need(2)
                        val value = (bytes[pos].toInt() and 0xff) or ((bytes[pos + 1].toInt() and 0xff) shl 8)
                        pos += 2
                        value.toLong()
                    }
                    0xfe -> {
                        need(4)
                        val value = (bytes[pos].toLong() and 0xff) or
                            ((bytes[pos + 1].toLong() and 0xff) shl 8) or
                            ((bytes[pos + 2].toLong() and 0xff) shl 16) or
                            ((bytes[pos + 3].toLong() and 0xff) shl 24)
                        pos += 4
                        value
                    }
                    0xff -> {
                        need(8)
                        var value = 0L
                        for (i in 0 until 8) {
                            value = value or ((bytes[pos + i].toLong() and 0xff) shl (8 * i))
                        }
                        pos += 8
                        if (value < 0L) invalid()
                        value
                    }
                    else -> first.toLong()
                }
            }
            fun readCount(): Int {
                val value = readVarInt()
                // Every input and output is more than one byte, so a count above the remaining
                // bytes cannot be valid and must not be allocated or looped over.
                if (value < 0L || value > (bytes.size - pos).toLong()) invalid()
                return value.toInt()
            }
            need(4)
            val version = bytes.copyOfRange(0, 4)
            pos = 4
            // BIP144: a zero marker followed by a non-zero flag starts the witness serialization.
            // Only the witness flag is defined; any other flag is not a format this parser knows.
            val segwit = pos + 2 <= bytes.size && bytes[pos].toInt() == 0 && bytes[pos + 1].toInt() != 0
            if (segwit) {
                if (bytes[pos + 1].toInt() != 1) invalid()
                pos += 2
            }
            val bodyStart = pos
            val inputCount = readCount()
            repeat(inputCount) {
                need(32L + 4L)
                pos += 36
                val scriptLen = readVarInt()
                need(scriptLen)
                pos += scriptLen.toInt()
                need(4)
                pos += 4
            }
            val outputCount = readCount()
            repeat(outputCount) {
                need(8)
                pos += 8
                val scriptLen = readVarInt()
                need(scriptLen)
                pos += scriptLen.toInt()
            }
            val bodyEnd = pos
            if (segwit) {
                repeat(inputCount) {
                    val items = readCount()
                    repeat(items) {
                        val itemLen = readVarInt()
                        need(itemLen)
                        pos += itemLen.toInt()
                    }
                }
            }
            need(4)
            val locktime = bytes.copyOfRange(pos, pos + 4)
            pos += 4
            if (pos != bytes.size) invalid()
            val stripped = ByteArray(version.size + (bodyEnd - bodyStart) + locktime.size)
            System.arraycopy(version, 0, stripped, 0, version.size)
            System.arraycopy(bytes, bodyStart, stripped, version.size, bodyEnd - bodyStart)
            System.arraycopy(locktime, 0, stripped, version.size + (bodyEnd - bodyStart), locktime.size)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val once = digest.digest(stripped)
            val twice = digest.digest(once)
            return twice.reversed().joinToString("") { "%02x".format(it) }
        }
    }

    data class WalletTransaction(
        val txid: String,
        val category: String,
        val amountSatoshis: Long,
        val feeSatoshis: Long,
        val confirmations: Int,
        val address: String,
        val time: Long,
        /** True when Core says the transaction can be replaced (RBF); null when not reported. */
        val replaceable: Boolean? = null,
        /** True when Core has abandoned the transaction (it can no longer confirm). */
        val abandoned: Boolean = false,
        /** Txids Core lists in `walletconflicts` that conflict with this transaction. */
        val conflicts: List<String> = emptyList()
    ) {
        /**
         * True when Core reports the transaction as conflicted or abandoned. Core marks a
         * conflicted wallet transaction with negative confirmations; an abandoned one carries
         * `abandoned: true`. Either way the transaction can no longer confirm, so a pending
         * record naming it must not keep blocking new sends.
         */
        val conflictedOrAbandoned: Boolean get() = abandoned || confirmations < 0
    }
}
