package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.CoreRpcException
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.ReceiveAddressBook
import org.stohncoin.wallet.wallet.StorageFailureException
import org.stohncoin.wallet.wallet.WalletRpc

@RunWith(RobolectricTestRunner::class)
class NodeControllerStorageFailureTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var backendField: java.lang.reflect.Field
    private lateinit var stateFlow: MutableStateFlow<NodeController.State>
    private var previousBackend: RuntimeBackend? = null
    private val recipient = "SRecipientAddressForTests0000000000000000"
    private val validHex = "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000"

    private inner class FakeNode(
        var listTransactionsFailure: Throwable? = null,
        var failTransactionsFromCall: Int? = null,
        var newAddressFailure: Throwable? = null,
        var fundedPsbtFailure: Throwable? = null,
        var signingFailure: Throwable? = null,
        var broadcastFailure: Throwable? = null
    ) : RuntimeBackend {
        var broadcasts = 0
        var finalized = 0
        var newAddressCalls = 0
        var listTransactionsCalls = 0
        var statusCalls = 0
        var stops = 0

        override val dataDir: File = File("/tmp/fake-storage")
        override val rpcPort: Int = 10810
        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() { stops++ }
        override suspend fun status(): RuntimeBackend.NodeInfo {
            statusCalls++
            return RuntimeBackend.NodeInfo(blocks = 1, headers = 1, peers = 1, ibd = false)
        }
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

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
            when (method) {
                "getwalletinfo" -> JSONObject().put("balance", 0.0).put("unlocked_until", 1L)
                "walletcreatefundedpsbt" -> {
                    fundedPsbtFailure?.let { throw it }
                    JSONObject().put("psbt", "psbt-quoted").put("fee", 0.00002)
                }
                "walletprocesspsbt" -> {
                    signingFailure?.let { throw it }
                    JSONObject().put("psbt", "psbt-signed")
                }
                "finalizepsbt" -> {
                    finalized++
                    JSONObject().put("hex", validHex).put("complete", true)
                }
                "getaddressinfo" -> JSONObject().put("ischange", false)
                else -> JSONObject()
            }

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String =
            when (method) {
                "getnewaddress" -> {
                    newAddressCalls++
                    newAddressFailure?.let { throw it }
                    "SaddrReceive$newAddressCalls"
                }
                "sendrawtransaction" -> {
                    broadcasts++
                    broadcastFailure?.let { throw it }
                    "sent"
                }
                else -> ""
            }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray =
            when (method) {
                "listtransactions" -> {
                    listTransactionsCalls++
                    if (failTransactionsFromCall?.let { listTransactionsCalls >= it } == true) {
                        throw CoreRpcException("database or disk is full")
                    }
                    listTransactionsFailure?.let { throw it }
                    JSONArray()
                }
                else -> JSONArray()
            }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        stateFlow = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(node) as MutableStateFlow<NodeController.State>
        previousBackend = backendField.get(node) as RuntimeBackend?
        NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }.set(node, "stohn-wallet")
        NodeController::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }.set(node, null)
        stateFlow.value = NodeController.State(status = NodeController.Status.READY)
    }

    @After
    fun tearDown() {
        backendField.set(node, previousBackend)
        NodeController::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }.set(node, null)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
    }

    private fun estimate() = WalletRpc.FeeEstimate(
        feeSatoshis = 1_000L,
        totalSatoshis = 11_000L,
        recipientSatoshis = 10_000L,
        fundedPsbt = "psbt-quoted",
        address = recipient
    )

    @Test
    fun `isStorageFailure covers wallet writes and app record failures`() {
        assertTrue(NodeController.isStorageFailure(CoreRpcException("database write failed")))
        assertTrue(NodeController.isStorageFailure(IllegalStateException("wallet database is full")))
        assertTrue(NodeController.isStorageFailure(PendingSendWriteException()))
        assertTrue(NodeController.isStorageFailure(org.stohncoin.wallet.wallet.ReceiveAddressWriteException()))
        assertFalse(NodeController.isStorageFailure(IllegalStateException("wallet is locked")))
    }

    @Test
    fun `fee estimate reports a storage failure instead of a coin selection error`() = runBlocking {
        val fake = FakeNode(fundedPsbtFailure = CoreRpcException("database or disk is full"))
        backendField.set(node, fake)

        val failure = runCatching { node.estimateFee(recipient, 100_000L, false) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is StorageFailureException)
        assertTrue("message must name storage", failure!!.message.orEmpty().contains("storage"))
        assertTrue("message must keep the cause", failure.message.orEmpty().contains("database or disk is full"))
        assertFalse("storage must not read as coin selection", failure.message.orEmpty().contains("Selected coins"))
        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
        assertTrue("state must report storage", stateFlow.value.message.contains("storage"))
    }

    @Test
    fun `a signing storage failure stops the send before broadcast and leaves no record`() = runBlocking {
        val fake = FakeNode(signingFailure = CoreRpcException("database write failed"))
        backendField.set(node, fake)
        val pending = NodeController::class.java.getDeclaredField("pendingSendStore").apply { isAccessible = true }.get(node) as PendingSendStore
        pending.clear()

        val failure = runCatching { node.send(estimate(), "hunter2".toCharArray()) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is StorageFailureException)
        assertTrue("message must name storage", failure!!.message.orEmpty().contains("storage"))
        assertEquals("nothing may be finalized", 0, fake.finalized)
        assertEquals("nothing may be broadcast", 0, fake.broadcasts)
        assertTrue("no pending record may be written", node.pendingSendIntents().isEmpty())
        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
    }

    @Test
    fun `a broadcast storage refusal is reported and settles the pending record`() = runBlocking {
        val fake = FakeNode(broadcastFailure = CoreRpcException("database write failed"))
        backendField.set(node, fake)
        val pending = NodeController::class.java.getDeclaredField("pendingSendStore").apply { isAccessible = true }.get(node) as PendingSendStore
        pending.clear()

        val failure = runCatching { node.send(estimate(), "hunter2".toCharArray()) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is StorageFailureException)
        assertTrue("message must name storage", failure!!.message.orEmpty().contains("storage"))
        assertEquals("the broadcast was attempted once", 1, fake.broadcasts)
        assertTrue("a definite refusal settles the pending record", node.pendingSendIntents().isEmpty())
        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
    }

    @Test
    fun `a failed legacy pending owner write reports storage without crashing pending reads`() = runBlocking {
        val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val storeField = NodeController::class.java.getDeclaredField("pendingSendStore").apply { isAccessible = true }
        val networkField = NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
        val realPrefs = prefsField.get(node) as SharedPreferences
        val realStore = storeField.get(node) as PendingSendStore
        val previousNetwork = networkField.get(node)
        networkField.set(node, RuntimeBackend.Network.MAINNET)
        val scopedKey = NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "stohn-wallet")
        realPrefs.edit()
            .remove(PendingSendStore.KEY)
            .remove(PendingSendStore.OWNER_KEY)
            .remove(scopedKey)
            .commit()
        val legacy = PendingSend(
            recipient = recipient,
            recipientSatoshis = 10_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = System.currentTimeMillis()
        )
        PendingSendStore(realPrefs).record(legacy)
        val failing = FailingPrefs(realPrefs)
        prefsField.set(node, failing)
        storeField.set(node, PendingSendStore(failing, key = { scopedKey }))
        try {
            val corrupt = runCatching { node.isPendingSendsCorrupt() }
            assertTrue("the corruption read must not crash: $corrupt", corrupt.isSuccess)
            assertFalse(corrupt.getOrThrow())
            val retired = runCatching { node.retiredSends() }
            assertTrue("the retired read must not crash: $retired", retired.isSuccess)
            assertTrue(retired.getOrThrow().isEmpty())

            val load = runCatching { node.pendingSends() }.exceptionOrNull()
            assertTrue("the pending load must fail as a storage error: $load", load is StorageFailureException)
            assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
            assertTrue("state must report storage: ${stateFlow.value.message}", stateFlow.value.message.contains("storage"))
            assertFalse("a failed owner write must not claim the legacy record", realPrefs.contains(PendingSendStore.OWNER_KEY))
            assertEquals("the legacy record must stay", listOf(legacy), PendingSendStore(realPrefs).all())
        } finally {
            prefsField.set(node, realPrefs)
            storeField.set(node, realStore)
            networkField.set(node, previousNetwork)
            realPrefs.edit()
                .remove(PendingSendStore.KEY)
                .remove(PendingSendStore.OWNER_KEY)
                .remove(scopedKey)
                .commit()
        }
    }

    @Test
    fun `a payment check storage failure is reported during sync`() = runBlocking {
        val fake = FakeNode(listTransactionsFailure = CoreRpcException("database or disk is full"))
        backendField.set(node, fake)

        val failure = runCatching { node.checkNewPayments(fake) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is StorageFailureException)
        assertTrue("message must name storage", failure!!.message.orEmpty().contains("storage"))
        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
        assertTrue("state must report storage", stateFlow.value.message.contains("storage"))
    }

    @Test
    fun `a periodic payment check storage failure ends the sync poll in ERROR`() {
        val fake = FakeNode(failTransactionsFromCall = 2)
        backendField.set(node, null)

        node.startCoreFromService(
            install = {},
            resolvePins = { error("pins are not needed for this test") },
            createBackend = { _, _, _, _, _ -> fake }
        )
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while ((stateFlow.value.status != NodeController.Status.ERROR || backendField.get(node) != null) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }

            assertEquals(
                "the periodic payment check must move the poll to ERROR",
                NodeController.Status.ERROR,
                stateFlow.value.status
            )
            assertTrue("state must report storage: ${stateFlow.value.message}", stateFlow.value.message.contains("storage"))
            assertEquals("one startup check plus one periodic check", 2, fake.listTransactionsCalls)
            assertEquals("the failed run must stop its backend", 1, fake.stops)

            val statusCallsAtError = fake.statusCalls
            Thread.sleep(3_500)

            assertEquals("the poll must not make another status call", statusCallsAtError, fake.statusCalls)
            assertEquals("ERROR must stay after the poll stops", NodeController.Status.ERROR, stateFlow.value.status)
            assertEquals("the stopped run must stay stopped", 1, fake.stops)
            assertEquals("the stopped run must drop its backend", null, backendField.get(node))
        } finally {
            node.stopCoreFromService()
            // This start writes the first receiving address and notification baseline into the
            // controller's preferences; clear them so later tests in this class start empty.
            val prefs = NodeController::class.java.getDeclaredField("prefs")
                .apply { isAccessible = true }.get(node) as android.content.SharedPreferences
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun `a failed inbound-peer save throws and leaves a running node alone`() = runBlocking {
        val fake = FakeNode()
        backendField.set(node, fake)
        val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val realPrefs = prefsField.get(node) as SharedPreferences
        realPrefs.edit().putBoolean("allow_inbound_peers", false).commit()
        prefsField.set(node, FailingPrefs(realPrefs))
        try {
            val failure = runCatching { node.setAllowInboundPeers(true) }.exceptionOrNull()

            assertTrue("storage failure was $failure", failure is StorageFailureException)
            assertTrue("message must name the setting: $failure", failure!!.message.orEmpty().contains("inbound peer"))
            assertFalse("a failed save must keep the old value", node.allowInboundPeers())
            assertEquals("a failed save must not restart the node", 0, fake.stops)
            assertEquals(NodeController.Status.READY, stateFlow.value.status)
        } finally {
            prefsField.set(node, realPrefs)
        }
    }

    @Test
    fun `a failed custom-peer save throws and keeps the old peer`() = runBlocking {
        val fake = FakeNode()
        backendField.set(node, fake)
        val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val realPrefs = prefsField.get(node) as SharedPreferences
        realPrefs.edit().putString("mainnet_peer", "old.example.org").commit()
        prefsField.set(node, FailingPrefs(realPrefs))
        try {
            val failure = runCatching { node.setMainnetPeer("new.example.org") }.exceptionOrNull()

            assertTrue("storage failure was $failure", failure is StorageFailureException)
            assertTrue("message must name the peer: $failure", failure!!.message.orEmpty().contains("Mainnet peer"))
            assertEquals("a failed save must keep the old peer", "old.example.org", node.mainnetPeer())
            assertEquals("a failed save must not restart the node", 0, fake.stops)
            assertEquals(NodeController.Status.READY, stateFlow.value.status)
        } finally {
            prefsField.set(node, realPrefs)
        }
    }

    @Test
    fun `a failed network save keeps a running node on its old network`() = runBlocking {
        val fake = FakeNode()
        backendField.set(node, fake)
        val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val networkField = NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
        val realPrefs = prefsField.get(node) as SharedPreferences
        val previousNetwork = networkField.get(node)
        realPrefs.edit().remove("network").commit()
        networkField.set(node, RuntimeBackend.Network.MAINNET)
        prefsField.set(node, FailingPrefs(realPrefs))
        try {
            val failure = runCatching { node.applyNetwork(RuntimeBackend.Network.TESTNET) }.exceptionOrNull()

            assertTrue("storage failure was $failure", failure is StorageFailureException)
            assertTrue("message must name the network: $failure", failure!!.message.orEmpty().contains("network"))
            assertEquals("the running node must stay on mainnet", RuntimeBackend.Network.MAINNET, node.network())
            assertEquals("the old network must not be overwritten", null, realPrefs.getString("network", null))
            assertEquals("a failed save must not stop the node", 0, fake.stops)
            assertEquals(NodeController.Status.READY, stateFlow.value.status)
        } finally {
            prefsField.set(node, realPrefs)
            networkField.set(node, previousNetwork)
        }
    }

    @Test
    fun `a failed receiving-address wallet write keeps the saved list unchanged`() = runBlocking {
        val fake = FakeNode(newAddressFailure = CoreRpcException("database or disk is full"))
        backendField.set(node, fake)
        val prefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        val key = ReceiveAddressBook.key("MAINNET", "stohn-wallet")
        prefs.edit().remove(key).commit()

        val failure = runCatching { node.receiveAddresses() }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is StorageFailureException)
        assertTrue("message must name storage", failure!!.message.orEmpty().contains("storage"))
        assertEquals("one wallet address write was attempted", 1, fake.newAddressCalls)
        assertEquals("the saved address list must stay empty", null, prefs.getString(key, null))
        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
    }

    private class FailingPrefs(private val delegate: SharedPreferences) : SharedPreferences {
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

        private class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor { real.putString(key, value); return this }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { real.putStringSet(key, values); return this }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { real.putInt(key, value); return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { real.putLong(key, value); return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { real.putFloat(key, value); return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { real.putBoolean(key, value); return this }
            override fun remove(key: String?): SharedPreferences.Editor { real.remove(key); return this }
            override fun clear(): SharedPreferences.Editor { real.clear(); return this }
            override fun commit(): Boolean = false
            override fun apply() = Unit
        }
    }
}
