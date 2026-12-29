package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.CoreRpcException
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.PaymentAlreadyKnownException
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.wallet.isAmbiguousBroadcast

/**
 * Fee-bump parity with the ordinary send path: the original/replacement relationship reaches disk
 * before the broadcast, survives a restart, blocks another payment while its outcome is unknown,
 * and settles when the wallet reports either side of the replacement.
 */
@RunWith(RobolectricTestRunner::class)
class FeeBumpPendingParityTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var prefs: SharedPreferences
    private lateinit var backendField: java.lang.reflect.Field
    private var previousBackend: RuntimeBackend? = null

    private val recipient = "SRecipientAddressForTests0000000000000000"
    private val originalTxid = "11".repeat(32)
    private val rawTx = "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" +
        "01" + "0000000000000000" + "00" + "00000000"
    private val replacementTxid = WalletRpc.transactionIdOf(rawTx)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
            .set(node, RuntimeBackend.Network.MAINNET)
        NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
            .set(node, "stohn-wallet")
        @Suppress("UNCHECKED_CAST")
        val networkFlow = NodeController::class.java.getDeclaredField("_activeNetwork")
            .apply { isAccessible = true }.get(node)
            as kotlinx.coroutines.flow.MutableStateFlow<RuntimeBackend.Network>
        networkFlow.value = RuntimeBackend.Network.MAINNET
        @Suppress("UNCHECKED_CAST")
        val walletFlow = NodeController::class.java.getDeclaredField("_activeWallet")
            .apply { isAccessible = true }.get(node)
            as kotlinx.coroutines.flow.MutableStateFlow<String?>
        walletFlow.value = "stohn-wallet"
        val store = (NodeController::class.java.getDeclaredField("pendingSendStore")
            .apply { isAccessible = true }.get(node) as PendingSendStore)
        store.clear()
        store.dismissRetired()
        prefs = NodeController::class.java.getDeclaredField("prefs")
            .apply { isAccessible = true }.get(node) as SharedPreferences
        backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        previousBackend = backendField.get(node) as RuntimeBackend?
    }

    @After
    fun tearDown() {
        val store = (NodeController::class.java.getDeclaredField("pendingSendStore")
            .apply { isAccessible = true }.get(node) as PendingSendStore)
        store.clear()
        store.dismissRetired()
        backendField.set(node, previousBackend)
        NodeController::class.java.getDeclaredField("storageFailure").apply {
            isAccessible = true
            set(node, null)
        }
    }

    private fun txJson(
        txid: String,
        amount: Double = -0.0001,
        confirmations: Int = 0,
        abandoned: Boolean = false,
        conflicts: List<String> = emptyList()
    ) = JSONObject()
        .put("txid", txid)
        .put("category", "send")
        .put("amount", amount)
        .put("fee", 0.00001)
        .put("address", recipient)
        .put("confirmations", confirmations)
        .put("abandoned", abandoned)
        .put("timereceived", System.currentTimeMillis() / 1_000L)
        .put("walletconflicts", JSONArray().apply { conflicts.forEach { put(it) } })

    private fun quote() = WalletRpc.FeeBumpQuote(
        txid = originalTxid,
        psbt = "psbt-replacement",
        oldFeeSatoshis = 1_000L,
        newFeeSatoshis = 3_000L
    )

    private fun estimate() = WalletRpc.FeeEstimate(
        feeSatoshis = 1_000L,
        totalSatoshis = 11_000L,
        recipientSatoshis = 10_000L,
        fundedPsbt = "psbt-quoted",
        address = recipient
    )

    private fun scopedStore(): PendingSendStore = PendingSendStore(
        prefs,
        key = {
            NodeController.pendingSendKey(
                node.networkState.value,
                node.activeWallet.value
            )
        }
    )

    private class FakeBumpNode(
        private val rawTx: String,
        private val replacementTxid: String,
        private val readPending: () -> List<PendingSend>
    ) : RuntimeBackend {
        val reported = mutableMapOf<String, JSONObject>()
        var failure: Throwable? = null
        var broadcasts = 0
        var pendingAtBroadcast: List<PendingSend> = emptyList()

        override val dataDir: File = File("/tmp/fake-fee-bump")
        override val rpcPort: Int = 10830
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
        ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")

        override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) = Unit

        override suspend fun rpcPassphraseVoid(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ) = Unit

        override suspend fun rpcCall(
            method: String,
            params: JSONArray,
            walletName: String?,
            readTimeoutMillis: Int
        ): JSONObject = when (method) {
            "getwalletinfo" -> JSONObject().put("balance", 0.0)
            "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
            "finalizepsbt" -> JSONObject().put("hex", rawTx).put("complete", true)
            "gettransaction" -> {
                val wanted = params.optString(0)
                reported[wanted] ?: throw CoreRpcException("Invalid or non-wallet transaction id")
            }
            else -> JSONObject()
        }

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
            if (method != "sendrawtransaction") return ""
            broadcasts++
            pendingAtBroadcast = readPending()
            failure?.let { throw it }
            return replacementTxid
        }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray =
            JSONArray()
    }

    private fun install(
        failure: Throwable? = null,
        reportOriginal: Boolean = true,
        reportReplacement: Boolean = false
    ): FakeBumpNode {
        val fake = FakeBumpNode(rawTx, replacementTxid) { node.pendingSendIntents() }
        fake.failure = failure
        if (reportOriginal) fake.reported[originalTxid] = txJson(originalTxid)
        if (reportReplacement) fake.reported[replacementTxid] = txJson(replacementTxid)
        backendField.set(node, fake)
        return fake
    }

    @Test
    fun `fee bump records both txids before broadcast and clears after success`() = runBlocking {
        val fake = install()

        val txid = node.sendFeeBump(quote(), null)

        assertEquals(replacementTxid, txid)
        val recorded = fake.pendingAtBroadcast.single()
        assertEquals(replacementTxid, recorded.txid)
        assertEquals("the original txid relationship must be persisted", originalTxid, recorded.replacesTxid)
        assertEquals(recipient, recorded.recipient)
        assertEquals(10_000L, recorded.recipientSatoshis)
        assertEquals(3_000L, recorded.feeSatoshis)
        assertTrue("a definite success settles the record", node.pendingSendIntents().isEmpty())
    }

    @Test
    fun `an ambiguous fee bump keeps both txids, survives a restart and blocks another send`() = runBlocking {
        val fake = install(failure = IOException("connection reset after Core broadcast the replacement"))

        val failure = runCatching { node.sendFeeBump(quote(), null) }.exceptionOrNull()

        assertTrue("the lost reply must be ambiguous", failure!!.isAmbiguousBroadcast())
        val recorded = node.pendingSendIntents().single()
        assertEquals(replacementTxid, recorded.txid)
        assertEquals(originalTxid, recorded.replacesTxid)
        assertEquals("the relationship must survive a new store over the same file", listOf(recorded), scopedStore().all())
        assertTrue(
            "the relationship must already be on disk when Core receives the broadcast",
            fake.pendingAtBroadcast.any { it.txid == replacementTxid && it.replacesTxid == originalTxid }
        )

        val second = runCatching { node.send(estimate(), null) }.exceptionOrNull()
        assertTrue("an unknown replacement outcome must block a new send", second is PendingSendUnresolvedException)
        assertEquals("the blocked send must not reach Core", 1, fake.broadcasts)
    }

    @Test
    fun `a pending fee bump settles when the wallet reports the replacement after restart`() = runBlocking {
        install(failure = IOException("lost reply"))
        runCatching { node.sendFeeBump(quote(), null) }
        assertTrue(node.pendingSendIntents().isNotEmpty())

        // Restart: a new store reads the same record, and Core now reports the replacement.
        val restarted = install(reportOriginal = false, reportReplacement = true)
        assertTrue(restarted.reported.containsKey(replacementTxid))

        assertTrue("the reported replacement settles the record", node.pendingSends().isEmpty())
        assertTrue("the settled record must leave disk", scopedStore().all().isEmpty())
    }

    @Test
    fun `a pending fee bump settles when the wallet marks its original conflicted or abandoned`() = runBlocking {
        install(failure = IOException("lost reply"))
        runCatching { node.sendFeeBump(quote(), null) }
        val pending = node.pendingSendIntents().single()

        // Core no longer knows the replacement, but the original is conflicted by it.
        val fake = FakeBumpNode(rawTx, replacementTxid) { node.pendingSendIntents() }
        fake.reported[originalTxid] = txJson(
            originalTxid,
            confirmations = -1,
            abandoned = true,
            conflicts = listOf(pending.txid)
        )
        backendField.set(node, fake)

        assertTrue("the dead original settles its replacement relationship", node.pendingSends().isEmpty())
        assertTrue(scopedStore().all().isEmpty())
    }

    @Test
    fun `a definite refusal of the fee bump clears the pending replacement`() = runBlocking {
        val fake = install(failure = CoreRpcException("txn-mempool-conflict"))

        val failure = runCatching { node.sendFeeBump(quote(), null) }.exceptionOrNull()

        assertTrue(failure != null)
        assertTrue("a refusal means nothing was broadcast", node.pendingSendIntents().isEmpty())
        assertEquals(1, fake.broadcasts)
    }

    @Test
    fun `an already known replacement returns its txid and clears the pending record`() = runBlocking {
        install(failure = CoreRpcException("txn-already-in-mempool"))

        val txid = node.sendFeeBump(quote(), null)

        assertEquals(replacementTxid, txid)
        assertTrue(node.pendingSendIntents().isEmpty())
    }

    @Test
    fun `the fee bump refuses to broadcast when the replacement record cannot be saved`() = runBlocking {
        val fake = install()
        val failingPrefs = FailingPendingPrefs(prefs)
        NodeController::class.java.getDeclaredField("prefs").apply {
            isAccessible = true
            set(node, failingPrefs)
        }
        try {
            val failure = runCatching { node.sendFeeBump(quote(), null) }.exceptionOrNull()

            assertTrue(failure is PendingSendWriteException)
            assertEquals("no replacement may be broadcast without its record", 0, fake.broadcasts)
        } finally {
            NodeController::class.java.getDeclaredField("prefs").apply {
                isAccessible = true
                set(node, prefs)
            }
        }
    }

    @Test
    fun `a corrupt pending store blocks a fee bump before any Core call`() = runBlocking {
        prefs.edit().putString(PendingSendStore.KEY, "[{").commit()
        val fake = install()

        val failure = runCatching { node.sendFeeBump(quote(), null) }.exceptionOrNull()

        assertTrue(failure is PendingSendStateCorruptException)
        assertEquals("nothing may reach Core", 0, fake.broadcasts)
    }

    @Test
    fun `a fee bump refuses to broadcast when the original transaction cannot be recorded`() = runBlocking {
        val fake = install(reportOriginal = false)

        val failure = runCatching { node.sendFeeBump(quote(), null) }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("original transaction could not be found"))
        assertEquals("no replacement may be broadcast without payment details", 0, fake.broadcasts)
        assertTrue("no partial record may be left", node.pendingSendIntents().isEmpty())
    }

    /** SharedPreferences wrapper whose commit fails for the pending-send key. */
    private class FailingPendingPrefs(private val delegate: SharedPreferences) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            delegate.getStringSet(key, defValues)
        override fun getInt(key: String?, defValue: Int): Int = delegate.getInt(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = delegate.getLong(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
        override fun contains(key: String?): Boolean = delegate.contains(key)
        override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit())
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor {
            private var fail = false
            private fun watch(key: String?) {
                if (key?.startsWith(PendingSendStore.KEY) == true) fail = true
            }
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                watch(key); real.putString(key, value); return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                watch(key); real.putStringSet(key, values); return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                watch(key); real.putInt(key, value); return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                watch(key); real.putLong(key, value); return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                watch(key); real.putFloat(key, value); return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                watch(key); real.putBoolean(key, value); return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                watch(key); real.remove(key); return this
            }
            override fun clear(): SharedPreferences.Editor = this
            override fun commit(): Boolean = if (fail) false else real.commit()
            override fun apply() {
                if (!fail) real.apply()
            }
        }
    }
}
