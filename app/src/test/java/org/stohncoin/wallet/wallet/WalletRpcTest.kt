package org.stohncoin.wallet.wallet

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Exercises [WalletRpc] against a scripted runtime, so the assertions are about the JSON-RPC
 * contract Core sees and the values that come back — never about a live node.
 */
class WalletRpcTest {
    /** Records every call and answers from lambdas, so both halves of the boundary are testable. */
    private class FakeRuntime : RuntimeBackend {
        data class Call(val method: String, val params: JSONArray, val walletName: String?)

        val calls = mutableListOf<Call>()
        var objectReply: (String) -> JSONObject = { JSONObject() }
        var stringReply: String = ""
        var stringFailure: Throwable? = null
        var arrayReply: JSONArray = JSONArray()
        var failure: Throwable? = null

        fun method(): String = calls.last().method
        fun params(): JSONArray = calls.last().params

        private fun record(method: String, params: JSONArray, walletName: String?) {
            calls += Call(method, params, walletName)
            failure?.let { throw it }
        }

        override val dataDir: File = File("build/tmp/wallet-rpc-fake")
        override val rpcPort: Int = 0

        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult = error("WalletRpc must not shell out to the wallet tool")

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject {
            record(method, params, walletName)
            return objectReply(method)
        }

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
            record(method, params, walletName)
            stringFailure?.let { throw it }
            return stringReply
        }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray {
            record(method, params, walletName)
            return arrayReply
        }

        override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) {
            record(method, params, walletName)
        }

        private fun passphraseParams(passphrases: List<CharArray>, trailing: List<Any?>): JSONArray =
            JSONArray().also { params ->
                passphrases.forEach { params.put(it.concatToString()) }
                trailing.forEach { params.put(it) }
            }

        override suspend fun rpcPassphraseString(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ): String {
            record(method, passphraseParams(passphrases, trailing), walletName)
            stringFailure?.let { throw it }
            return stringReply
        }

        override suspend fun rpcPassphraseVoid(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ) {
            record(method, passphraseParams(passphrases, trailing), walletName)
        }
    }

    private val runtime = FakeRuntime()
    private val address = "SaddrRecipient"

    // ---- connected peers ------------------------------------------------------------------

    @Test
    fun `peerInfo reports address, direction, latency and sync heights`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(
                JSONObject()
                    .put("addr", "1.2.3.4:37218")
                    .put("inbound", false)
                    .put("pingtime", 0.0425)
                    .put("startingheight", 812_000)
                    .put("synced_headers", 812_340)
                    .put("synced_blocks", 812_300)
            )
            .put(JSONObject().put("addr", "5.6.7.8:37218").put("inbound", true).put("pingtime", 0.0))

        val peers = WalletRpc(runtime).peerInfo()

        assertEquals("getpeerinfo", runtime.method())
        assertEquals(2, peers.size)
        assertEquals("1.2.3.4:37218", peers[0].address)
        assertFalse(peers[0].inbound)
        assertEquals(42, peers[0].pingMillis ?: -1)
        assertEquals(812_000L, peers[0].startingHeight ?: -1L)
        assertEquals(812_340L, peers[0].syncedHeaders ?: -1L)
        assertEquals(812_300L, peers[0].syncedBlocks ?: -1L)
        assertTrue(peers[1].inbound)
        assertNull(peers[1].pingMillis)
        assertNull(peers[1].startingHeight)
    }

    @Test
    fun `peerInfo skips entries without an address`() = runBlocking {
        runtime.arrayReply = JSONArray().put(JSONObject().put("inbound", true))

        assertTrue(WalletRpc(runtime).peerInfo().isEmpty())
    }

    @Test
    fun `peerInfo falls back to the local address when Core omits the remote one`() = runBlocking {
        runtime.arrayReply = JSONArray().put(JSONObject().put("addrlocal", "127.0.0.1:51234"))

        assertEquals("127.0.0.1:51234", WalletRpc(runtime).peerInfo().single().address)
    }

    // ---- wallet info ---------------------------------------------------------------------

    @Test
    fun `walletInfo converts every coin amount to satoshis exactly`() = runBlocking {
        runtime.objectReply = {
            JSONObject()
                .put("balance", 1.23456789)
                .put("unconfirmed_balance", 0.00000001)
                .put("immature_balance", 0)
                .put("txcount", 42)
                .put("unlocked_until", 1794240000)
        }

        val info = WalletRpc(runtime).walletInfo()

        assertEquals("getwalletinfo", runtime.method())
        assertEquals(123_456_789L, info.balanceSatoshis)
        assertEquals(1L, info.unconfirmedSatoshis)
        assertEquals(0L, info.immatureSatoshis)
        assertEquals(42, info.txCount)
        assertTrue("unlocked_until marks an encrypted wallet", info.encrypted)
    }

    @Test
    fun `walletInfo treats a wallet without unlocked_until as unencrypted`() = runBlocking {
        runtime.objectReply = { JSONObject().put("balance", 0.5) }

        val info = WalletRpc(runtime).walletInfo()

        assertEquals(50_000_000L, info.balanceSatoshis)
        assertEquals(0, info.txCount)
        assertFalse(info.encrypted)
    }

    @Test
    fun `walletInfo passes the wallet name through`() = runBlocking {
        WalletRpc(runtime, "stohn-wallet").walletInfo()

        assertEquals("stohn-wallet", runtime.calls.single().walletName)
    }

    // ---- addresses -----------------------------------------------------------------------

    @Test
    fun `newAddress sends the label and defaults to the wallet name`() = runBlocking {
        runtime.stringReply = "SaddrFresh"

        val fresh = WalletRpc(runtime).newAddress()

        assertEquals("getnewaddress", runtime.method())
        assertEquals("Stohn Wallet", runtime.params().getString(0))
        assertNull("no wallet name was given, so Core uses the default", runtime.calls.single().walletName)
        assertEquals("SaddrFresh", fresh)
    }

    @Test
    fun `newAddress honours an explicit label`() = runBlocking {
        WalletRpc(runtime, "stohn-wallet").newAddress("Savings")

        assertEquals("Savings", runtime.params().getString(0))
        assertEquals("stohn-wallet", runtime.calls.single().walletName)
    }

    @Test
    fun `receivingAddresses keeps receive addresses and drops change addresses`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(JSONObject().put("address", "SaddrReceive").put("label", "Stohn Wallet"))
            .put(JSONObject().put("address", "SaddrReceive").put("label", "Stohn Wallet"))
            .put(JSONObject().put("address", "SaddrChange").put("label", ""))
            .put(JSONObject().put("address", "SaddrLegacy").put("label", "Stohn Wallet"))
            .put(JSONObject().put("address", "SaddrUnlabeled").put("label", ""))
            .put(JSONObject().put("address", "   ").put("label", "Stohn Wallet"))
            .put("not-an-object")
        runtime.objectReply = { method ->
            check(method == "getaddressinfo")
            val address = runtime.params().getString(0)
            if (address == "SaddrLegacy" || address == "SaddrUnlabeled") error("lookup unavailable")
            JSONObject().put("ischange", address == "SaddrChange")
        }

        val addresses = WalletRpc(runtime, "stohn-wallet").receivingAddresses()

        assertEquals(listOf("SaddrReceive", "SaddrLegacy"), addresses)
        assertEquals("listreceivedbyaddress", runtime.calls.first().method)
        assertEquals("stohn-wallet", runtime.calls.first().walletName)
        assertEquals("getaddressinfo", runtime.calls.last().method)
        assertEquals("SaddrUnlabeled", runtime.params().getString(0))
        assertEquals("stohn-wallet", runtime.calls.last().walletName)
    }

    @Test
    fun `receivedByAddress asks for empty addresses and totals exact satoshis`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(JSONObject().put("address", "SaddrOne").put("amount", 1.5))
            .put(JSONObject().put("address", "SaddrOne").put("amount", 0.25))
            .put(JSONObject().put("address", "SaddrTwo").put("amount", 0.00000001))
            .put("not-an-object")
            .put(JSONObject().put("address", "   ").put("amount", 2.0))
            .put(JSONObject().put("address", "SaddrBad").put("amount", "bad"))

        val totals = WalletRpc(runtime, "stohn-wallet").receivedByAddress()

        assertEquals("listreceivedbyaddress", runtime.method())
        val params = runtime.params()
        assertEquals(2, params.length())
        assertEquals(0, params.getInt(0))
        assertTrue(params.getBoolean(1))
        assertEquals("stohn-wallet", runtime.calls.single().walletName)
        assertEquals(mapOf("SaddrOne" to 175_000_000L, "SaddrTwo" to 1L), totals)
    }

    // ---- fee estimation ------------------------------------------------------------------

    @Test
    fun `estimateFee asks Core to fund the transaction and adds the fee on top`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00002000).put("psbt", "psbt-quoted") }

        val estimate = WalletRpc(runtime).estimateFee(address, 100_000L, subtractFeeFromAmount = false)

        assertEquals("walletcreatefundedpsbt", runtime.method())
        val params = runtime.params()
        assertEquals(5, params.length())
        assertEquals(0, params.getJSONArray(0).length())
        assertEquals(100_000L, Amounts.fromJsonCoin(params.getJSONObject(1).getDouble(address)))
        assertEquals(0, params.getInt(2))
        val options = params.getJSONObject(3)
        assertTrue(options.getBoolean("replaceable"))
        assertFalse(options.getBoolean("lockUnspents"))
        assertFalse("no fee is taken out of the amount", options.has("subtractFeeFromOutputs"))
        assertFalse("no confirmation target means no feerate opinion", options.has("conf_target"))
        assertTrue("Core should replace rather than accumulate", params.getBoolean(4))

        assertEquals(2_000L, estimate.feeSatoshis)
        assertEquals(100_000L, estimate.recipientSatoshis)
        assertEquals(102_000L, estimate.totalSatoshis)
    }

    @Test
    fun `estimateFee subtracts the fee from the amount when asked`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00002000).put("psbt", "psbt-quoted") }

        val estimate = WalletRpc(runtime).estimateFee(address, 100_000L, subtractFeeFromAmount = true)

        assertEquals(JSONArray().put(0).toString(), runtime.params().getJSONObject(3).getJSONArray("subtractFeeFromOutputs").toString())
        assertEquals(2_000L, estimate.feeSatoshis)
        assertEquals(98_000L, estimate.recipientSatoshis)
        assertEquals("the total stays the amount the user typed", 100_000L, estimate.totalSatoshis)
    }

    @Test
    fun `estimateFee expresses the confirmation target the way Core documents it`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00001).put("psbt", "psbt-quoted") }

        WalletRpc(runtime).estimateFee(address, 50_000L, subtractFeeFromAmount = false, confTarget = 6)

        val options = runtime.params().getJSONObject(3)
        assertEquals(6, options.getInt("conf_target"))
        assertEquals("conservative", options.getString("estimate_mode"))
    }

    @Test
    fun `estimateFee ignores a nonsensical confirmation target instead of sending it`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00001).put("psbt", "psbt-quoted") }

        WalletRpc(runtime).estimateFee(address, 50_000L, subtractFeeFromAmount = false, confTarget = 0)

        assertFalse(runtime.params().getJSONObject(3).has("conf_target"))
    }

    @Test
    fun `estimateFee sends a custom fee rate in sat per vbyte and drops conf target`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00001).put("psbt", "psbt-quoted") }

        WalletRpc(runtime).estimateFee(address, 50_000L, subtractFeeFromAmount = false, confTarget = 6, feeRateSatPerKb = 100_000L)

        val options = runtime.params().getJSONObject(3)
        assertEquals("100", options.getString("fee_rate"))
        assertFalse("a custom rate replaces the confirmation target", options.has("conf_target"))
        assertFalse("a custom rate is not mixed with an estimate mode", options.has("estimate_mode"))
    }

    @Test
    fun `custom fee rates convert from sat per kB to sat per vbyte without rounding`() {
        assertEquals("100", Amounts.feeRateSatPerKbToSatPerVb(100_000L))
        assertEquals("1.5", Amounts.feeRateSatPerKbToSatPerVb(1_500L))
        assertEquals("0.001", Amounts.feeRateSatPerKbToSatPerVb(1L))
    }

    @Test
    fun `estimateFee rejects a blank address before any RPC happens`() {
        expectFailure("Recipient address is required") {
            runBlocking { WalletRpc(runtime).estimateFee("  ", 1_000L, subtractFeeFromAmount = false) }
        }
        assertTrue("a rejected request must not reach Core", runtime.calls.isEmpty())
    }

    @Test
    fun `estimateFee rejects amounts it cannot represent`() {
        expectFailure("Amount must be a positive number of satoshis") {
            runBlocking { WalletRpc(runtime).estimateFee(address, 0L, subtractFeeFromAmount = false) }
        }
        expectFailure("Amount must be a positive number of satoshis") {
            runBlocking { WalletRpc(runtime).estimateFee(address, Amounts.MAX_SATOSHIS + 1, subtractFeeFromAmount = false) }
        }
        assertTrue(runtime.calls.isEmpty())
    }

    @Test
    fun `estimateFee refuses a missing or negative fee from Core`() {
        runtime.objectReply = { JSONObject() }
        expectFailure("Core did not return a valid transaction fee") {
            runBlocking { WalletRpc(runtime).estimateFee(address, 1_000L, subtractFeeFromAmount = false) }
        }

        runtime.objectReply = { JSONObject().put("fee", -0.00001) }
        expectFailure("Core did not return a valid transaction fee") {
            runBlocking { WalletRpc(runtime).estimateFee(address, 1_000L, subtractFeeFromAmount = false) }
        }
    }

    @Test
    fun `estimateFee refuses an amount the fee would swallow`() {
        runtime.objectReply = { JSONObject().put("fee", 0.00002000).put("psbt", "psbt-quoted") }

        expectFailure("Amount is too small to cover the transaction fee") {
            runBlocking { WalletRpc(runtime).estimateFee(address, 2_000L, subtractFeeFromAmount = true) }
        }
    }

    // ---- increasing the fee of a stuck payment -------------------------------------------

    @Test
    fun `prepareFeeBump asks Core for a replacement PSBT and reports both fees`() = runBlocking {
        runtime.objectReply = { method ->
            if (method == "psbtbumpfee") {
                JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00001000).put("fee", 0.00003000)
            } else {
                JSONObject()
            }
        }

        val quote = WalletRpc(runtime).prepareFeeBump("  txid-stuck  ")

        assertEquals("psbtbumpfee", runtime.method())
        assertEquals("txid-stuck", runtime.params().getString(0))
        val options = runtime.params().getJSONObject(1)
        assertTrue(options.getBoolean("replaceable"))
        assertFalse("an automatic bump sends no custom rate", options.has("fee_rate"))
        assertEquals("psbt-replacement", quote.psbt)
        assertEquals(1_000L, quote.oldFeeSatoshis)
        assertEquals(3_000L, quote.newFeeSatoshis)
    }

    @Test
    fun `prepareFeeBump sends a custom fee rate in sat per vbyte`() = runBlocking {
        runtime.objectReply = { method ->
            if (method == "psbtbumpfee") {
                JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00001000).put("fee", 0.00003000)
            } else {
                JSONObject()
            }
        }

        WalletRpc(runtime).prepareFeeBump("txid-stuck", feeRateSatPerKb = 200_000L)

        val options = runtime.params().getJSONObject(1)
        assertTrue(options.getBoolean("replaceable"))
        assertEquals("200", options.getString("fee_rate"))
    }

    @Test
    fun `prepareFeeBump refuses a replacement that does not raise the fee`() {
        runtime.objectReply = { JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00003000).put("fee", 0.00001000) }

        expectFailure("Core did not return a higher fee") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
    }

    @Test
    fun `prepareFeeBump refuses a blank transaction id before any RPC`() {
        expectFailure("Transaction ID is required") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("   ") }
        }
        assertTrue("a rejected bump must not reach Core", runtime.calls.isEmpty())
    }

    @Test
    fun `prepareFeeBump refuses a missing replacement PSBT`() {
        runtime.objectReply = { JSONObject().put("origfee", 0.00001000).put("fee", 0.00003000) }

        expectFailure("Core did not return a replacement transaction") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
    }

    @Test
    fun `prepareFeeBump refuses invalid old and new fees from Core`() {
        runtime.objectReply = { JSONObject().put("psbt", "psbt-replacement").put("fee", 0.00003000) }
        expectFailure("Core did not return the original transaction fee") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
        runtime.objectReply = { JSONObject().put("psbt", "psbt-replacement").put("origfee", -0.00001000).put("fee", 0.00003000) }
        expectFailure("Core did not return the original transaction fee") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
        runtime.objectReply = { JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00001000) }
        expectFailure("Core did not return the new transaction fee") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
        runtime.objectReply = { JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00001000).put("fee", -0.00003000) }
        expectFailure("Core did not return the new transaction fee") {
            runBlocking { WalletRpc(runtime).prepareFeeBump("txid-stuck") }
        }
    }

    @Test
    fun `finalizeFeeBump refuses a quote that has no replacement transaction`() {
        expectFailure("No replacement transaction to send") {
            runBlocking {
                WalletRpc(runtime).finalizeFeeBump(WalletRpc.FeeBumpQuote("txid-stuck", "  ", 1_000L, 3_000L))
            }
        }
        assertTrue("nothing may reach Core without a replacement PSBT", runtime.calls.isEmpty())
    }

    @Test
    fun `custom fee rate must be positive`() {
        expectFailure("Fee rate must be positive") { Amounts.feeRateSatPerKbToSatPerVb(0L) }
        expectFailure("Fee rate must be positive") { Amounts.feeRateSatPerKbToSatPerVb(-1L) }
    }

    @Test
    fun `sendFeeBump signs and broadcasts exactly the replacement PSBT`() = runBlocking {
        runtime.objectReply = { method ->
            when (method) {
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", "rawhex").put("complete", true)
                else -> JSONObject()
            }
        }
        runtime.stringReply = "txid-new"
        val quote = WalletRpc.FeeBumpQuote("txid-stuck", "psbt-replacement", 1_000L, 3_000L)

        val txid = WalletRpc(runtime).sendFeeBump(quote)

        assertEquals("txid-new", txid)
        assertEquals(
            listOf("walletprocesspsbt", "finalizepsbt", "sendrawtransaction"),
            runtime.calls.map { it.method }
        )
        assertEquals("psbt-replacement", runtime.calls[0].params.getString(0))
        assertEquals("psbt-signed", runtime.calls[1].params.getString(0))
        assertEquals("rawhex", runtime.calls[2].params.getString(0))
    }

    // ---- sending -------------------------------------------------------------------------

    @Test
    fun `send signs and broadcasts exactly the PSBT the quote funded`() = runBlocking {
        runtime.objectReply = { method ->
            when (method) {
                "walletcreatefundedpsbt" -> JSONObject().put("psbt", "psbt-quoted").put("fee", 0.00002000)
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", "rawhex").put("complete", true)
                else -> JSONObject()
            }
        }
        runtime.stringReply = "txid-abc"
        val rpc = WalletRpc(runtime)

        val estimate = rpc.estimateFee(address, 100_000L, subtractFeeFromAmount = false)
        val txid = rpc.send(estimate)

        assertEquals("txid-abc", txid)
        assertEquals("the quote carries the funded transaction", "psbt-quoted", estimate.fundedPsbt)
        // The signed bytes come from that quote, not from a new transaction built from the fields.
        assertEquals(
            listOf("walletcreatefundedpsbt", "walletprocesspsbt", "finalizepsbt", "sendrawtransaction"),
            runtime.calls.map { it.method }
        )
        assertEquals("psbt-quoted", runtime.calls[1].params.getString(0))
        assertEquals("psbt-signed", runtime.calls[2].params.getString(0))
        assertEquals("rawhex", runtime.calls[3].params.getString(0))
    }

    @Test
    fun `a broadcast with no reply is reported as ambiguous, not as a refusal`() = runBlocking {
        // Core can accept sendrawtransaction and lose the reply. The caller must be able to tell
        // that apart from a refusal, because a retry after a lost reply could pay twice.
        runtime.objectReply = { method ->
            when (method) {
                "walletcreatefundedpsbt" -> JSONObject().put("psbt", "psbt-quoted").put("fee", 0.00002000)
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", "rawhex").put("complete", true)
                else -> JSONObject()
            }
        }
        runtime.stringFailure = java.io.IOException("connection reset after Core accepted it")
        val rpc = WalletRpc(runtime)
        val estimate = rpc.estimateFee(address, 100_000L, subtractFeeFromAmount = false)

        val thrown = runCatching { rpc.send(estimate) }.exceptionOrNull()

        assertTrue("a lost reply must be ambiguous but was $thrown", thrown is AmbiguousBroadcastException)
        assertEquals("the quote carries the address, so a lost broadcast can be recorded", address, estimate.address)
    }

    @Test
    fun `a refusal Core spelled out is not treated as ambiguous`() = runBlocking {
        runtime.objectReply = { method ->
            when (method) {
                "walletcreatefundedpsbt" -> JSONObject().put("psbt", "psbt-quoted").put("fee", 0.00002000)
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", "rawhex").put("complete", true)
                else -> JSONObject()
            }
        }
        runtime.stringFailure = org.stohncoin.wallet.runtime.CoreRpcException("txn-mempool-conflict")
        val rpc = WalletRpc(runtime)
        val estimate = rpc.estimateFee(address, 100_000L, subtractFeeFromAmount = false)

        val thrown = runCatching { rpc.send(estimate) }.exceptionOrNull()

        assertTrue("a refusal must keep its reason, not become a pending payment", thrown is org.stohncoin.wallet.runtime.CoreRpcException)
        assertFalse(thrown is AmbiguousBroadcastException)
    }

    @Test
    fun `send fails when Core cannot finalize the quoted transaction`() = runBlocking {
        runtime.objectReply = { method ->
            when (method) {
                "walletcreatefundedpsbt" -> JSONObject().put("psbt", "psbt-quoted").put("fee", 0.00001)
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", "").put("complete", false)
                else -> JSONObject()
            }
        }
        val rpc = WalletRpc(runtime)
        val estimate = rpc.estimateFee(address, 50_000L, subtractFeeFromAmount = false)

        expectFailure("could not be finalized") { runBlocking { rpc.send(estimate) } }
    }

    @Test
    fun `send refuses a quote that has no funded transaction`() {
        expectFailure("estimate the fee again") {
            runBlocking { WalletRpc(runtime).send(WalletRpc.FeeEstimate(1_000L, 11_000L, 10_000L)) }
        }
        assertTrue("nothing may reach Core without a funded transaction", runtime.calls.isEmpty())
    }

    @Test
    fun `estimateFee does not mask a storage failure as a coin selection error`() {
        runtime.failure = org.stohncoin.wallet.runtime.CoreRpcException("database or disk is full")
        runtime.objectReply = { JSONObject() }
        runtime.calls.clear()

        val thrown = runCatching {
            runBlocking { WalletRpc(runtime).estimateFee(address, 100_000L, subtractFeeFromAmount = false) }
        }.exceptionOrNull()

        assertTrue("the storage error must stay visible", thrown is org.stohncoin.wallet.runtime.CoreRpcException)
        assertTrue("the message must not tell the user to add coins", !thrown!!.message.orEmpty().contains("cannot cover amount"))
    }

    @Test
    fun `estimateFee surfaces a clear error when selected coins cannot cover amount plus fee`() {
        runtime.failure = IllegalStateException("Insufficient funds")
        runtime.objectReply = { JSONObject() }
        runtime.calls.clear()
        val inputs = listOf(WalletRpc.Utxo("txid1", 2, "addr", 100_000L, 3, true))

        expectFailure("cannot cover amount") {
            runBlocking { WalletRpc(runtime).estimateFee(address, 500_000L, subtractFeeFromAmount = false, inputs = inputs) }
        }
    }

    // ---- transactions --------------------------------------------------------------------

    @Test
    fun `transactions maps Core's fields and skips entries without a txid`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(
                JSONObject()
                    .put("txid", "aaaa")
                    .put("category", "receive")
                    .put("amount", 1.5)
                    .put("confirmations", 12)
                    .put("address", "SaddrAlice")
                    .put("timereceived", 1794240000L)
            )
            .put(JSONObject().put("txid", "").put("amount", 9.0))
            .put(
                JSONObject()
                    .put("txid", "bbbb")
                    .put("category", "send")
                    .put("amount", -0.25)
                    .put("fee", -0.00001)
                    .put("time", 1794000000L)
            )

        val transactions = WalletRpc(runtime).transactions(count = 7)

        assertEquals("listtransactions", runtime.method())
        val params = runtime.params()
        assertEquals("*", params.getString(0))
        assertEquals(7, params.getInt(1))
        assertEquals(0, params.getInt(2))
        assertTrue(params.getBoolean(3))

        assertEquals("an entry with no txid is not a transaction", 2, transactions.size)
        val sent = transactions[0]
        assertEquals("bbbb", sent.txid)
        val received = transactions[1]
        assertEquals("aaaa", received.txid)
        assertEquals("receive", received.category)
        assertEquals(150_000_000L, received.amountSatoshis)
        assertEquals(0L, received.feeSatoshis)
        assertEquals(12, received.confirmations)
        assertEquals("SaddrAlice", received.address)
        assertEquals(1794240000L, received.time)

        assertEquals(-25_000_000L, sent.amountSatoshis)
        assertEquals(-1_000L, sent.feeSatoshis)
        assertEquals("", sent.address)
        assertEquals("time is the fallback when timereceived is absent", 1794000000L, sent.time)
    }

    @Test
    fun `transactions returns an empty list for an empty wallet`() = runBlocking {
        runtime.arrayReply = JSONArray()

        assertTrue(WalletRpc(runtime).transactions().isEmpty())
    }

    @Test
    fun `estimateFee forwards selected inputs to Core`() = runBlocking {
        runtime.objectReply = { JSONObject().put("fee", 0.00002000).put("psbt", "psbt-quoted") }
        runtime.calls.clear()
        val inputs = listOf(WalletRpc.Utxo("txid-in", 1, "addr", 1_000_000L, 2, true))

        val estimate = WalletRpc(runtime).estimateFee(address, 100_000L, subtractFeeFromAmount = false, inputs = inputs)

        val params = runtime.params()
        val fundedInputs = params.getJSONArray(0)
        assertEquals(1, fundedInputs.length())
        assertEquals("txid-in", fundedInputs.getJSONObject(0).getString("txid"))
        assertEquals(1, fundedInputs.getJSONObject(0).getInt("vout"))
        assertEquals(2_000L, estimate.feeSatoshis)
        assertEquals(100_000L, estimate.recipientSatoshis)
        assertEquals(102_000L, estimate.totalSatoshis)
    }

    // ---- unspent outputs (coin control) --------------------------------------------------

    @Test
    fun `unspent asks Core for unspent outputs and maps them`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(
                JSONObject()
                    .put("txid", "uuuu")
                    .put("vout", 2)
                    .put("address", "SaddrCoin")
                    .put("amount", 0.01)
                    .put("confirmations", 5)
                    .put("spendable", true)
            )
            .put(
                JSONObject()
                    .put("txid", "vvvv")
                    .put("vout", 0)
                    .put("amount", 0.25)
            )

        val utxos = WalletRpc(runtime).unspent(minConfirmations = 3)

        assertEquals("listunspent", runtime.method())
        val params = runtime.params()
        assertEquals(3, params.getInt(0))
        assertEquals(9999999, params.getInt(1))

        assertEquals(2, utxos.size)
        assertEquals("uuuu", utxos[0].txid)
        assertEquals(2, utxos[0].vout)
        assertEquals("SaddrCoin", utxos[0].address)
        assertEquals(1_000_000L, utxos[0].amountSatoshis)
        assertEquals(5, utxos[0].confirmations)
        assertTrue(utxos[0].spendable)
        assertEquals("vvvv", utxos[1].txid)
        assertEquals(0, utxos[1].vout)
        assertEquals(25_000_000L, utxos[1].amountSatoshis)
        assertEquals(0, utxos[1].confirmations)
        assertTrue(utxos[1].spendable)
    }

    @Test
    fun `unspent skips entries without a txid`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(JSONObject().put("txid", "").put("amount", 1.0))
            .put(JSONObject().put("txid", "zzzz").put("amount", 0.5))

        val utxos = WalletRpc(runtime).unspent()

        assertEquals(1, utxos.size)
        assertEquals("zzzz", utxos[0].txid)
    }

    @Test
    fun `unspent returns an empty list for an empty wallet`() = runBlocking {
        runtime.arrayReply = JSONArray()

        assertTrue(WalletRpc(runtime).unspent().isEmpty())
    }

    // ---- passphrases ---------------------------------------------------------------------

    @Test
    fun `encrypt hands Core the passphrase and wipes the caller's copy`() = runBlocking {
        runtime.stringReply = "wallet encrypted"
        val passphrase = "hunter2".toCharArray()

        val message = WalletRpc(runtime).encrypt(passphrase)

        assertEquals("encryptwallet", runtime.method())
        assertEquals("hunter2", runtime.params().getString(0))
        assertEquals("wallet encrypted", message)
        assertWiped(passphrase)
    }

    @Test
    fun `encrypt rejects an empty passphrase`() {
        expectFailure("Passphrase is required") {
            runBlocking { WalletRpc(runtime).encrypt(CharArray(0)) }
        }
        assertTrue(runtime.calls.isEmpty())
    }

    @Test
    fun `encrypt wipes the passphrase even when Core fails`() {
        runtime.failure = IllegalStateException("Core is not running")
        val passphrase = "hunter2".toCharArray()

        expectFailure("Core is not running") {
            runBlocking { WalletRpc(runtime).encrypt(passphrase) }
        }

        assertWiped(passphrase)
    }

    @Test
    fun `changePassphrase sends both passphrases and wipes both`() = runBlocking {
        val old = "old-pass".toCharArray()
        val new = "new-pass".toCharArray()

        WalletRpc(runtime).changePassphrase(old, new)

        assertEquals("walletpassphrasechange", runtime.method())
        assertEquals("old-pass", runtime.params().getString(0))
        assertEquals("new-pass", runtime.params().getString(1))
        assertWiped(old)
        assertWiped(new)
    }

    @Test
    fun `changePassphrase wipes both passphrases even when Core fails`() {
        runtime.failure = IllegalStateException("Core rejected the passphrase")
        val old = "old-pass".toCharArray()
        val new = "new-pass".toCharArray()

        expectFailure("Core rejected the passphrase") {
            runBlocking { WalletRpc(runtime).changePassphrase(old, new) }
        }

        assertWiped(old)
        assertWiped(new)
    }

    @Test
    fun `changePassphrase rejects an empty side and wipes both`() {
        val old = "old".toCharArray()
        val empty = CharArray(0)
        expectFailure("Passphrase is required") {
            runBlocking { WalletRpc(runtime).changePassphrase(old, empty) }
        }
        assertTrue(runtime.calls.isEmpty())
        assertWiped(old)
        assertWiped(empty)
    }

    @Test
    fun `changePassphrase refuses to reuse the old passphrase and wipes both`() {
        val old = "samepass".toCharArray()
        val new = "samepass".toCharArray()
        expectFailure("New passphrase must be different from the old passphrase") {
            runBlocking { WalletRpc(runtime).changePassphrase(old, new) }
        }
        assertTrue(runtime.calls.isEmpty())
        assertWiped(old)
        assertWiped(new)
    }

    @Test
    fun `unlock passes the duration and wipes the passphrase`() = runBlocking {
        val passphrase = "hunter2".toCharArray()

        WalletRpc(runtime).unlock(passphrase, seconds = 600)

        assertEquals("walletpassphrase", runtime.method())
        assertEquals("hunter2", runtime.params().getString(0))
        assertEquals(600, runtime.params().getInt(1))
        assertWiped(passphrase)
    }

    @Test
    fun `unlock defaults to two minutes and wipes on failure`() {
        runtime.failure = IllegalStateException("Core is not running")
        val passphrase = "hunter2".toCharArray()

        expectFailure("Core is not running") { runBlocking { WalletRpc(runtime).unlock(passphrase) } }

        assertEquals(120, runtime.params().getInt(1))
        assertWiped(passphrase)
    }

    @Test
    fun `lock sends no passphrase`() = runBlocking {
        WalletRpc(runtime, "stohn-wallet").lock()

        assertEquals("walletlock", runtime.method())
        assertEquals(0, runtime.params().length())
        assertEquals("stohn-wallet", runtime.calls.single().walletName)
    }

    // ---- helpers -------------------------------------------------------------------------

    /** No passphrase may survive a call, whether it succeeded or threw. */
    private fun assertWiped(passphrase: CharArray) {
        assertTrue(
            "the passphrase was left in memory",
            passphrase.all { it == '\u0000' }
        )
    }

    private fun expectFailure(expected: String, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
            ?: error("expected a failure containing \"$expected\"")
        assertTrue(
            "expected \"$expected\" but got \"${failure.message}\"",
            failure.message.orEmpty().contains(expected)
        )
    }

    @Test
    fun `transactions skips entries Core did not send as objects`() {
        // A listtransactions answer can carry a non-object entry; that entry is not a transaction and
        // must not become an empty row.
        runtime.arrayReply = JSONArray()
            .put(JSONObject().put("txid", "tx1").put("amount", 1.5))
            .put("not-a-transaction")
            .put(JSONObject.NULL)

        val transactions = runBlocking { WalletRpc(runtime).transactions() }

        assertEquals(1, transactions.size)
        assertEquals("tx1", transactions.single().txid)
        assertEquals(150_000_000L, transactions.single().amountSatoshis)
    }

    @Test
    fun `changePassphrase requires both passphrases`() {
        expectFailure("Passphrase is required") {
            runBlocking { WalletRpc(runtime).changePassphrase(CharArray(0), "new".toCharArray()) }
        }
        expectFailure("Passphrase is required") {
            runBlocking { WalletRpc(runtime).changePassphrase("old".toCharArray(), CharArray(0)) }
        }
        assertTrue(runtime.calls.isEmpty())
    }

    @Test
    fun `unlock asks Core for a timed unlock and wipes the passphrase`() {
        val passphrase = "secret".toCharArray()

        runBlocking { WalletRpc(runtime, "stohn-wallet").unlock(passphrase, seconds = 600) }

        assertEquals("walletpassphrase", runtime.method())
        assertEquals("secret", runtime.params().getString(0))
        assertEquals(600, runtime.params().getInt(1))
        assertEquals("stohn-wallet", runtime.calls.last().walletName)
        assertTrue("the passphrase must not stay in memory", passphrase.all { it == '\u0000' })
    }

    @Test
    fun `unlock refuses an empty passphrase`() {
        expectFailure("Passphrase is required") {
            runBlocking { WalletRpc(runtime).unlock(CharArray(0)) }
        }
        assertTrue(runtime.calls.isEmpty())
    }

    // ---- transaction identity and RBF state ----------------------------------------------

    @Test
    fun `transactionIdOf hashes a legacy transaction over its full bytes`() {
        // Bitcoin genesis coinbase. Its txid is the well-known double SHA-256 of these bytes.
        val genesis = "01000000010000000000000000000000000000000000000000000000000000000000000000" +
            "ffffffff4d04ffff001d0104455468652054696d65732030332f4a616e2f32303039204368616e" +
            "63656c6c6f72206f6e206272696e6b206f66207365636f6e64206261696c6f757420666f722062" +
            "616e6b73ffffffff0100f2052a01000000434104678afdb0fe5548271967f1a67130b7105cd6a828" +
            "e03909a67962e0ea1f61deb649f6bc3f4cef38c4f35504e51ec112de5c384df7ba0b8d578a4c70" +
            "2b6bf11d5fac00000000"

        assertEquals(
            "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b",
            WalletRpc.transactionIdOf(genesis)
        )
    }

    @Test
    fun `transactionIdOf strips the witness before hashing a SegWit transaction`() {
        // BIP143 native P2WPKH example signed transaction. The txid hashes version, inputs,
        // outputs and locktime; the witness is parsed and left out. Hashing all bytes would give
        // the wtxid c36c38370907df2324d9ce9d149d191192f338b37665a82e78e76a12c909b762 instead.
        val signed = "01000000000102fff7f7881a8099afa6940d42d1e7f6362bec38171ea3edf433541db4e4ad" +
            "969f00000000494830450221008b9d1dc26ba6a9cb62127b02742fa9d754cd3bebf337f7a55d11" +
            "4c8e5cdd30be022040529b194ba3f9281a99f2b1c0a19c0489bc22ede944ccf4ecbab4cc618ef3" +
            "ed01eeffffffef51e1b804cc89d182d279655c3aa89e815b1b309fe287d9b2b55d57b90ec68a010" +
            "0000000ffffffff02202cb206000000001976a9148280b37df378db99f66f85c95a783a76ac7a6" +
            "d5988ac9093510d000000001976a9143bde42dbee7e4dbe6a21b2d50ce2f0167faa815988ac0002" +
            "47304402203609e17b84f6a7d30c80bfa610b5b4542f32a8a0d5447a12fb1366d7f01cc44a02" +
            "20573a954c4518331561406f90300e8f3358f51928d43c212a8caed02de67eebee0121025476c2" +
            "e83188368da1ff3e292e7acafcdb3566bb0ad253f62fc70f07aeee635711000000"

        assertEquals(
            "e8151a2af31c368a35053ddd4bdb285a8595c769a3ad83e0fa02314a602d4609",
            WalletRpc.transactionIdOf(signed)
        )
    }

    @Test
    fun `transactionIdOf refuses a truncated or malformed transaction`() {
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf("01000000") }
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf("zz") }
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf("0100") }
    }

    @Test
    fun `transactionIdOf reads two-byte and four-byte script lengths`() {
        // A script of 253 bytes uses the 0xfd form; a zero-length script encoded with the 0xfe
        // form is non-minimal but still parseable, and the parser must walk it without failing.
        val longScript = legacyTx(scriptLen = "fdfd00" + "00".repeat(253))
        assertEquals(legacyTxid(longScript), WalletRpc.transactionIdOf(longScript))

        val fourByteLen = legacyTx(scriptLen = "fe00000000")
        assertEquals(legacyTxid(fourByteLen), WalletRpc.transactionIdOf(fourByteLen))
    }

    @Test
    fun `transactionIdOf reads an eight-byte input count and refuses a negative one`() {
        // The 0xff form is not minimal for count 1, but the parser accepts it and must consume all
        // eight length bytes. The stripped bytes are hashed as they appear in the input.
        val eightByteCount = "01000000" + "ff" + "0100000000000000" +
            "00".repeat(36) + "00" + "ffffffff" +
            "01" + "0000000000000000" + "00" + "00000000"
        assertEquals(legacyTxid(eightByteCount), WalletRpc.transactionIdOf(eightByteCount))

        val huge = "01000000" + "ff" + "ff".repeat(8) + "00".repeat(40)
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf(huge) }
    }

    @Test
    fun `transactionIdOf refuses truncated varints, trailing bytes and unknown witness flags`() {
        val truncatedTwoByte = "01000000" + "01" + "00".repeat(36) + "fd" + "01"
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf(truncatedTwoByte) }
        val truncatedFourByte = "01000000" + "01" + "00".repeat(36) + "fe" + "000000"
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf(truncatedFourByte) }

        val valid = legacyTx(scriptLen = "00")
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf(valid + "00") }

        // Marker 00 with flag 02 is not a witness format this parser knows.
        val badFlag = "01000000" + "0002" + "00".repeat(41)
        expectFailure("Invalid transaction hex") { WalletRpc.transactionIdOf(badFlag) }
    }

    /** A minimal legacy transaction with one input and one output; [scriptLen] is hex-encoded. */
    private fun legacyTx(scriptLen: String): String =
        "01000000" + "01" + "00".repeat(36) + scriptLen + "ffffffff" +
            "01" + "0000000000000000" + "00" + "00000000"

    /** Double SHA-256 of the full bytes, byte-reversed: the txid of a legacy transaction. */
    private fun legacyTxid(hex: String): String {
        val bytes = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(md.digest(bytes)).reversed().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `transaction reports conflicted and abandoned state with conflicting txids`() = runBlocking {
        runtime.objectReply = {
            JSONObject()
                .put("txid", "original")
                .put("confirmations", -1)
                .put("amount", -0.01)
                .put("abandoned", true)
                .put("walletconflicts", JSONArray().put("replacement"))
        }

        val tx = WalletRpc(runtime).transaction("original")!!

        assertTrue("a negative confirmation count is conflicted", tx.conflictedOrAbandoned)
        assertTrue("abandoned is reported", tx.abandoned)
        assertEquals(listOf("replacement"), tx.conflicts)
    }

    @Test
    fun `transactions reports abandoned and conflicted entries from listtransactions`() = runBlocking {
        runtime.arrayReply = JSONArray()
            .put(
                JSONObject()
                    .put("txid", "cc")
                    .put("category", "send")
                    .put("amount", -0.01)
                    .put("confirmations", -2)
                    .put("walletconflicts", JSONArray().put("dd"))
            )
            .put(
                JSONObject()
                    .put("txid", "ee")
                    .put("category", "send")
                    .put("amount", -0.02)
                    .put("confirmations", 0)
                    .put("abandoned", true)
            )
            .put(
                JSONObject()
                    .put("txid", "ff")
                    .put("category", "send")
                    .put("amount", -0.03)
                    .put("confirmations", 0)
            )

        val txs = WalletRpc(runtime).transactions()

        assertFalse("an ordinary unconfirmed transaction is not conflicted", txs[0].conflictedOrAbandoned)
        assertTrue(txs[1].conflictedOrAbandoned)
        assertTrue(txs[2].conflictedOrAbandoned)
        assertEquals(listOf("dd"), txs[2].conflicts)
    }

    @Test
    fun `walletInfo reports the unlock deadline so the lock can be verified`() = runBlocking {
        runtime.objectReply = { JSONObject().put("balance", 0.0).put("unlocked_until", 1794240000L) }
        assertEquals(1794240000L, WalletRpc(runtime).walletInfo().unlockedUntil)

        runtime.objectReply = { JSONObject().put("balance", 0.0).put("unlocked_until", 0L) }
        assertEquals(0L, WalletRpc(runtime).walletInfo().unlockedUntil)
    }
}
