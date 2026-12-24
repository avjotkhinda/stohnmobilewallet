package org.stohncoin.wallet.core

import android.content.Context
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
        var newAddressFailure: Throwable? = null,
        var fundedPsbtFailure: Throwable? = null,
        var signingFailure: Throwable? = null,
        var broadcastFailure: Throwable? = null
    ) : RuntimeBackend {
        var broadcasts = 0
        var finalized = 0
        var newAddressCalls = 0

        override val dataDir: File = File("/tmp/fake-storage")
        override val rpcPort: Int = 10810
        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?
        ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")

        override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) = Unit

        override suspend fun rpcPassphraseVoid(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ) = Unit

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?): JSONObject =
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
}
