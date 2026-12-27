package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.wallet.isAmbiguousBroadcast

/**
 * The send gate at the controller: one lock around the whole send, an exact txid per record, and a
 * refusal while the record of earlier payments is damaged.
 */
@RunWith(RobolectricTestRunner::class)
class PendingSendGateTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var store: PendingSendStore
    private lateinit var prefs: SharedPreferences
    private lateinit var backendField: java.lang.reflect.Field
    private var previousBackend: RuntimeBackend? = null

    private val recipient = "SRecipientAddressForTests0000000000000000"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        store = field("pendingSendStore") as PendingSendStore
        store.clear()
        store.dismissRetired()
        prefs = field("prefs") as SharedPreferences
        backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        previousBackend = backendField.get(node) as RuntimeBackend?
    }

    @After
    fun tearDown() {
        store.clear()
        store.dismissRetired()
        backendField.set(node, previousBackend)
    }

    private fun field(name: String): Any? =
        NodeController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(node)

    private fun estimate() = WalletRpc.FeeEstimate(
        feeSatoshis = 1_000L,
        totalSatoshis = 11_000L,
        recipientSatoshis = 10_000L,
        fundedPsbt = "psbt-quoted",
        address = recipient
    )

    /** A backend that fails the broadcast the way a dropped socket does: the payment may exist. */
    private class FakeNode(
        private val listed: JSONArray = JSONArray(),
        private val unlockDelayMillis: Long = 0L,
        private val broadcastFails: Boolean = true
    ) : RuntimeBackend {
        var broadcasts = 0
        var finalized = 0

        override val dataDir: File = File("/tmp/fake-gate")
        override val rpcPort: Int = 10810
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

        override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) {
            // Holds the first send inside its RPC long enough for a second caller to reach the gate.
            if (method == "walletpassphrase" && unlockDelayMillis > 0L) delay(unlockDelayMillis)
        }

        override suspend fun rpcPassphraseVoid(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ) {
            // Holds the first send inside its RPC long enough for a second caller to reach the gate.
            if (method == "walletpassphrase" && unlockDelayMillis > 0L) delay(unlockDelayMillis)
        }

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
            when (method) {
                "getwalletinfo" -> JSONObject().put("balance", 0.0).put("unlocked_until", 1L)
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> {
                    finalized++
                    JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
                }
                "gettransaction" -> {
                    val wanted = params.optString(0)
                    var found: JSONObject? = null
                    for (i in 0 until listed.length()) {
                        val item = listed.optJSONObject(i)
                        if (item?.optString("txid") == wanted) found = item
                    }
                    found ?: throw org.stohncoin.wallet.runtime.CoreRpcException("Invalid or non-wallet transaction id")
                }
                else -> JSONObject()
            }

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
            if (method != "sendrawtransaction") return ""
            broadcasts++
            if (broadcastFails) throw IOException("connection reset after Core broadcast the payment")
            return "sent"
        }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = listed
    }

    private fun listedSend(
        txid: String,
        confirmations: Int = 0,
        abandoned: Boolean = false,
        conflicts: List<String> = emptyList()
    ) = JSONObject()
        .put("txid", txid)
        .put("category", "send")
        .put("amount", -0.0001)
        .put("address", recipient)
        .put("confirmations", confirmations)
        .put("abandoned", abandoned)
        .put("walletconflicts", JSONArray().apply { conflicts.forEach { put(it) } })
        .put("timereceived", System.currentTimeMillis() / 1_000L)

    @Test
    fun `two concurrent sends reach Core once`() = runBlocking {
        // The pending check and the record are not enough on their own: without one lock over the
        // whole flow both callers see an empty list and both broadcast a payment.
        val fake = FakeNode(unlockDelayMillis = 300L)
        backendField.set(node, fake)

        val results = listOf(
            async(Dispatchers.IO) { runCatching { node.send(estimate(), "hunter2".toCharArray()) } },
            async(Dispatchers.IO) { runCatching { node.send(estimate(), "hunter2".toCharArray()) } }
        ).awaitAll()

        assertEquals("only one transaction may reach Core", 1, fake.broadcasts)
        assertEquals("only one transaction may be finalized", 1, fake.finalized)
        val failures = results.mapNotNull { it.exceptionOrNull() }
        assertEquals("both calls must report an outcome", 2, failures.size)
        assertEquals(
            "the second caller must be refused by the pending gate, not broadcast",
            1,
            failures.count { it is PendingSendUnresolvedException }
        )
        assertEquals(
            "only the first call reaches the broadcast, and its lost reply is reported",
            1,
            failures.count { it.isAmbiguousBroadcast() }
        )
        assertEquals("one ambiguous payment is recorded", 1, node.pendingSendIntents().size)
    }

    @Test
    fun `a mixed corrupt pending store blocks every send and preserves the raw text`() = runBlocking {
        val fake = FakeNode()
        backendField.set(node, fake)
        val raw = "[{\"recipient\":\"$recipient\",\"recipientSatoshis\":10000,\"feeSatoshis\":1000,\"createdAtMillis\":1},{\"recipient\":\"$recipient\"}]"
        prefs.edit().putString(PendingSendStore.KEY, raw).commit()

        val outcome = runCatching { node.send(estimate(), null) }

        assertTrue(
            "a single malformed entry must block the send as corrupt",
            outcome.exceptionOrNull() is PendingSendStateCorruptException
        )
        assertEquals("nothing may reach Core", 0, fake.broadcasts)
        assertEquals("nothing may be finalized", 0, fake.finalized)
        assertEquals("the original text must be preserved", raw, prefs.getString(PendingSendStore.KEY, null))
        assertTrue("the store still reports itself damaged after a restart", PendingSendStore(prefs).isCorrupt())

        // The user resolves the damaged list by hand; the copy is kept for the record.
        assertTrue(node.discardCorruptPendingSends())
        assertEquals(raw, prefs.getString(PendingSendStore.DAMAGED_KEY, null))
        assertFalse(node.isPendingSendsCorrupt())
    }

    @Test
    fun `an unencrypted wallet can send`() = runBlocking {
        val fake = object : RuntimeBackend {
            var finalized = 0
            var broadcasts = 0
            override val dataDir: File = File("/tmp/fake-unencrypted")
            override val rpcPort: Int = 10810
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
            override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
                when (method) {
                    "getwalletinfo" -> JSONObject().put("balance", 0.0)
                    "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                    "finalizepsbt" -> {
                        finalized++
                        JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
                    }
                    else -> JSONObject()
                }
            override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
                if (method == "sendrawtransaction") broadcasts++
                return "sent"
            }
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = JSONArray()
        }
        backendField.set(node, fake)

        val outcome = runCatching { node.send(estimate(), null) }

        val txid = outcome.getOrNull()
        assertNotNull("an unencrypted wallet may send", txid)
        assertEquals("the quoted transaction is the one that is sent", 1, fake.finalized)
        assertEquals("the quoted transaction is the one that is broadcast", 1, fake.broadcasts)
    }

    @Test
    fun `a damaged pending store blocks every send`() = runBlocking {
        // An unreadable record may describe a payment with an unknown outcome. Reading it as empty
        // would let a second payment out, so nothing may be sent until it is repaired.
        val fake = FakeNode()
        backendField.set(node, fake)
        prefs.edit().putString(PendingSendStore.KEY, "[{\"recipient\":").commit()

        val outcome = runCatching { node.send(estimate(), null) }

        assertTrue(
            "the send must be refused as corrupt",
            outcome.exceptionOrNull() is PendingSendStateCorruptException
        )
        assertEquals("nothing may reach Core", 0, fake.broadcasts)
        assertEquals("nothing may be finalized", 0, fake.finalized)
    }

    @Test
    fun `a user-confirmed clear lifts the damaged block`() = runBlocking {
        // The block has to have a way out, or one unreadable record stops every payment for good.
        // The user checks Transactions, confirms, and the wallet is asked once more first.
        val fake = FakeNode()
        backendField.set(node, fake)
        prefs.edit().putString(PendingSendStore.KEY, "[{\"recipient\":").commit()
        assertTrue("the store must start damaged", node.isPendingSendsCorrupt())

        assertTrue("the clear goes through when the wallet answers", node.discardCorruptPendingSends())
        assertFalse("the record is readable again", node.isPendingSendsCorrupt())
        assertEquals(
            "the damaged text is kept for the record",
            "[{\"recipient\":",
            prefs.getString(PendingSendStore.DAMAGED_KEY, null)
        )

        val outcome = runCatching { node.send(estimate(), null) }
        assertFalse(
            "the send must no longer be refused as corrupt",
            outcome.exceptionOrNull() is PendingSendStateCorruptException
        )
        assertEquals("the cleared gate lets the send reach Core", 1, fake.broadcasts)
    }

    @Test
    fun `the clear is refused while the wallet cannot answer`() = runBlocking {
        // Clearing is the user's decision, not a guess: a node that cannot list transactions could
        // not have shown the payment that may be hiding behind the damaged record.
        backendField.set(node, null)
        prefs.edit().putString(PendingSendStore.KEY, "[{\"recipient\":").commit()

        assertFalse(
            "a node that cannot answer must not clear the record",
            node.discardCorruptPendingSends()
        )
        assertTrue("the record stays damaged", node.isPendingSendsCorrupt())
    }

    @Test
    fun `only the transaction the record names settles it`() = runBlocking {
        val listed = JSONArray()
        val fake = FakeNode(listed = listed)
        backendField.set(node, fake)

        runCatching { node.send(estimate(), null) }
        val recorded = node.pendingSendIntents().single()
        assertTrue("the record must name its transaction", recorded.txid.isNotBlank())

        // Same address, same amount, another transaction: the older lookalike must not settle it.
        listed.put(listedSend(txid = "bb".repeat(32)))
        assertFalse(
            "a lookalike payment must leave the record pending",
            node.pendingSends().isEmpty()
        )

        listed.put(listedSend(txid = recorded.txid))
        assertTrue(
            "the named transaction must settle the record",
            node.pendingSends().isEmpty()
        )
        assertTrue("the settled record must be gone from disk", node.pendingSendIntents().isEmpty())
    }

    @Test
    fun `a pending payment in one wallet does not block or settle another wallet`() = runBlocking {
        val activeField = NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousActive = activeField.get(node) as String?
        val previousFlow = flow.value
        fun setActiveWallet(name: String?) {
            activeField.set(node, name)
            flow.value = name
        }
        val fake = FakeNode()
        backendField.set(node, fake)
        try {
            setActiveWallet("wallet-a")
            val first = PendingSend(recipient, 10_000L, 1_000L, System.currentTimeMillis())
            store.record(first)
            assertEquals(listOf(first), node.pendingSendIntents())

            setActiveWallet("wallet-b")
            assertTrue("wallet B must not see wallet A's pending record", node.pendingSendIntents().isEmpty())
            assertTrue("wallet A's damaged state must not reach wallet B", !node.isPendingSendsCorrupt())
            assertTrue("wallet B has nothing pending to resolve", node.pendingSends().isEmpty())

            // A send in wallet B must reach Core instead of hitting wallet A's pending gate.
            runCatching { node.send(estimate(), null) }
            assertEquals("the send in wallet B must reach Core", 1, fake.broadcasts)
            val recordedByB = node.pendingSendIntents().single()
            assertTrue("wallet B records its own pending payment", recordedByB != first)

            // Working in wallet B must not settle or change wallet A's record.
            setActiveWallet("wallet-a")
            assertEquals("wallet A keeps its own pending record", listOf(first), node.pendingSendIntents())
            assertTrue(
                "wallet A's record must not become wallet B's record",
                node.pendingSendIntents().none { it == recordedByB }
            )
        } finally {
            prefs.edit()
                .remove(NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "wallet-a"))
                .remove(NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "wallet-b"))
                .remove(PendingSendStore.OWNER_KEY)
                .commit()
            setActiveWallet(previousActive)
            flow.value = previousFlow
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun `a replaced or conflicted original settles the record and lifts the block`() = runBlocking {
        // Core keeps an RBF-replaced original in the wallet as conflicted (negative confirmations)
        // or abandoned. It can never confirm, so it must not block later sends.
        val listed = JSONArray()
        val fake = FakeNode(listed = listed)
        backendField.set(node, fake)

        runCatching { node.send(estimate(), null) }
        val recorded = node.pendingSendIntents().single()

        listed.put(
            listedSend(
                txid = recorded.txid,
                confirmations = -1,
                abandoned = true,
                conflicts = listOf("cc".repeat(32))
            )
        )
        assertTrue(
            "a conflicted original must settle the pending record",
            node.pendingSends().isEmpty()
        )
        assertTrue("the settled record must be gone from disk", node.pendingSendIntents().isEmpty())

        // The gate is open again: the next send reaches Core instead of being refused here.
        runCatching { node.send(estimate(), null) }
        assertEquals("the replacement must not keep later sends blocked", 2, fake.broadcasts)
    }
}
