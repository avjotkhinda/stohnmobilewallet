package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * The receive-address controller keeps one current address across opens and only creates a new
 * address when the user asks for one. Older addresses stay in the list and in the wallet.
 */
@RunWith(RobolectricTestRunner::class)
class ReceiveAddressControllerTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var fake: FakeReceiveNode
    private lateinit var backendField: java.lang.reflect.Field
    private lateinit var activeWalletField: java.lang.reflect.Field
    private var previousBackend: RuntimeBackend? = null
    private var previousWallet: Any? = null

    private class FakeReceiveNode : RuntimeBackend {
        var newAddressCalls = 0
        val existingAddresses = mutableListOf<String>()
        val changeAddresses = mutableSetOf<String>()
        private val issued = mutableListOf<String>()

        override val dataDir: File = File("/tmp/fake-receive")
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
        ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
            if (method != "getnewaddress") return ""
            newAddressCalls++
            val address = "SaddrReceive$newAddressCalls"
            issued += address
            return address
        }

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
            when (method) {
                "getaddressinfo" -> JSONObject().put("ischange", params.optString(0) in changeAddresses)
                else -> JSONObject()
            }

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray {
            if (method != "listreceivedbyaddress") return JSONArray()
            return JSONArray().also { array ->
                (existingAddresses + issued).forEach { address ->
                    array.put(
                        JSONObject()
                            .put("address", address)
                            .put("label", "Stohn Wallet")
                            .put("amount", 0.0)
                    )
                }
            }
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        node = NodeController.get(context)
        fake = FakeReceiveNode()
        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        activeWalletField = NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
        previousBackend = backendField.get(node) as RuntimeBackend?
        previousWallet = activeWalletField.get(node)
        backendField.set(node, fake)
        activeWalletField.set(node, "stohn-wallet")
    }

    @After
    fun tearDown() {
        backendField.set(node, previousBackend)
        activeWalletField.set(node, previousWallet)
    }

    @Test
    fun `startup creates one address and later opens reuse it`() = runBlocking {
        val startup = node.receiveAddresses()

        assertEquals(
            listOf(NodeController.ReceiveAddressSummary("SaddrReceive1", 0L, current = true)),
            startup
        )
        assertEquals(1, fake.newAddressCalls)

        val reopened = node.receiveAddresses()

        assertEquals("a later open must show the same address", startup, reopened)
        assertEquals("a later open must not create another address", 1, fake.newAddressCalls)
    }

    @Test
    fun `existing wallet imports only receiving addresses and keeps change addresses out`() = runBlocking {
        fake.existingAddresses += listOf("SaddrOldOne", "SaddrOldChange", "SaddrOldTwo")
        fake.changeAddresses += "SaddrOldChange"

        val imported = node.receiveAddresses()

        assertEquals(
            listOf(
                NodeController.ReceiveAddressSummary("SaddrOldOne", 0L, current = false),
                NodeController.ReceiveAddressSummary("SaddrOldTwo", 0L, current = true)
            ),
            imported
        )
        assertEquals("an existing receiving wallet must not create a new address", 0, fake.newAddressCalls)
        assertFalse(
            "internal change addresses must stay out of the list",
            imported.any { it.address == "SaddrOldChange" }
        )
    }

    @Test
    fun `existing addresses import without change addresses and regenerate adds one new address`() = runBlocking {
        fake.existingAddresses += listOf("SaddrOldReceive", "SaddrOldChange")
        fake.changeAddresses += "SaddrOldChange"

        val firstOpen = node.receiveAddresses()

        assertEquals(
            listOf(NodeController.ReceiveAddressSummary("SaddrOldReceive", 0L, current = true)),
            firstOpen
        )
        assertEquals("an existing receiving address must not create a new one", 0, fake.newAddressCalls)

        val reopened = node.receiveAddresses()

        assertEquals("reopen keeps the imported current address", firstOpen, reopened)
        assertEquals("reopen must not create another address", 0, fake.newAddressCalls)

        val regenerated = node.receiveAddresses(regenerate = true)

        assertEquals(
            listOf(
                NodeController.ReceiveAddressSummary("SaddrOldReceive", 0L, current = false),
                NodeController.ReceiveAddressSummary("SaddrReceive1", 0L, current = true)
            ),
            regenerated
        )
        assertEquals("regenerate creates exactly one new address", 1, fake.newAddressCalls)
        assertFalse(
            "internal change addresses must stay out of the list",
            regenerated.any { it.address == "SaddrOldChange" }
        )

        val reopenedAfter = node.receiveAddresses()

        assertEquals("later opens keep the regenerated list", regenerated, reopenedAfter)
        assertEquals("later opens do not create another address", 1, fake.newAddressCalls)
    }

    @Test
    fun `regenerate creates one new address and keeps every old address`() = runBlocking {
        node.receiveAddresses()
        node.receiveAddresses()

        val regenerated = node.receiveAddresses(regenerate = true)

        assertEquals(
            listOf(
                NodeController.ReceiveAddressSummary("SaddrReceive1", 0L, current = false),
                NodeController.ReceiveAddressSummary("SaddrReceive2", 0L, current = true)
            ),
            regenerated
        )
        assertEquals(2, fake.newAddressCalls)

        val reopened = node.receiveAddresses()

        assertEquals("later opens keep the regenerated list", regenerated, reopened)
        assertEquals("later opens do not create another address", 2, fake.newAddressCalls)
    }
}
