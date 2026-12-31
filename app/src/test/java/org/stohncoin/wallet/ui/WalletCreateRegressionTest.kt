package org.stohncoin.wallet.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Create wallet on the Wallets screen must open setup at the name step for a new wallet, create
 * that wallet, make it active, show it in the wallet list, and reach the backup step ready.
 * It must not reuse the already active wallet's name and jump straight to backup.
 */
@RunWith(RobolectricTestRunner::class)
class WalletCreateRegressionTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var backend: WalletBackend
    private lateinit var prefs: SharedPreferences

    private lateinit var backendField: java.lang.reflect.Field
    private lateinit var activeWalletField: java.lang.reflect.Field
    private lateinit var activeFlowField: java.lang.reflect.Field
    private lateinit var activeNetworkField: java.lang.reflect.Field
    private lateinit var networkFlowField: java.lang.reflect.Field
    private lateinit var stateFlowField: java.lang.reflect.Field
    private lateinit var rootBlockedField: java.lang.reflect.Field
    private lateinit var userStoppedField: java.lang.reflect.Field

    private var previousBackend: RuntimeBackend? = null
    private var previousActiveWallet: String? = null
    private var previousActiveFlow: String? = null
    private var previousActiveNetwork: RuntimeBackend.Network = RuntimeBackend.Network.MAINNET
    private var previousNetworkFlow: RuntimeBackend.Network = RuntimeBackend.Network.MAINNET
    private var previousState: NodeController.State = NodeController.State()
    private var previousRootBlocked = false
    private var previousUserStopped = false
    private var previousSavedWallet: String? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        node = NodeController.get(context)

        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        activeWalletField = NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
        activeFlowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        activeNetworkField = NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
        networkFlowField = NodeController::class.java.getDeclaredField("_activeNetwork").apply { isAccessible = true }
        stateFlowField = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        rootBlockedField = NodeController::class.java.getDeclaredField("rootBlocked").apply { isAccessible = true }
        userStoppedField = NodeController::class.java.getDeclaredField("userStopped").apply { isAccessible = true }
        prefs = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }.get(node) as SharedPreferences

        previousBackend = backendField.get(node) as RuntimeBackend?
        previousActiveWallet = activeWalletField.get(node) as String?
        @Suppress("UNCHECKED_CAST")
        val activeFlow = activeFlowField.get(node) as MutableStateFlow<String?>
        previousActiveFlow = activeFlow.value
        previousActiveNetwork = activeNetworkField.get(node) as RuntimeBackend.Network
        @Suppress("UNCHECKED_CAST")
        val networkFlow = networkFlowField.get(node) as MutableStateFlow<RuntimeBackend.Network>
        previousNetworkFlow = networkFlow.value
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateFlowField.get(node) as MutableStateFlow<NodeController.State>
        previousState = stateFlow.value
        previousRootBlocked = rootBlockedField.getBoolean(node)
        previousUserStopped = userStoppedField.getBoolean(node)
        previousSavedWallet = prefs.getString("active_wallet_name_MAINNET", null)

        backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        backendField.set(node, backend)
        activeNetworkField.set(node, RuntimeBackend.Network.MAINNET)
        networkFlow.value = RuntimeBackend.Network.MAINNET
        activeWalletField.set(node, "stohn-wallet")
        activeFlow.value = "stohn-wallet"
        prefs.edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
        stateFlow.value = NodeController.State(
            status = NodeController.Status.SYNCING,
            blocks = 10,
            headers = 100,
            peers = 1,
            message = "Synchronizing Stohn blockchain…"
        )
        rootBlockedField.setBoolean(node, false)
        // Keep the screen from starting the node service during the test.
        userStoppedField.setBoolean(node, true)
    }

    @After
    fun tearDown() {
        backendField.set(node, previousBackend)
        activeWalletField.set(node, previousActiveWallet)
        @Suppress("UNCHECKED_CAST")
        (activeFlowField.get(node) as MutableStateFlow<String?>).value = previousActiveFlow
        activeNetworkField.set(node, previousActiveNetwork)
        @Suppress("UNCHECKED_CAST")
        (networkFlowField.get(node) as MutableStateFlow<RuntimeBackend.Network>).value = previousNetworkFlow
        @Suppress("UNCHECKED_CAST")
        (stateFlowField.get(node) as MutableStateFlow<NodeController.State>).value = previousState
        rootBlockedField.setBoolean(node, previousRootBlocked)
        userStoppedField.setBoolean(node, previousUserStopped)
        prefs.edit().apply {
            if (previousSavedWallet == null) remove("active_wallet_name_MAINNET")
            else putString("active_wallet_name_MAINNET", previousSavedWallet)
        }.commit()
    }

    private fun openCreateWalletAtNameStep() {
        compose.setContent { StohnWalletScreen(node = node) }

        compose.onNodeWithText("Wallet").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Your wallets").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Create wallet"))
        compose.onNodeWithText("Create wallet").performClick()

        // The name step must be the starting point for a new wallet, not the active wallet's backup.
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Name your wallet").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Name your wallet").assertIsDisplayed()
        compose.onAllNodesWithText("Save a backup").assertCountEquals(0)
    }

    @Test
    fun `Create wallet opens a new wallet at the name step and reaches backup ready`() {
        openCreateWalletAtNameStep()

        compose.onNode(hasSetTextAction() and hasText("Wallet name")).performTextInput("travel")
        compose.onNodeWithText("Continue").performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Save a backup").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Save a backup").assertIsDisplayed()
        compose.onNodeWithText("Continue").performScrollTo().assertIsEnabled()
        compose.onAllNodesWithText("Waiting for your wallet to open…").assertCountEquals(0)

        assertEquals("the typed name must be the wallet created", listOf("travel"), backend.createCalls)
        assertEquals("the new wallet must become active", "travel", node.activeWallet.value)
        assertTrue("the new wallet must be opened for backup", "travel" in backend.walletInfoCalls)
        val wallets = runBlocking { node.wallets() }
        assertTrue(
            "the new wallet must appear as the active loaded wallet: $wallets",
            wallets.any { it.name == "travel" && it.active && it.loaded }
        )
        assertTrue(
            "the existing wallet must stay in the list: $wallets",
            wallets.any { it.name == "stohn-wallet" && !it.active }
        )
        assertFalse(
            "the old wallet must not be listed as active: $wallets",
            wallets.any { it.name == "stohn-wallet" && it.active }
        )
    }

    @Test
    fun `the new wallet appears as active in the Wallet screen list`() {
        openCreateWalletAtNameStep()

        compose.onNode(hasSetTextAction() and hasText("Wallet name")).performTextInput("travel")
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Save a backup").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()

        // Leave setup: Back returns from backup to the name step, then Cancel setup closes it.
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Cancel setup").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Cancel setup").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("travel"))
        compose.onAllNodesWithText("travel").assertCountEquals(1)
        compose.onNodeWithText("travel").assertIsDisplayed()
        compose.onAllNodesWithText("ACTIVE").assertCountEquals(1)
        compose.onNodeWithText("ACTIVE").assertIsDisplayed()
        assertEquals("the new wallet must be created", listOf("travel"), backend.createCalls)
        assertEquals("the new wallet must be active", "travel", node.activeWallet.value)
        assertTrue(
            "the active wallet card must be the new wallet",
            runBlocking { node.wallets() }.any { it.name == "travel" && it.active && it.loaded }
        )
    }

    @Test
    fun `backup step shows a wallet load failure and Retry opens the wallet`() {
        backend.failWalletInfoFor = "travel"
        openCreateWalletAtNameStep()

        compose.onNode(hasSetTextAction() and hasText("Wallet name")).performTextInput("travel")
        compose.onNodeWithText("Continue").performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Could not open your wallet", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Could not open your wallet: Wallet busy")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Retry").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Continue").performScrollTo().assertIsNotEnabled()
        compose.onAllNodesWithText("Waiting for your wallet to open…").assertCountEquals(0)

        backend.failWalletInfoFor = null
        compose.onNodeWithText("Retry").performScrollTo().performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Continue").performScrollTo().assertIsEnabled()
        assertTrue(
            "Retry must ask for the new wallet again",
            backend.walletInfoCalls.count { it == "travel" } >= 2
        )
    }

    private class WalletBackend(
        loaded: List<String>,
        onDisk: List<String>
    ) : RuntimeBackend {
        val loaded = loaded.toMutableList()
        val onDisk = onDisk.toMutableList()
        val createCalls = mutableListOf<String>()
        val walletInfoCalls = mutableListOf<String?>()
        var failWalletInfoFor: String? = null
        override val dataDir: File = File("/tmp/fake-wallet-create-regression")
        override val rpcPort: Int = 10807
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

        override suspend fun rpcCall(
            method: String,
            params: JSONArray,
            walletName: String?,
            readTimeoutMillis: Int
        ): JSONObject = when (method) {
            "listwalletdir" -> JSONObject().put(
                "wallets",
                JSONArray().also { array -> onDisk.forEach { array.put(JSONObject().put("name", it)) } }
            )
            "loadwallet" -> {
                val name = params.optString(0)
                if (name !in onDisk) throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet file not found")
                if (name !in loaded) loaded += name
                JSONObject()
            }
            "createwallet" -> {
                val name = params.optString(0)
                createCalls += name
                if (name in onDisk || name in loaded) {
                    throw org.stohncoin.wallet.runtime.CoreRpcException("Database already exists")
                }
                onDisk += name
                loaded += name
                JSONObject()
            }
            "unloadwallet" -> {
                val name = params.optString(0)
                if (!loaded.remove(name)) throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet not loaded")
                JSONObject()
            }
            "getwalletinfo" -> {
                walletInfoCalls += walletName
                if (walletName == failWalletInfoFor) {
                    throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet busy")
                }
                JSONObject()
                    .put("balance", 0.0)
                    .put("unconfirmed_balance", 0.0)
                    .put("immature_balance", 0.0)
                    .put("txcount", 0)
                    // An encrypted wallet reports this field, which keeps the unencrypted-wallet
                    // dialog out of this flow.
                    .put("unlocked_until", 0L)
            }
            else -> JSONObject()
        }

        override suspend fun rpcArray(
            method: String,
            params: JSONArray,
            walletName: String?
        ): JSONArray = when (method) {
            "listwallets" -> JSONArray().also { array -> loaded.forEach { array.put(it) } }
            else -> JSONArray()
        }
    }
}
