package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * Wallet lock assurance at the controller.
 *
 * A `walletlock` reply or a swallowed timeout does not prove the decrypted key left memory, so
 * every lock is checked in `getwalletinfo`. A failed lock must be visible to the user, must not
 * turn a successful send into a failed one, and after a passkey change it must restart Core so
 * the new process opens the wallet locked.
 */
@RunWith(RobolectricTestRunner::class)
class NodeControllerLockTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var backendField: java.lang.reflect.Field
    private var previousBackend: RuntimeBackend? = null
    private var previousRestart: (suspend (RuntimeBackend, String) -> Unit)? = null

    // A structurally valid legacy transaction: one input, one output, empty scripts.
    private val rawTx = "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" +
        "01" + "0000000000000000" + "00" + "00000000"
    private val recipient = "SRecipientAddressForTests0000000000000000"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        @Suppress("UNCHECKED_CAST")
        (NodeController::class.java.getDeclaredField("pendingSendStore").apply { isAccessible = true }
            .get(node) as PendingSendStore).clear()
        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        previousBackend = backendField.get(node) as RuntimeBackend?
        previousRestart = node.restartForWalletChange
        node.clearLockWarning()
    }

    @After
    fun tearDown() {
        backendField.set(node, previousBackend)
        previousRestart?.let { node.restartForWalletChange = it }
        node.clearLockWarning()
        @Suppress("UNCHECKED_CAST")
        (NodeController::class.java.getDeclaredField("pendingSendStore").apply { isAccessible = true }
            .get(node) as PendingSendStore).clear()
    }

    /** A wallet whose lock RPC either works, throws, or is ignored (getwalletinfo stays unlocked). */
    private class LockNode(
        var unlocked: Boolean = true,
        private val lockFails: Boolean = false,
        private val lockIgnored: Boolean = false,
        private val rawTx: String
    ) : RuntimeBackend {
        var lockCalls = 0
        var broadcasts = 0
        var quoteCalls = 0

        override val dataDir: File = File("/tmp/fake-lock")
        override val rpcPort: Int = 10820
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
                "getwalletinfo" -> JSONObject()
                    .put("balance", 0.0)
                    .put("unlocked_until", if (unlocked) System.currentTimeMillis() / 1_000L + 120L else 0L)
                "psbtbumpfee" -> {
                    quoteCalls++
                    if (!unlocked) throw org.stohncoin.wallet.runtime.CoreRpcException(
                        "Please enter the wallet passphrase with walletpassphrase first."
                    )
                    JSONObject().put("psbt", "psbt-replacement").put("origfee", 0.00001000).put("fee", 0.00003000)
                }
                "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                "finalizepsbt" -> JSONObject().put("hex", rawTx).put("complete", true)
                "gettransaction" -> {
                    val wanted = params.optString(0)
                    if (wanted == "txid-stuck") {
                        JSONObject()
                            .put("txid", wanted)
                            .put("category", "send")
                            .put("amount", -0.0001)
                            .put("fee", 0.00001)
                            .put("address", "SRecipientAddressForTests0000000000000000")
                            .put("confirmations", 0)
                            .put("timereceived", System.currentTimeMillis() / 1_000L)
                    } else {
                        throw org.stohncoin.wallet.runtime.CoreRpcException(
                            "Invalid or non-wallet transaction id"
                        )
                    }
                }
                else -> JSONObject()
            }

        override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) {
            if (method != "walletlock") return
            lockCalls++
            if (lockFails) error("connection reset")
            if (!lockIgnored) unlocked = false
        }

        override suspend fun rpcPassphraseVoid(
            method: String,
            passphrases: List<CharArray>,
            trailing: List<Any?>,
            walletName: String?
        ) {
            if (method == "walletpassphrase") unlocked = true
        }

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
            if (method != "sendrawtransaction") return ""
            broadcasts++
            return WalletRpc.transactionIdOf(rawTx)
        }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = JSONArray()
    }

    private fun estimate() = WalletRpc.FeeEstimate(
        feeSatoshis = 1_000L,
        totalSatoshis = 11_000L,
        recipientSatoshis = 10_000L,
        fundedPsbt = "psbt-quoted",
        address = recipient
    )

    @Test
    fun `manual lock succeeds only when Core reports the wallet locked`() = runBlocking {
        val fake = LockNode(unlocked = true, rawTx = rawTx)
        backendField.set(node, fake)

        node.lockWallet()

        assertEquals(1, fake.lockCalls)
        assertNull("a confirmed lock clears the warning", node.lockWarning.value)
    }

    @Test
    fun `manual lock throws and warns when the wallet stays unlocked`() = runBlocking {
        val fake = LockNode(unlocked = true, lockIgnored = true, rawTx = rawTx)
        backendField.set(node, fake)

        val failure = runCatching { node.lockWallet() }.exceptionOrNull()

        assertTrue("an unconfirmed lock must not report success", failure is WalletLockException)
        assertEquals("the lock is retried once", 2, fake.lockCalls)
        assertTrue(node.lockWarning.value.orEmpty().contains("did not confirm"))
    }

    @Test
    fun `manual lock throws when the lock RPC fails`() = runBlocking {
        val fake = LockNode(unlocked = true, lockFails = true, rawTx = rawTx)
        backendField.set(node, fake)

        val failure = runCatching { node.lockWallet() }.exceptionOrNull()

        assertTrue("a failed lock RPC must surface", failure is WalletLockException)
        assertEquals(2, fake.lockCalls)
        assertNotNull(node.lockWarning.value)
    }

    @Test
    fun `a send still returns its txid when the wallet cannot be locked, and warns`() = runBlocking {
        val fake = LockNode(unlocked = true, lockIgnored = true, rawTx = rawTx)
        backendField.set(node, fake)

        val txid = node.send(estimate(), "hunter2".toCharArray())

        assertEquals(WalletRpc.transactionIdOf(rawTx), txid)
        assertEquals("the broadcast happened once", 1, fake.broadcasts)
        assertEquals("the lock is retried once", 2, fake.lockCalls)
        assertTrue(
            "the failed lock must be shown to the user",
            node.lockWarning.value.orEmpty().contains("did not confirm the wallet lock")
        )
        assertTrue("a sent payment leaves no pending record", node.pendingSendIntents().isEmpty())
    }

    @Test
    fun `a fee bump quote unlocks a locked encrypted wallet and locks it again`() = runBlocking {
        val fake = LockNode(unlocked = false, rawTx = rawTx)
        backendField.set(node, fake)

        val quote = node.prepareFeeBump("txid-stuck", null, "hunter2".toCharArray())

        assertEquals("psbt-replacement", quote.psbt)
        assertEquals(1, fake.quoteCalls)
        assertEquals("the wallet is locked again after the quote", false, fake.unlocked)
        assertEquals("the wallet is locked after quoting", 1, fake.lockCalls)
        assertNull(node.lockWarning.value)
    }

    @Test
    fun `a fee bump quote on an encrypted wallet requires a passkey`() = runBlocking {
        val fake = LockNode(unlocked = false, rawTx = rawTx)
        backendField.set(node, fake)

        val failure = runCatching { node.prepareFeeBump("txid-stuck", null, null) }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("Wallet passkey is required"))
        assertEquals("no quote may reach Core without the passkey", 0, fake.quoteCalls)
        assertEquals("a refused quote does not try to lock", 0, fake.lockCalls)
    }

    @Test
    fun `a fee bump unlocks, broadcasts the replacement once, and locks the wallet`() = runBlocking {
        val fake = LockNode(unlocked = true, rawTx = rawTx)
        backendField.set(node, fake)
        val quote = WalletRpc.FeeBumpQuote("txid-stuck", "psbt-replacement", 1_000L, 3_000L)

        val txid = node.sendFeeBump(quote, "hunter2".toCharArray())

        assertEquals(WalletRpc.transactionIdOf(rawTx), txid)
        assertEquals("the replacement is broadcast once", 1, fake.broadcasts)
        assertEquals("the wallet is locked after signing", 1, fake.lockCalls)
        assertNull(node.lockWarning.value)
    }

    @Test
    fun `a fee bump on an encrypted wallet refuses a missing passkey`() = runBlocking {
        val fake = LockNode(unlocked = true, rawTx = rawTx)
        backendField.set(node, fake)
        val quote = WalletRpc.FeeBumpQuote("txid-stuck", "psbt-replacement", 1_000L, 3_000L)

        val failure = runCatching { node.sendFeeBump(quote, null) }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("Wallet passkey is required"))
        assertEquals("nothing is broadcast without the passkey", 0, fake.broadcasts)
    }

    @Test
    fun `a send clears an earlier warning once the lock is confirmed`() = runBlocking {
        val fake = LockNode(unlocked = true, rawTx = rawTx)
        backendField.set(node, fake)

        node.send(estimate(), "hunter2".toCharArray())

        assertEquals(1, fake.lockCalls)
        assertNull(node.lockWarning.value)
    }

    @Test
    fun `an unconfirmed lock after a passkey change restarts Core and throws`() = runBlocking {
        val fake = LockNode(unlocked = true, lockIgnored = true, rawTx = rawTx)
        backendField.set(node, fake)
        var restarts = 0
        node.restartForWalletChange = { _, _ -> restarts++ }

        val failure = runCatching {
            node.changeWalletPassphrase("old-pass".toCharArray(), "new-pass".toCharArray())
        }.exceptionOrNull()

        assertTrue("the failed lock must surface", failure is WalletLockException)
        assertEquals("Core must be restarted to force the wallet locked", 1, restarts)
        assertTrue(node.lockWarning.value.orEmpty().contains("did not confirm"))
    }

    @Test
    fun `a confirmed lock after a passkey change does not restart Core`() = runBlocking {
        val fake = LockNode(unlocked = true, rawTx = rawTx)
        backendField.set(node, fake)
        var restarts = 0
        node.restartForWalletChange = { _, _ -> restarts++ }

        node.changeWalletPassphrase("old-pass".toCharArray(), "new-pass".toCharArray())

        assertEquals(0, restarts)
        assertNull(node.lockWarning.value)
    }
}
