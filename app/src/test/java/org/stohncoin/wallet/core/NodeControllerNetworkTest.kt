package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.SignedRuntimeManifest

@RunWith(RobolectricTestRunner::class)
class NodeControllerNetworkTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        kotlinx.coroutines.runBlocking {
            NodeController.get(context).applyNetwork(RuntimeBackend.Network.MAINNET)
        }
        // The controller is process-wide, so drop any run record a previous test left behind.
        NodeController.get(context).recordRunPeer(RuntimeBackend.Network.MAINNET, null)
    }

    private fun node(): NodeController = NodeController.get(context)

    @Test
    fun applyNetworkPropagatesCancellationFromStop() {
        val node = node()
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake")
            override val rpcPort: Int get() = 0
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() { throw kotlinx.coroutines.CancellationException("cancelled") }
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val stateField = NodeController::class.java.getDeclaredField("_state")
        stateField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        stateFlow.value = NodeController.State(status = NodeController.Status.READY)
        try {
            kotlinx.coroutines.runBlocking {
                node.applyNetwork(RuntimeBackend.Network.TESTNET)
            }
            org.junit.Assert.fail("expected CancellationException to propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // expected: cancellation must not be swallowed as a stop failure
        } finally {
            backendField.set(node, previousBackend)
            stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
        }
    }

    private fun prefs(node: NodeController): android.content.SharedPreferences {
        val field = NodeController::class.java.getDeclaredField("prefs")
        field.isAccessible = true
        return field.get(node) as android.content.SharedPreferences
    }

    private fun activeWalletField(): java.lang.reflect.Field {
        val field = NodeController::class.java.getDeclaredField("activeWalletName")
        field.isAccessible = true
        return field
    }

    @Test
    fun defaultNetworkIsMainnet() {
        assertEquals(RuntimeBackend.Network.MAINNET, NodeController.get(context).network)
    }

    @Test
    fun applyNetworkPersistsTestnetWhileStopped() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.TESTNET)
        }
        assertEquals(RuntimeBackend.Network.TESTNET, node.network)
        val prefs = prefs(node)
        assertEquals("TESTNET", prefs.getString("network", null))
    }

    @Test
    fun applyNetworkPersistsMainnetAfterSwitchBack() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.TESTNET)
            node.applyNetwork(RuntimeBackend.Network.MAINNET)
        }
        assertEquals(RuntimeBackend.Network.MAINNET, node.network)
        val prefs = prefs(node)
        assertEquals("MAINNET", prefs.getString("network", null))
    }

    @Test
    fun applyNetworkIsNoOpForSameNetwork() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.MAINNET)
        }
        assertEquals(RuntimeBackend.Network.MAINNET, node.network)
    }

    @Test
    fun applyNetworkUsesPerNetworkWalletName() {
        val node = node()
        val prefs = prefs(node)
        val activeField = activeWalletField()
        prefs.edit().putString("active_wallet_name_MAINNET", "main-wallet").commit()
        prefs.edit().putString("active_wallet_name_TESTNET", "test-wallet").commit()

        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.TESTNET)
        }
        assertEquals("test-wallet", activeField.get(node))

        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.MAINNET)
        }
        assertEquals("main-wallet", activeField.get(node))
    }

    @Test
    fun applyNetworkClearsWalletNameWhenNetworkHasNone() {
        val node = node()
        val prefs = prefs(node)
        val activeField = activeWalletField()
        prefs.edit().remove("active_wallet_name_TESTNET").commit()

        kotlinx.coroutines.runBlocking {
            node.applyNetwork(RuntimeBackend.Network.TESTNET)
        }
        assertEquals(null, activeField.get(node))
    }

    private fun walletMutex(node: NodeController): kotlinx.coroutines.sync.Mutex =
        NodeController::class.java.getDeclaredField("walletMutex").apply { isAccessible = true }
            .get(node) as kotlinx.coroutines.sync.Mutex

    @Test
    fun applyNetworkWaitsForWalletOperationToFinish() = kotlinx.coroutines.runBlocking {
        val node = node()
        val mutex = walletMutex(node)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            mutex.withLock {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val switch = async(Dispatchers.Default) { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
        delay(200)
        assertFalse("a network switch must wait for the wallet operation", switch.isCompleted)
        assertEquals(RuntimeBackend.Network.MAINNET, node.network())
        release.complete(Unit)
        switch.await()
        holder.join()
        assertEquals(RuntimeBackend.Network.TESTNET, node.network())
    }

    @Test
    fun setPeerWaitsForWalletOperationToFinish() = kotlinx.coroutines.runBlocking {
        val node = node()
        val mutex = walletMutex(node)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            mutex.withLock {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val save = async(Dispatchers.Default) { node.setMainnetPeer("main.example.org") }
        delay(200)
        assertFalse("a peer restart must wait for the wallet operation", save.isCompleted)
        assertNull("the peer must not change while the wallet lock is held", node.mainnetPeer())
        release.complete(Unit)
        save.await()
        holder.join()
        assertEquals("main.example.org", node.mainnetPeer())
    }

    @Test
    fun setTestnetPeerWaitsForWalletOperationToFinish() = kotlinx.coroutines.runBlocking {
        val node = node()
        node.applyNetwork(RuntimeBackend.Network.TESTNET)
        val mutex = walletMutex(node)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            mutex.withLock {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val save = async(Dispatchers.Default) { node.setTestnetPeer("node.example.org:47218") }
        delay(200)
        assertFalse("a testnet peer restart must wait for the wallet operation", save.isCompleted)
        assertNull("the testnet peer must not change while the wallet lock is held", node.testnetPeer())
        release.complete(Unit)
        save.await()
        holder.join()
        assertEquals("node.example.org:47218", node.testnetPeer())
    }

    @Test
    fun testnetPeerPersistsAndClears() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.setTestnetPeer("node.example.org:47218")
        }
        assertEquals("node.example.org:47218", node.testnetPeer())
        kotlinx.coroutines.runBlocking {
            node.setTestnetPeer("")
        }
        assertEquals(null, node.testnetPeer())
    }

    @Test
    fun mainnetPeerPersistsAndClears() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.setMainnetPeer("main.example.org")
        }
        assertEquals("main.example.org", node.mainnetPeer())
        kotlinx.coroutines.runBlocking {
            node.setMainnetPeer(null)
        }
        assertEquals(null, node.mainnetPeer())
    }

    @Test
    fun clearingTheMainnetPeerFallsBackToTheFixedPeers() {
        val node = node()
        kotlinx.coroutines.runBlocking {
            node.setMainnetPeer("main.example.org")
        }
        assertEquals("main.example.org", node.peer())

        kotlinx.coroutines.runBlocking {
            node.setMainnetPeer("")
        }

        assertNull("a blank field must clear the custom peer", node.peer())
        val args = RuntimeBackend.networkArguments(RuntimeBackend.Network.MAINNET, node.peer())
        assertTrue(
            "both fixed peers must be dialled again after the custom peer is cleared: $args",
            RuntimeBackend.FIXED_MAINNET_PEERS.all { "-addnode=$it" in args }
        )
        assertTrue(
            "the cleared custom peer must not stay in the launch arguments: $args",
            args.none { it.contains("main.example.org") }
        )
    }

    @Test
    fun theAutomaticProbeTestsOnlyTheFirstSavedPeer() {
        val node = node()
        // The background probe must not cost one connect timeout per entry; the button tests all.
        assertEquals("1.2.3.4", node.firstPeerForProbe("1.2.3.4, 5.6.7.8"))
        assertEquals("node.example.org", node.firstPeerForProbe("node.example.org"))
        // A value that no longer validates is still probed as typed, so the report can explain it.
        assertEquals("node_bad.example:47218", node.firstPeerForProbe("node_bad.example:47218"))
        assertNull(node.firstPeerForProbe("  "))
        assertNull(node.firstPeerForProbe(null))
    }

    @Test
    fun restoreWalletNeverReplacesASavedWalletThatFailsToOpen() {
        val node = node()
        val prefs = prefs(node)
        val activeField = activeWalletField()
        prefs.edit().putString("active_wallet_name_MAINNET", "missing-wallet").commit()
        activeField.set(node, "missing-wallet")
        var created = false

        val dataDir = File(context.cacheDir, "missing-wallet-test").apply { mkdirs() }
        val backend = object : RuntimeBackend {
            override val dataDir: File = dataDir
            override val rpcPort: Int = 0
            override fun corePath(file: File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override suspend fun rpcCall(
                method: String,
                params: JSONArray,
                walletName: String?,
                readTimeoutMillis: Int
            ): JSONObject = when (method) {
                "loadwallet" -> error("wallet not found")
                "listwalletdir" -> JSONObject().put("wallets", JSONArray())
                "createwallet" -> { created = true; JSONObject() }
                else -> JSONObject()
            }
            override suspend fun rpcArray(
                method: String,
                params: JSONArray,
                walletName: String?
            ): JSONArray = when (method) {
                "listwallets" -> JSONArray()
                else -> JSONArray()
            }
            override fun runWalletTool(
                workspace: File,
                walletName: String,
                command: String,
                dumpFile: File?,
                walletFormat: String?,
            network: RuntimeBackend.Network?
            ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
        }

        val failure = runCatching {
            kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }
        }.exceptionOrNull()

        assertTrue("a failed load must stop instead of replacing the wallet", failure is IllegalStateException)
        assertFalse("a new wallet must never be created while a saved wallet exists", created)
        assertEquals("missing-wallet", activeField.get(node))
        assertEquals("missing-wallet", prefs.getString("active_wallet_name_MAINNET", null))
    }

    @Test
    fun restoreWalletReusesAnExistingWalletBeforeCreatingOne() {
        val node = node()
        val activeField = activeWalletField()
        activeField.set(node, null)
        prefs(node).edit().remove("active_wallet_name_MAINNET").commit()
        var loaded: String? = null
        var created = false

        val backend = object : RuntimeBackend {
            override val dataDir: File = File(context.cacheDir, "existing-wallet-test").apply { mkdirs() }
            override val rpcPort: Int = 0
            override fun corePath(file: File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override suspend fun rpcCall(
                method: String,
                params: JSONArray,
                walletName: String?,
                readTimeoutMillis: Int
            ): JSONObject = when (method) {
                "loadwallet" -> { loaded = params.optString(0); JSONObject() }
                "createwallet" -> { created = true; JSONObject() }
                "listwalletdir" -> JSONObject().put(
                    "wallets",
                    JSONArray()
                        .put(JSONObject().put("name", "other-wallet"))
                        .put(JSONObject().put("name", "stohn-wallet"))
                )
                else -> JSONObject()
            }
            override suspend fun rpcArray(
                method: String,
                params: JSONArray,
                walletName: String?
            ): JSONArray = when (method) {
                "listwallets" -> JSONArray()
                else -> JSONArray()
            }
            override fun runWalletTool(
                workspace: File,
                walletName: String,
                command: String,
                dumpFile: File?,
                walletFormat: String?,
            network: RuntimeBackend.Network?
            ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
        }

        kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

        assertEquals("stohn-wallet", loaded)
        assertFalse("an existing wallet must be reused, not replaced", created)
        assertEquals("stohn-wallet", activeField.get(node))
    }

    @Test
    fun aFreshNetworkOpensFirstWalletSetup() {
        // Rebuild the controller for this test's data directory after the shared prefs reset.
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val node = node()
        val prefs = prefs(node)
        val activeField = activeWalletField()
        val dataDir = RuntimeBackend.dataDirectory(context)
        dataDir.deleteRecursively()
        val previousMain = prefs.getString("active_wallet_name_MAINNET", null)
        val previousTest = prefs.getString("active_wallet_name_TESTNET", null)
        val previousActive = activeField.get(node)
        try {
            prefs.edit()
                .remove("active_wallet_name_MAINNET")
                .remove("active_wallet_name_TESTNET")
                .commit()
            activeField.set(node, null)
            assertTrue("a fresh mainnet must open first-wallet setup", node.needsFirstWalletName())

            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
            assertTrue("a fresh testnet must open first-wallet setup", node.needsFirstWalletName())
        } finally {
            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.MAINNET) }
            dataDir.deleteRecursively()
            activeField.set(node, previousActive)
            prefs.edit().apply {
                if (previousMain == null) remove("active_wallet_name_MAINNET") else putString("active_wallet_name_MAINNET", previousMain)
                if (previousTest == null) remove("active_wallet_name_TESTNET") else putString("active_wallet_name_TESTNET", previousTest)
            }.commit()
        }
    }

    @Test
    fun anExistingWalletOnDiskSkipsFirstWalletSetup() {
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val node = node()
        val prefs = prefs(node)
        val activeField = activeWalletField()
        val dataDir = RuntimeBackend.dataDirectory(context)
        dataDir.deleteRecursively()
        val previousMain = prefs.getString("active_wallet_name_MAINNET", null)
        val previousTest = prefs.getString("active_wallet_name_TESTNET", null)
        val previousActive = activeField.get(node)
        try {
            prefs.edit()
                .remove("active_wallet_name_MAINNET")
                .remove("active_wallet_name_TESTNET")
                .commit()
            activeField.set(node, null)

            val mainWallet = File(dataDir, "wallets/stohn-wallet/wallet.dat")
            mainWallet.parentFile?.mkdirs()
            mainWallet.writeText("wallet")
            assertFalse(
                "a wallet on disk must not be treated as a new first wallet",
                node.needsFirstWalletName()
            )

            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
            val testWallet = File(dataDir, "testnet3/wallets/testnet-wallet/wallet.dat")
            testWallet.parentFile?.mkdirs()
            testWallet.writeText("wallet")
            assertFalse(
                "a testnet wallet on disk must be reused instead of first-wallet setup",
                node.needsFirstWalletName()
            )
        } finally {
            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.MAINNET) }
            dataDir.deleteRecursively()
            activeField.set(node, previousActive)
            prefs.edit().apply {
                if (previousMain == null) remove("active_wallet_name_MAINNET") else putString("active_wallet_name_MAINNET", previousMain)
                if (previousTest == null) remove("active_wallet_name_TESTNET") else putString("active_wallet_name_TESTNET", previousTest)
            }.commit()
        }
    }

    @Test
    fun firstWalletNameDoesNotLeakBetweenNetworks() {
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val prefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        prefs.edit()
            .remove("active_wallet_name_MAINNET")
            .remove("active_wallet_name_TESTNET")
            .commit()
        try {
            val node = node()
            node.setFirstWalletName("main-first")
            assertEquals(
                "main-first",
                prefs.getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null)
            )
            assertNull(prefs.getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.TESTNET), null))

            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
            val testnetBackend = WalletBackend(loaded = emptyList(), onDisk = emptyList())
            kotlinx.coroutines.runBlocking { node.restoreWallet(testnetBackend) }
            assertEquals(
                "testnet must use the default name, not the mainnet first-wallet name",
                listOf("stohn-wallet"),
                testnetBackend.createCalls
            )
            assertEquals(
                "testnet creation must not clear the mainnet name",
                "main-first",
                prefs.getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null)
            )

            node.setFirstWalletName("test-first")
            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.MAINNET) }
            val mainBackend = WalletBackend(loaded = emptyList(), onDisk = emptyList())
            kotlinx.coroutines.runBlocking { node.restoreWallet(mainBackend) }
            assertEquals(
                "mainnet must keep its own first-wallet name",
                listOf("main-first"),
                mainBackend.createCalls
            )
            assertEquals(
                "mainnet creation must not clear the testnet name",
                "test-first",
                prefs.getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.TESTNET), null)
            )
        } finally {
            prefs.edit().clear().commit()
            NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    @Test
    fun switchingToAFreshNetworkStopsBeforeCreatingTheDefaultWallet() {
        val dataDir = RuntimeBackend.dataDirectory(context)
        dataDir.deleteRecursively()
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val prefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putString("active_wallet_name_MAINNET", "stohn-wallet")
            .commit()
        val node = node()
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val stateField = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>
        val previousBackend = backendField.get(node)
        val previousState = stateFlow.value
        try {
            backendField.set(node, backend)
            stateFlow.value = NodeController.State(status = NodeController.Status.SYNCING, message = "Synchronizing")

            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }

            assertTrue(
                "switching to a fresh network must not create the default wallet",
                backend.createCalls.isEmpty()
            )
            assertEquals(NodeController.Status.STOPPED, stateFlow.value.status)
            assertEquals("Set up your wallet", stateFlow.value.message)
            assertNull(node.activeWallet.value)
            assertNull(prefs.getString("active_wallet_name_TESTNET", null))
            assertNull(prefs.getString("first_wallet_name_TESTNET", null))
        } finally {
            backendField.set(node, previousBackend)
            stateFlow.value = previousState
            dataDir.deleteRecursively()
            prefs.edit().clear().commit()
            NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    @Test
    fun restoreWalletClearsStoredFirstNameWhenTheSavedWalletIsReused() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            node.setFirstWalletName("stale-name")
            assertEquals(
                "stale-name",
                prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null)
            )
            kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

            assertEquals("stohn-wallet", activeWalletField().get(node))
            assertNull(prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null))
            assertNull(prefs(node).getString(NodeController.KEY_FIRST_WALLET_NAME, null))
        }
    }

    @Test
    fun restoreWalletClearsStoredFirstNameWhenALoadedWalletIsReused() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        withWalletBackend(backend, active = null) { node ->
            node.setFirstWalletName("stale-name")
            assertEquals(
                "stale-name",
                prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null)
            )
            kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

            assertEquals("stohn-wallet", activeWalletField().get(node))
            assertNull(prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null))
            assertNull(prefs(node).getString(NodeController.KEY_FIRST_WALLET_NAME, null))
        }
    }

    @Test
    fun restoreWalletClearsStoredFirstNameWhenAnOnDiskWalletIsReused() {
        val backend = WalletBackend(loaded = emptyList(), onDisk = listOf("saved-on-disk"))
        withWalletBackend(backend, active = null) { node ->
            node.setFirstWalletName("stale-name")
            assertEquals(
                "stale-name",
                prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null)
            )
            kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

            assertEquals(listOf("saved-on-disk"), backend.loadCalls)
            assertEquals("saved-on-disk", activeWalletField().get(node))
            assertNull(prefs(node).getString(NodeController.firstWalletNameKey(RuntimeBackend.Network.MAINNET), null))
            assertNull(prefs(node).getString(NodeController.KEY_FIRST_WALLET_NAME, null))
        }
    }

    @Test
    fun aRunThatDroppedTheSavedPeerIsReportedWithWhatCoreStartedWithout() {
        val node = node()
        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
        // Written by an older build, when an underscore in a host still passed validation.
        prefs(node).edit().putString("testnet_peer", "node_bad.example:47218").commit()

        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node_bad.example:47218")

        assertEquals("node_bad.example:47218", node.skippedPeer())
    }

    @Test
    fun theStoredPeerChangingUnderARunDoesNotRewriteWhatThatRunSkipped() {
        val node = node()
        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node_bad.example:47218")
        // Saving a new value does not restart a stopped node, so the run on screen is still the one
        // that started without the old value; re-reading the config would claim a skip never made.
        prefs(node).edit().putString("testnet_peer", "node.example.org").commit()

        assertEquals("node_bad.example:47218", node.skippedPeer())
    }

    @Test
    fun aRunThatDialedTheSavedPeerSkippedNothing() {
        val node = node()
        node.recordRunPeer(RuntimeBackend.Network.MAINNET, "node.example.org")

        assertNull(node.skippedPeer())
    }

    @Test
    fun noSavedPeerMeansTheRunSkippedNothing() {
        node().recordRunPeer(RuntimeBackend.Network.MAINNET, null)

        assertNull(node().skippedPeer())
    }

    @Test
    fun stoppingTheNodeForgetsWhatTheRunSkipped() {
        val node = node()
        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node_bad.example:47218")
        assertEquals("node_bad.example:47218", node.skippedPeer())

        node.stopCoreFromService()

        assertNull(node.skippedPeer())
    }

    @Test
    fun replacingThePeerRecordsTheNextRunInsteadOfKeepingTheOldSkip() {
        val node = node()
        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node_bad.example:47218")
        assertEquals("node_bad.example:47218", node.skippedPeer())

        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node.example.org")
        assertNull("a run dialling the new, valid peer skipped nothing", node.skippedPeer())

        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "other_bad.example:47218")
        assertEquals("other_bad.example:47218", node.skippedPeer())
    }

    @Test
    fun pinnedPeersFollowTheSelectedNetwork() {
        // The screen names what a release pinned for the chain in use; carrying the other chain's
        // addresses over would describe peers Core is not dialling.
        val pins = SignedRuntimeManifest.builtin().copy(
            mainnetPeers = listOf("198.51.100.7"),
            testnetPeers = listOf("node.example.org:47218")
        )
        val node = node()

        assertEquals(listOf("198.51.100.7"), node.pinnedPeers { pins })

        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }

        assertEquals(listOf("node.example.org:47218"), node.pinnedPeers { pins })
    }

    @Test
    fun aRunReportsTheManifestPeersItWasStartedWith() {
        // A refresh can stage a new document while Core keeps running, so the screen names the list
        // this run was launched with rather than whatever the manifest says by the time it renders.
        val node = node()
        val current = SignedRuntimeManifest.builtin().copy(mainnetPeers = listOf("203.0.113.9"))

        node.recordRunPinnedPeers(RuntimeBackend.Network.MAINNET, listOf("198.51.100.7"))

        assertEquals(listOf("198.51.100.7"), node.pinnedPeers { current })
    }

    @Test
    fun aRecordFromAnotherNetworkNeverDescribesThisRun() {
        val node = node()
        val pins = SignedRuntimeManifest.builtin().copy(testnetPeers = listOf("node.example.org:47218"))

        node.recordRunPinnedPeers(RuntimeBackend.Network.MAINNET, listOf("198.51.100.7"))
        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }

        assertEquals(listOf("node.example.org:47218"), node.pinnedPeers { pins })
    }

    @Test
    fun aStoppedRunHandsTheScreenBackToTheManifest() {
        // The record belongs to the run that made it: a stopped node is not dialling anything, and
        // leaving the list up would read as news about a bootstrap that does not exist.
        val node = node()
        val current = SignedRuntimeManifest.builtin().copy(mainnetPeers = listOf("203.0.113.9"))

        node.recordRunPinnedPeers(RuntimeBackend.Network.MAINNET, listOf("198.51.100.7"))
        node.stopCoreFromService()

        assertEquals(listOf("203.0.113.9"), node.pinnedPeers { current })
    }

    @Test
    fun anUnreadableStagedManifestLeavesTheScreenWithNoPins() {
        // A staged document that does not verify is fatal where a start resolves it; the screen
        // must still render, so the list is simply empty rather than taking the screen down.
        val node = node()

        assertEquals(emptyList<String>(), node.pinnedPeers { error("invalid staged manifest") })
    }

    @Test
    fun startRecordsTheResolvedManifestPeersAndHandsTheSameListToTheBackend() {
        // Nothing here calls recordRunPinnedPeers: the list has to come from the start path's own
        // resolution, be recorded for the screen, and reach the backend boundary unchanged.
        val node = node()
        val expected = listOf("198.51.100.7", "node.example.org:37218")
        val pins = SignedRuntimeManifest.builtin().copy(mainnetPeers = expected)
        val handed = java.util.concurrent.atomic.AtomicReference<List<String>>()
        val recorded = java.util.concurrent.atomic.AtomicReference<List<String>>()
        val created = java.util.concurrent.CountDownLatch(1)

        node.startCoreFromService(
            install = {},
            resolvePins = { pins },
            createBackend = { _, _, _, _, peers ->
                handed.set(peers)
                recorded.set(node.pinnedPeers())
                created.countDown()
                error("stop once the wiring is observed")
            }
        )

        assertTrue(
            "the backend was never created",
            created.await(5, java.util.concurrent.TimeUnit.SECONDS)
        )
        assertEquals(expected, handed.get())
        assertEquals(expected, recorded.get())
    }

    @Test
    fun pinnedPeersResolveOnceAndAreReusedUntilTheNetworkChanges() {
        // The screen reads this on every recomposition. It must not re-verify the signed document
        // each time: the per-network cache is what keeps a frame from becoming a signature check.
        val node = node()
        node.stopCoreFromService() // drop any run record: this test exercises the document path
        node.invalidatePinnedPeersCache()
        val pins = SignedRuntimeManifest.builtin().copy(
            mainnetPeers = listOf("198.51.100.7"),
            testnetPeers = listOf("node.example.org:47218")
        )
        var resolutions = 0
        val previous = node.documentPins
        node.documentPins = {
            resolutions++
            pins
        }
        try {
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals("repeated reads must resolve the document once", 1, resolutions)

            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.TESTNET) }
            assertEquals(listOf("node.example.org:47218"), node.pinnedPeers())
            assertEquals(listOf("node.example.org:47218"), node.pinnedPeers())
            assertEquals("a network change resolves once for the new network", 2, resolutions)
        } finally {
            node.documentPins = previous
            kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.MAINNET) }
            node.stopCoreFromService()
        }
    }

    @Test
    fun stoppingARunDropsTheCachedPinsSoTheRowShowsWhatTheNextStartWouldDial() {
        // A document staged while Core keeps running belongs to the next start. Once the run ends,
        // the row must read that document, not the peers cached before the run began.
        val node = node()
        node.stopCoreFromService()
        node.invalidatePinnedPeersCache()
        val old = SignedRuntimeManifest.builtin().copy(mainnetPeers = listOf("198.51.100.7"))
        val newer = SignedRuntimeManifest.builtin().copy(version = 4, mainnetPeers = listOf("203.0.113.9"))
        var current = old
        var resolutions = 0
        val previous = node.documentPins
        node.documentPins = {
            resolutions++
            current
        }
        try {
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals(1, resolutions)

            // Staged mid-run: the cached row still names the peers this run was started with.
            current = newer
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals(1, resolutions)

            // The run ends, so the next start would resolve the newer document; the row must too.
            node.stopCoreFromService()
            assertEquals(listOf("203.0.113.9"), node.pinnedPeers())
            assertEquals("the cached peers must be re-resolved after the run ends", 2, resolutions)
        } finally {
            node.documentPins = previous
            node.stopCoreFromService()
            node.invalidatePinnedPeersCache()
        }
    }

    @Test
    fun invalidatingTheCacheResolvesTheStagedDocumentWithoutWaitingForTheRunToEnd() {
        // The refresh path (MainActivity, after a signed document lands) only calls
        // invalidatePinnedPeersCache(), with no run record and no stop behind it. If the drop is
        // ever lost, the row keeps naming the peers of the superseded document until something
        // else clears the cache, which is exactly the silent regression this covers.
        val node = node()
        node.stopCoreFromService() // this test exercises the document path, not a run's record
        node.invalidatePinnedPeersCache()
        val old = SignedRuntimeManifest.builtin().copy(mainnetPeers = listOf("198.51.100.7"))
        val staged = SignedRuntimeManifest.builtin().copy(version = 4, mainnetPeers = listOf("203.0.113.9"))
        var current = old
        var resolutions = 0
        val previous = node.documentPins
        node.documentPins = {
            resolutions++
            current
        }
        try {
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals(1, resolutions)

            // Cached, so the row cannot see the staged document on its own.
            current = staged
            assertEquals(listOf("198.51.100.7"), node.pinnedPeers())
            assertEquals(1, resolutions)

            // The refresh drops the cache; the very next read must resolve the staged document.
            node.invalidatePinnedPeersCache()
            assertEquals(listOf("203.0.113.9"), node.pinnedPeers())
            assertEquals("an invalidation must force a fresh resolution", 2, resolutions)

            // The fresh result is cached again, so the refresh does not turn every frame into a
            // signature check.
            assertEquals(listOf("203.0.113.9"), node.pinnedPeers())
            assertEquals(2, resolutions)
        } finally {
            node.documentPins = previous
            node.invalidatePinnedPeersCache()
        }
    }

    @Test
    fun anAmbiguousBroadcastIsNotRetried() {
        // Core can accept sendrawtransaction and lose the reply. A retry would then create a second
        // payment, so the controller has to stop after one broadcast and report the failure; the
        // caller reconciles before another send. A timeout is not proof the first payment failed.
        val node = node()
        val unlocked = mutableListOf<String>()
        var broadcasts = 0
        val listed = JSONArray()
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send")
            override val rpcPort: Int get() = 10800
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) = Unit
            override suspend fun rpcPassphraseVoid(
                method: String,
                passphrases: List<CharArray>,
                trailing: List<Any?>,
                walletName: String?
            ) {
                if (method == "walletpassphrase") unlocked += passphrases[0].concatToString()
            }
            override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
                when (method) {
                    "getwalletinfo" -> JSONObject().put("balance", 0.0).put("unlocked_until", 1L)
                    "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                    "finalizepsbt" -> JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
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
                // A dropped socket, not a refusal: Core may have broadcast the payment.
                throw java.io.IOException("connection reset after Core broadcast the payment")
            }
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = listed
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        val passkey = "hunter2".toCharArray()
        try {
            val estimate = org.stohncoin.wallet.wallet.WalletRpc.FeeEstimate(
                feeSatoshis = 1_000L,
                totalSatoshis = 11_000L,
                recipientSatoshis = 10_000L,
                fundedPsbt = "psbt-quoted",
                address = "SRecipientAddressForTests0000000000000000"
            )
            val outcome = runCatching {
                kotlinx.coroutines.runBlocking { node.send(estimate, passkey) }
            }
            assertTrue("the ambiguous failure must reach the caller", outcome.isFailure)
            assertEquals("one broadcast only", 1, broadcasts)
            assertEquals(listOf("hunter2"), unlocked)
            assertTrue(
                "the caller's passkey must be wiped once the send is over",
                passkey.all { it == '\u0000' }
            )

            // The payment may exist, so it is on disk as pending from the moment the error leaves.
            val recorded = node.pendingSendIntents().single()
            assertEquals("SRecipientAddressForTests0000000000000000", recorded.recipient)
            assertEquals(10_000L, recorded.recipientSatoshis)

            // A second payment must not leave the app while the first one is unresolved.
            val refusedKey = "hunter2".toCharArray()
            val second = runCatching {
                kotlinx.coroutines.runBlocking { node.send(estimate, refusedKey) }
            }
            assertTrue("a second send must be refused", second.isFailure)
            assertTrue("a refused send must wipe the caller's passkey", refusedKey.all { it == '\u0000' })
            assertTrue(
                "the refusal names the unresolved payment, not a plain failure",
                second.exceptionOrNull() is PendingSendUnresolvedException
            )
            assertEquals("no second broadcast", 1, broadcasts)

            // Once the wallet reports that payment, the record goes away and nothing is retried.
            listed.put(
                JSONObject()
                    // The record names the exact transaction, so only that txid settles it.
                    .put("txid", recorded.txid)
                    .put("category", "send")
                    .put("amount", -0.0001)
                    .put("address", recorded.recipient)
                    .put("confirmations", 0)
                    .put("timereceived", recorded.createdAtMillis / 1_000L)
            )
            assertTrue(
                "a payment the wallet reports must stop being pending",
                kotlinx.coroutines.runBlocking { node.pendingSends() }.isEmpty()
            )
            assertTrue("the record must be cleared, not only hidden", node.pendingSendIntents().isEmpty())
        } finally {
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun aRefusedBroadcastLeavesNoPendingRecord() {
        // A refusal Core spelled out means nothing was sent, so the next send must not be blocked.
        val node = node()
        var broadcasts = 0
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send-refused")
            override val rpcPort: Int get() = 10801
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            // The unlock and lock calls go through here; without this the fake would dial a real node.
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
                    "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                    "finalizepsbt" -> JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
                    else -> JSONObject()
                }
            override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
                if (method != "sendrawtransaction") return ""
                broadcasts++
                throw org.stohncoin.wallet.runtime.CoreRpcException("txn-mempool-conflict")
            }
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = JSONArray()
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        try {
            val estimate = org.stohncoin.wallet.wallet.WalletRpc.FeeEstimate(
                feeSatoshis = 1_000L,
                totalSatoshis = 11_000L,
                recipientSatoshis = 10_000L,
                fundedPsbt = "psbt-quoted",
                address = "SRecipientAddressForTests0000000000000000"
            )
            val outcome = runCatching {
                kotlinx.coroutines.runBlocking { node.send(estimate, "hunter2".toCharArray()) }
            }
            assertTrue("the refusal must reach the caller", outcome.isFailure)
            assertTrue("the record must be gone, not left blocking", node.pendingSendIntents().isEmpty())

            // Nothing is pending, so another attempt reaches Core instead of being refused here.
            runCatching { kotlinx.coroutines.runBlocking { node.send(estimate, "hunter2".toCharArray()) } }
            assertEquals("the next send must not be blocked", 2, broadcasts)
        } finally {
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun aFailedWalletLoadAfterARestoreIsReportedNotThrown() {
        // The wallet file is installed before loadwallet runs, so a load failure must come back as
        // a finished restore with the wallet not open. Throwing would read as "Restore failed"
        // while the destination exists, and every retry would then be refused.
        val node = node()
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-restore-load")
            override val rpcPort: Int get() = 10805
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject {
                if (method == "loadwallet") throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet file corrupt")
                return JSONObject()
            }
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        val prefs = prefs(node)
        val activeField = activeWalletField()
        val previousActive = activeField.get(node)
        prefs.edit().putString("active_wallet_name_MAINNET", "previous-wallet").commit()
        activeField.set(node, "previous-wallet")
        try {
            val loaded = kotlinx.coroutines.runBlocking { node.loadRestoredWallet("restored-wallet") }

            assertTrue("a failed load must be reported, not thrown", !loaded)
            assertEquals(
                "the previous active wallet must stay saved",
                "previous-wallet",
                prefs.getString("active_wallet_name_MAINNET", null)
            )
            assertEquals("the previous active wallet must stay active", "previous-wallet", activeField.get(node))
        } finally {
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
        }
    }

    @Test
    fun aBroadcastCoreAlreadyHoldsIsSettledAndNotRecordedAsPending() {
        // "already in mempool" and "already in block chain" mean the payment exists. Reading them as
        // a failure would tell the user a payment that is on the network never left.
        val node = node()
        for (refusal in listOf("txn-already-in-mempool", "Transaction already in block chain")) {
            val fakeBackend = object : RuntimeBackend {
                override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send-known")
                override val rpcPort: Int get() = 10804
                override fun corePath(file: java.io.File): String = file.absolutePath
                override suspend fun start() = Unit
                override suspend fun stop() = Unit
                override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                    RuntimeBackend.ToolResult(0, "", "")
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
                        "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                        "finalizepsbt" -> JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
                        else -> JSONObject()
                    }
                override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
                    if (method != "sendrawtransaction") return ""
                    throw org.stohncoin.wallet.runtime.CoreRpcException(refusal)
                }
                override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = JSONArray()
            }
            val backendField = NodeController::class.java.getDeclaredField("backend")
            backendField.isAccessible = true
            val previousBackend = backendField.get(node)
            backendField.set(node, fakeBackend)
            try {
                val estimate = org.stohncoin.wallet.wallet.WalletRpc.FeeEstimate(
                    feeSatoshis = 1_000L,
                    totalSatoshis = 11_000L,
                    recipientSatoshis = 10_000L,
                    fundedPsbt = "psbt-quoted",
                    address = "SRecipientAddressForTests0000000000000000"
                )
                val outcome = runCatching {
                    kotlinx.coroutines.runBlocking { node.send(estimate, "hunter2".toCharArray()) }
                }

                assertTrue(
                    "'$refusal' must not read as a plain failure",
                    outcome.exceptionOrNull() is org.stohncoin.wallet.wallet.PaymentAlreadyKnownException
                )
                assertTrue(
                    "a payment Core already holds must not be left pending",
                    node.pendingSendIntents().isEmpty()
                )
            } finally {
                backendField.set(node, previousBackend)
            }
        }
    }

    @Test
    fun resolvingOnePendingSendLeavesTheOthersAndNeedsAnAnsweredCheck() {
        // A record that the wallet never lists must be resolvable, but only after the wallet itself
        // answers once more, and only the record the user confirmed: a check that fails, or a
        // resolve of one payment, must never hide another payment that may exist.
        val node = node()
        var walletAnswers = true
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send-resolve")
            override val rpcPort: Int get() = 10802
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) = Unit
            override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
                when (method) {
                    "walletprocesspsbt" -> JSONObject().put("psbt", "psbt-signed")
                    "finalizepsbt" -> JSONObject().put("hex", "01000000" + "01" + "00".repeat(32) + "00000000" + "00" + "ffffffff" + "01" + "0000000000000000" + "00" + "00000000").put("complete", true)
                    else -> JSONObject()
                }
            override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String {
                if (method != "sendrawtransaction") return ""
                // A lost reply: Core may have broadcast the payment, so it is recorded as pending.
                throw java.io.IOException("connection reset after Core broadcast the payment")
            }
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray {
                if (!walletAnswers) throw java.io.IOException("node busy")
                return JSONArray()
            }
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        // Write through the controller's own store: a second preferences instance can be stale.
        val storeField = NodeController::class.java.getDeclaredField("pendingSendStore")
        storeField.isAccessible = true
        val store = storeField.get(node) as PendingSendStore
        val now = System.currentTimeMillis()
        val first = PendingSend("SFirstAddressForTests00000000000000000", 10_000L, 1_000L, now)
        val second = PendingSend("SSecondAddressForTests0000000000000000", 20_000L, 1_000L, now)
        store.record(first)
        store.record(second)
        try {
            // A check the wallet does not answer resolves nothing, and both records stay.
            walletAnswers = false
            val kept = kotlinx.coroutines.runBlocking { node.resolvePendingSend(first) }
            assertEquals("a failed check must not resolve the record", listOf(first, second), kept)
            assertEquals(listOf(first, second), node.pendingSendIntents())

            // A check it answers drops the one the user confirmed, and leaves the other alone.
            walletAnswers = true
            val remaining = kotlinx.coroutines.runBlocking { node.resolvePendingSend(first) }
            assertEquals("only the confirmed record may go", listOf(second), remaining)
            assertEquals(listOf(second), node.pendingSendIntents())
        } finally {
            // The controller keeps one store per process, so a record left here would be seen by
            // the next test.
            store.clear()
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun resolvingOnePendingSendDropsOnlyThatOneWhenTwinsAreIdentical() {
        // Two records that share every field are distinct payments in the user's eyes only by
        // position; resolving one must not forget the other, the way the settled-intent removal
        // keeps a twin it did not name.
        val node = node()
        val now = System.currentTimeMillis()
        val storeField = NodeController::class.java.getDeclaredField("pendingSendStore")
        storeField.isAccessible = true
        val store = storeField.get(node) as PendingSendStore
        val twin = PendingSend("STwinAddressForTests000000000000000000", 10_000L, 1_000L, now)
        store.record(twin)
        store.record(twin)
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send-twin")
            override val rpcPort: Int get() = 10804
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            override suspend fun rpcVoid(method: String, params: JSONArray, walletName: String?) = Unit
            override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject = JSONObject()
            override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String = ""
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = JSONArray()
        }
        backendField.set(node, fakeBackend)
        try {
            val remaining = kotlinx.coroutines.runBlocking { node.resolvePendingSend(twin) }
            assertEquals("only the named twin may go", 1, remaining.size)
            assertEquals(listOf(twin), node.pendingSendIntents())
        } finally {
            store.clear()
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun anOldPendingRecordKeepsBlockingWhenTheWalletCannotAnswer() {
        // There is no time-based expiry: a silent wallet is not proof that a payment failed, so an
        // old record keeps blocking until the wallet answers or the user resolves it.
        val node = node()
        val now = System.currentTimeMillis()
        // The controller holds its own store over its own preferences instance, so write through
        // that one: a second instance can be stale in the test process.
        val storeField = NodeController::class.java.getDeclaredField("pendingSendStore")
        storeField.isAccessible = true
        val store = storeField.get(node) as PendingSendStore
        val expired = PendingSend(
            recipient = "SExpiredAddressForTests000000000000000",
            recipientSatoshis = 10_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = now - 5L * 24L * 60L * 60_000L
        )
        val live = PendingSend(
            recipient = "SLiveAddressForTests0000000000000000",
            recipientSatoshis = 10_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = now
        )
        store.record(expired)
        store.record(live)

        val fakeBackend = object : RuntimeBackend {
            override val dataDir: java.io.File get() = java.io.File("/tmp/fake-send-expiry")
            override val rpcPort: Int get() = 10803
            override fun corePath(file: java.io.File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun runWalletTool(workspace: java.io.File, walletName: String, command: String, dumpFile: java.io.File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult =
                RuntimeBackend.ToolResult(0, "", "")
            // The node stays silent, so only the window can retire a record here.
            override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray =
                throw java.io.IOException("node busy")
        }
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val previousBackend = backendField.get(node)
        backendField.set(node, fakeBackend)
        try {
            val pending = kotlinx.coroutines.runBlocking { node.pendingSends() }

            // An old record stays pending when the wallet cannot answer: time alone never proves
            // the payment failed, so both records keep blocking.
            assertEquals(listOf(expired, live), pending)
            assertEquals("the old record must stay on disk", listOf(expired, live), node.pendingSendIntents())
            assertEquals(emptyList<PendingSend>(), node.retiredSends())

            node.dismissRetiredSends()

            assertEquals(emptyList<PendingSend>(), node.retiredSends())
            assertEquals(listOf(expired, live), node.pendingSendIntents())
        } finally {
            store.clear()
            store.dismissRetired()
            backendField.set(node, previousBackend)
        }
    }

    @Test
    fun aRecordFromAnotherNetworkIsNotReportedAfterASwitch() {
        val node = node()
        node.recordRunPeer(RuntimeBackend.Network.TESTNET, "node_bad.example:47218")

        kotlinx.coroutines.runBlocking { node.applyNetwork(RuntimeBackend.Network.MAINNET) }

        assertNull(node.skippedPeer())
    }

    private open class WalletBackend(
        loaded: List<String>,
        onDisk: List<String>,
        override val dataDir: File = File("/tmp/fake-wallets")
    ) : RuntimeBackend {
        val loaded = loaded.toMutableList()
        val onDisk = onDisk.toMutableList()
        val loadCalls = mutableListOf<String>()
        val createCalls = mutableListOf<String>()
        val unloadCalls = mutableListOf<String>()
        var cancelAfterCreate = false
        var toolMissing = false
        var infoExitCode = 0
        var infoStderr: String = ""
        var dumpExitCode = 0
        var dumpStderr: String = ""
        var infoOutput: String = ""
        var dumpContents: String? = null
        override val rpcPort: Int = 10806
        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override fun runWalletTool(workspace: File, walletName: String, command: String, dumpFile: File?, walletFormat: String?, network: RuntimeBackend.Network?): RuntimeBackend.ToolResult {
            if (toolMissing) error("Official stohncoin-wallet tool is not installed")
            return when (command) {
                "info" -> RuntimeBackend.ToolResult(infoExitCode, if (infoExitCode == 0) infoOutput else "", infoStderr)
                "dump" -> {
                    if (dumpExitCode != 0) RuntimeBackend.ToolResult(dumpExitCode, "", dumpStderr)
                    else {
                        if (dumpContents != null && dumpFile != null) dumpFile.writeText(dumpContents!!)
                        RuntimeBackend.ToolResult(0, "", "")
                    }
                }
                else -> RuntimeBackend.ToolResult(0, "", "")
            }
        }
        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject = when (method) {
            "listwalletdir" -> JSONObject().put("wallets", JSONArray().also { array -> onDisk.forEach { array.put(JSONObject().put("name", it)) } })
            "loadwallet" -> {
                val name = params.optString(0)
                loadCalls += name
                if (name !in onDisk) throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet file not found")
                if (name !in loaded) loaded += name
                JSONObject()
            }
            "createwallet" -> {
                val name = params.optString(0)
                createCalls += name
                if (name in onDisk || name in loaded) throw org.stohncoin.wallet.runtime.CoreRpcException("Database already exists")
                onDisk += name
                loaded += name
                if (cancelAfterCreate) throw CancellationException("cancelled after Core created the wallet")
                JSONObject()
            }
            "unloadwallet" -> {
                val name = params.optString(0)
                unloadCalls += name
                if (!loaded.remove(name)) throw org.stohncoin.wallet.runtime.CoreRpcException("Wallet not loaded")
                JSONObject()
            }
            else -> JSONObject()
        }
        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray = when (method) {
            "listwallets" -> JSONArray().also { array -> loaded.forEach { array.put(it) } }
            else -> JSONArray()
        }
    }

    private fun withWalletBackend(backend: WalletBackend, active: String?, block: (NodeController) -> Unit) {
        val node = node()
        val backendField = NodeController::class.java.getDeclaredField("backend")
        backendField.isAccessible = true
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet")
        flowField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefs = prefs(node).getString("active_wallet_name_MAINNET", null)
        backendField.set(node, backend)
        activeField.set(node, active)
        flow.value = active
        prefs(node).edit().apply {
            if (active == null) remove("active_wallet_name_MAINNET") else putString("active_wallet_name_MAINNET", active)
        }.commit()
        try {
            block(node)
        } finally {
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefs == null) remove("active_wallet_name_MAINNET") else putString("active_wallet_name_MAINNET", previousPrefs)
            }.commit()
        }
    }

    @Test
    fun walletsListLoadedAndOnDiskWalletsWithTheActiveOneMarked() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet", "savings"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            val wallets = kotlinx.coroutines.runBlocking { node.wallets() }
            assertEquals(listOf("stohn-wallet", "savings"), wallets.map { it.name })
            assertTrue(wallets[0].active)
            assertTrue(wallets[0].loaded)
            assertFalse(wallets[1].active)
            assertFalse(wallets[1].loaded)
        }
    }

    @Test
    fun switchWalletLoadsAnOnDiskWalletAndPersistsItAsActive() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet", "savings"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            kotlinx.coroutines.runBlocking { node.switchWallet("savings") }
            assertEquals(listOf("savings"), backend.loadCalls)
            assertEquals("savings", activeWalletField().get(node))
            assertEquals("savings", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertEquals("savings", node.activeWallet.value)
        }
    }

    @Test
    fun switchWalletDoesNotReloadAnAlreadyLoadedWallet() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet", "savings"), onDisk = listOf("stohn-wallet", "savings"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            kotlinx.coroutines.runBlocking { node.switchWallet("savings") }
            assertTrue("an already loaded wallet needs no loadwallet", backend.loadCalls.isEmpty())
            assertEquals("savings", activeWalletField().get(node))
        }
    }

    @Test
    fun switchWalletRefusesANameThatIsNeitherLoadedNorOnDisk() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            val failure = runCatching { kotlinx.coroutines.runBlocking { node.switchWallet("missing") } }
            assertTrue("a wallet that does not exist must be refused", failure.isFailure)
            assertTrue("Core must not be asked to load a wallet that is not listed", backend.loadCalls.isEmpty())
            assertEquals("stohn-wallet", activeWalletField().get(node))
        }
    }

    @Test
    fun backupReminderIsReadPerActiveWallet() {
        val node = node()
        prefs(node).edit()
            .putLong("last_backup_at_MAINNET:stohn-wallet", 111L)
            .putInt("sends_since_backup_MAINNET:stohn-wallet", 2)
            .putLong("last_backup_at_MAINNET:savings", 222L)
            .putInt("sends_since_backup_MAINNET:savings", 5)
            .commit()
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet", "savings"))
        try {
            withWalletBackend(backend, active = "stohn-wallet") { controller ->
                kotlinx.coroutines.runBlocking { controller.switchWallet("savings") }
                assertEquals(222L, controller.backupReminder.value.lastBackupAt)
                assertEquals(5, controller.backupReminder.value.sendsSinceBackup)
                kotlinx.coroutines.runBlocking { controller.switchWallet("stohn-wallet") }
                assertEquals(111L, controller.backupReminder.value.lastBackupAt)
                assertEquals(2, controller.backupReminder.value.sendsSinceBackup)
            }
        } finally {
            prefs(node).edit()
                .remove("last_backup_at_MAINNET:stohn-wallet")
                .remove("sends_since_backup_MAINNET:stohn-wallet")
                .remove("last_backup_at_MAINNET:savings")
                .remove("sends_since_backup_MAINNET:savings")
                .commit()
        }
    }

    @Test
    fun legacyOwnerScopeUsesSavedMainnetThenTestnetThenDefaultWallet() {
        val walletPrefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        try {
            assertEquals("MAINNET:stohn-wallet", NodeController.legacyOwnerScope(walletPrefs))
            walletPrefs.edit().putString("active_wallet_name_TESTNET", "test-wallet").commit()
            assertEquals("TESTNET:test-wallet", NodeController.legacyOwnerScope(walletPrefs))
            walletPrefs.edit().putString("active_wallet_name_MAINNET", "main-wallet").commit()
            assertEquals("MAINNET:main-wallet", NodeController.legacyOwnerScope(walletPrefs))
        } finally {
            walletPrefs.edit()
                .remove("active_wallet_name_MAINNET")
                .remove("active_wallet_name_TESTNET")
                .commit()
        }
    }

    @Test
    fun legacyBackupReminderGoesToTheSavedActiveWallet() {
        val walletPrefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        walletPrefs.edit()
            .putString("active_wallet_name_MAINNET", "savings")
            .putLong("last_backup_at", 500L)
            .putInt("sends_since_backup", 4)
            .remove("last_backup_at_MAINNET:stohn-wallet")
            .remove("sends_since_backup_MAINNET:stohn-wallet")
            .remove("last_backup_at_MAINNET:savings")
            .remove("sends_since_backup_MAINNET:savings")
            .remove("backup_reminder_owner")
            .commit()
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        try {
            val controller = node()

            assertEquals(500L, controller.backupReminder.value.lastBackupAt)
            assertEquals(4, controller.backupReminder.value.sendsSinceBackup)
            assertEquals(500L, walletPrefs.getLong("last_backup_at_MAINNET:savings", 0L))
            assertEquals(4, walletPrefs.getInt("sends_since_backup_MAINNET:savings", 0))
            assertFalse("the old time moves to the fixed owner", walletPrefs.contains("last_backup_at"))
            assertFalse("the old count moves to the fixed owner", walletPrefs.contains("sends_since_backup"))
            assertFalse("no owner key may be saved", walletPrefs.contains("backup_reminder_owner"))
            assertEquals(0L, walletPrefs.getLong("last_backup_at_MAINNET:stohn-wallet", 0L))
            assertEquals(0, walletPrefs.getInt("sends_since_backup_MAINNET:stohn-wallet", 0))
        } finally {
            walletPrefs.edit()
                .remove("active_wallet_name_MAINNET")
                .remove("last_backup_at")
                .remove("sends_since_backup")
                .remove("backup_reminder_owner")
                .remove("last_backup_at_MAINNET:stohn-wallet")
                .remove("sends_since_backup_MAINNET:stohn-wallet")
                .remove("last_backup_at_MAINNET:savings")
                .remove("sends_since_backup_MAINNET:savings")
                .commit()
        }
    }

    @Test
    fun createWalletRejectsATakenNameAndActivatesTheNewWallet() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            val duplicate = runCatching { kotlinx.coroutines.runBlocking { node.createWallet("stohn-wallet") } }
            assertTrue("a taken name must be refused", duplicate.isFailure)
            assertTrue("Core must not create a duplicate wallet", backend.createCalls.isEmpty())

            kotlinx.coroutines.runBlocking { node.createWallet("travel") }
            assertEquals(listOf("travel"), backend.createCalls)
            assertEquals("travel", activeWalletField().get(node))
            assertEquals("travel", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertEquals("travel", node.activeWallet.value)
        }
    }

    @Test
    fun createWalletRecoversAfterCancellationOnceCoreCreatedTheWallet() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet"), onDisk = listOf("stohn-wallet"))
        backend.cancelAfterCreate = true
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            val first = runCatching { kotlinx.coroutines.runBlocking { node.createWallet("travel") } }
            assertTrue("the cancelled attempt must fail", first.isFailure)
            assertTrue(first.exceptionOrNull() is CancellationException)
            assertEquals(listOf("travel"), backend.createCalls)
            assertEquals("the old wallet stays active after the cancelled activation", "stohn-wallet", activeWalletField().get(node))

            // Simulate the wallet being on disk only after Core restarts before the retry.
            backend.loaded.remove("travel")
            backend.cancelAfterCreate = false

            kotlinx.coroutines.runBlocking { node.createWallet("travel") }

            assertEquals("Core must not create the wallet a second time", listOf("travel"), backend.createCalls)
            assertEquals("the existing wallet must be loaded for activation", listOf("travel"), backend.loadCalls)
            assertEquals("travel", activeWalletField().get(node))
            assertEquals("travel", node.activeWallet.value)
            assertEquals("travel", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertNull(
                "the recovery marker must be cleared after activation",
                prefs(node).getString(NodeController.pendingWalletCreationKey(RuntimeBackend.Network.MAINNET), null)
            )

            val duplicate = runCatching { kotlinx.coroutines.runBlocking { node.createWallet("travel") } }
            assertTrue("after activation the same name must be refused again", duplicate.isFailure)
            assertTrue(duplicate.exceptionOrNull()?.message?.contains("already exists") == true)
        }
    }

    @Test
    fun createWalletValidatesTheName() {
        val node = node()
        assertTrue(runCatching { node.validateWalletName(" ") }.isFailure)
        assertTrue(runCatching { node.validateWalletName("../escape") }.isFailure)
        assertTrue(runCatching { node.validateWalletName("has space") }.isFailure)
        assertEquals("savings-2", node.validateWalletName("  savings-2  "))
    }

    @Test
    fun restoreWalletUsesTheSetupNameForTheFirstWallet() {
        val node = node()
        val activeField = activeWalletField()
        activeField.set(node, null)
        prefs(node).edit().remove("active_wallet_name_MAINNET").commit()
        node.setFirstWalletName("travel")

        var created: String? = null
        val backend = object : RuntimeBackend {
            override val dataDir: File = File(context.cacheDir, "first-wallet-name-test").apply { mkdirs() }
            override val rpcPort: Int = 0
            override fun corePath(file: File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override suspend fun rpcCall(
                method: String,
                params: JSONArray,
                walletName: String?,
                readTimeoutMillis: Int
            ): JSONObject = when (method) {
                "createwallet" -> { created = params.optString(0); JSONObject() }
                "listwalletdir" -> JSONObject().put("wallets", JSONArray())
                else -> JSONObject()
            }
            override suspend fun rpcArray(
                method: String,
                params: JSONArray,
                walletName: String?
            ): JSONArray = when (method) {
                "listwallets" -> JSONArray()
                else -> JSONArray()
            }
            override fun runWalletTool(
                workspace: File,
                walletName: String,
                command: String,
                dumpFile: File?,
                walletFormat: String?,
                network: RuntimeBackend.Network?
            ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
        }

        kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

        assertEquals("travel", created)
        assertEquals("travel", activeField.get(node))
        assertEquals("travel", prefs(node).getString("active_wallet_name_MAINNET", null))
        // The setup name is used once: it must not stay behind for a later empty start.
        assertNull(prefs(node).getString(NodeController.KEY_FIRST_WALLET_NAME, null))
    }

    @Test
    fun restoreWalletFallsBackToTheDefaultNameWhenNoSetupNameWasChosen() {
        val node = node()
        val activeField = activeWalletField()
        activeField.set(node, null)
        prefs(node).edit()
            .remove("active_wallet_name_MAINNET")
            .remove(NodeController.KEY_FIRST_WALLET_NAME)
            .commit()

        var created: String? = null
        val backend = object : RuntimeBackend {
            override val dataDir: File = File(context.cacheDir, "first-wallet-default-test").apply { mkdirs() }
            override val rpcPort: Int = 0
            override fun corePath(file: File): String = file.absolutePath
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override suspend fun rpcCall(
                method: String,
                params: JSONArray,
                walletName: String?,
                readTimeoutMillis: Int
            ): JSONObject = when (method) {
                "createwallet" -> { created = params.optString(0); JSONObject() }
                "listwalletdir" -> JSONObject().put("wallets", JSONArray())
                else -> JSONObject()
            }
            override suspend fun rpcArray(
                method: String,
                params: JSONArray,
                walletName: String?
            ): JSONArray = when (method) {
                "listwallets" -> JSONArray()
                else -> JSONArray()
            }
            override fun runWalletTool(
                workspace: File,
                walletName: String,
                command: String,
                dumpFile: File?,
                walletFormat: String?,
                network: RuntimeBackend.Network?
            ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
        }

        kotlinx.coroutines.runBlocking { node.restoreWallet(backend) }

        assertEquals("stohn-wallet", created)
        assertEquals("stohn-wallet", activeField.get(node))
        assertEquals("stohn-wallet", prefs(node).getString("active_wallet_name_MAINNET", null))
        assertNull(prefs(node).getString(NodeController.KEY_FIRST_WALLET_NAME, null))
    }

    @Test
    fun unloadWalletRefusesTheActiveWalletAndUnloadsAnotherLoadedOne() {
        val backend = WalletBackend(loaded = listOf("stohn-wallet", "savings"), onDisk = listOf("stohn-wallet", "savings"))
        withWalletBackend(backend, active = "stohn-wallet") { node ->
            val activeRefused = runCatching { kotlinx.coroutines.runBlocking { node.unloadWallet("stohn-wallet") } }
            assertTrue("the active wallet must stay loaded", activeRefused.isFailure)
            assertTrue(backend.unloadCalls.isEmpty())

            kotlinx.coroutines.runBlocking { node.unloadWallet("savings") }
            assertEquals(listOf("savings"), backend.unloadCalls)
            assertEquals(listOf("stohn-wallet"), backend.loaded)
            assertEquals("stohn-wallet", activeWalletField().get(node))
        }
    }

    @Test
    fun deleteWalletUnloadsAndRemovesAStoredWallet() {
        val walletDir = java.nio.file.Files.createTempDirectory("delete-wallet").toFile()
        try {
            File(walletDir, "savings").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = walletDir
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                prefs(node).edit().putString("receive_addresses_MAINNET_savings", "[]").commit()

                kotlinx.coroutines.runBlocking { node.deleteWallet("savings") }

                assertEquals(listOf("savings"), backend.unloadCalls)
                assertEquals(listOf("stohn-wallet"), backend.loaded)
                assertFalse("the wallet file must be deleted", File(walletDir, "savings").exists())
                assertNull(prefs(node).getString("receive_addresses_MAINNET_savings", null))
                assertEquals("stohn-wallet", activeWalletField().get(node))
            }
        } finally {
            walletDir.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletSwitchesAwayFromTheActiveWalletFirst() {
        val walletDir = java.nio.file.Files.createTempDirectory("delete-active-wallet").toFile()
        try {
            listOf("stohn-wallet", "savings").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = walletDir
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                assertEquals("savings", activeWalletField().get(node))
                assertEquals("savings", node.activeWallet.value)
                assertEquals(listOf("stohn-wallet"), backend.unloadCalls)
                assertFalse("the deleted active wallet file must be gone", File(walletDir, "stohn-wallet").exists())
                assertTrue("the new active wallet file must stay", File(walletDir, "savings").exists())
            }
        } finally {
            walletDir.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletRefusesWhileAPendingSendRecordExists() {
        val walletDir = java.nio.file.Files.createTempDirectory("delete-pending-wallet").toFile()
        try {
            File(walletDir, "savings").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = walletDir
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                PendingSendStore(
                    prefs(node),
                    key = { NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "savings") }
                ).record(PendingSend("recipient-address", 1_000L, 100L, 1L, txid = "pendingtxid"))

                val failure = runCatching {
                    kotlinx.coroutines.runBlocking { node.deleteWallet("savings") }
                }

                assertTrue("a wallet with a pending send must not be deleted", failure.isFailure)
                assertTrue("its pending record must stay", failure.exceptionOrNull()?.message?.contains("pending payment") == true)
                assertTrue("the wallet file must stay", File(walletDir, "savings").exists())
                assertTrue("nothing must be unloaded", backend.unloadCalls.isEmpty())
                assertTrue(
                    "the pending send record must stay on disk",
                    prefs(node).getString("pending_send_intents_MAINNET_savings", null) != null
                )
            }
        } finally {
            walletDir.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletWhileStoppedHandlesInactiveAndActiveWalletsOnDisk() {
        val node = node()
        val nodeDataDir = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
            .get(node) as File
        val walletDir = RuntimeBackend.walletDirectory(nodeDataDir, RuntimeBackend.Network.MAINNET)
        val activeDir = File(walletDir, "stohn-wallet")
        val inactiveDir = File(walletDir, "savings")
        val otherDir = File(walletDir, "travel")
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefs = prefs(node).getString("active_wallet_name_MAINNET", null)
        try {
            listOf(activeDir, inactiveDir, otherDir).forEach { dir ->
                dir.deleteRecursively()
                dir.mkdirs()
                File(dir, "wallet.dat").writeText("wallet")
            }
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()

            kotlinx.coroutines.runBlocking { node.deleteWallet("savings") }

            assertFalse("the inactive wallet file must be gone", inactiveDir.exists())
            assertTrue("the active wallet file must stay", activeDir.exists())
            assertEquals("deleting an inactive wallet must not switch", "stohn-wallet", node.activeWallet.value)

            kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

            assertFalse("the deleted active wallet file must be gone", activeDir.exists())
            assertTrue("the remaining wallet file must stay", otherDir.exists())
            assertEquals("travel", activeField.get(node))
            assertEquals("travel", node.activeWallet.value)
            assertEquals("travel", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertEquals(listOf("travel"), kotlinx.coroutines.runBlocking { node.wallets() }.map { it.name })
        } finally {
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefs == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefs)
            }.commit()
            listOf(activeDir, inactiveDir, otherDir).forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun deleteWalletWorksWhileTheNodeIsStopped() {
        val node = node()
        val nodeDataDir = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
            .get(node) as File
        val walletDir = RuntimeBackend.walletDirectory(nodeDataDir, RuntimeBackend.Network.MAINNET)
        val activeDir = File(walletDir, "stohn-wallet")
        val otherDir = File(walletDir, "savings")
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefs = prefs(node).getString("active_wallet_name_MAINNET", null)
        try {
            activeDir.deleteRecursively()
            otherDir.deleteRecursively()
            listOf(activeDir, otherDir).forEach { dir ->
                dir.mkdirs()
                File(dir, "wallet.dat").writeText("wallet")
            }
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()

            kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

            assertFalse("the deleted wallet file must be gone", activeDir.exists())
            assertTrue("the remaining wallet file must stay", otherDir.exists())
            assertEquals("savings", activeField.get(node))
            assertEquals("savings", node.activeWallet.value)
            assertEquals("savings", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertEquals(listOf("savings"), kotlinx.coroutines.runBlocking { node.wallets() }.map { it.name })
        } finally {
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefs == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefs)
            }.commit()
            activeDir.deleteRecursively()
            otherDir.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletRefusesTheOnlyWallet() {
        val walletDir = java.nio.file.Files.createTempDirectory("delete-only-wallet").toFile()
        try {
            File(walletDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet"),
                dataDir = walletDir
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val failure = runCatching { kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") } }

                assertTrue("the only wallet must not be deleted", failure.isFailure)
                assertTrue("the only wallet file must stay", File(walletDir, "stohn-wallet").exists())
                assertTrue("nothing must be unloaded", backend.unloadCalls.isEmpty())
            }
        } finally {
            walletDir.deleteRecursively()
        }
    }

    @Test
    fun deleteNonActiveWalletWhileStoppedLeavesTheActiveWalletAndItsFile() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val tempDataDir = java.nio.file.Files.createTempDirectory("delete-stopped-inactive").toFile()
        try {
            val walletDir = RuntimeBackend.walletDirectory(tempDataDir, RuntimeBackend.Network.MAINNET)
            listOf("stohn-wallet", "savings").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            prefs(node).edit()
                .putString("active_wallet_name_MAINNET", "stohn-wallet")
                .putString("receive_addresses_MAINNET_savings", "[]")
                .commit()
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"

            val result = kotlinx.coroutines.runBlocking { node.deleteWallet("savings") }

            assertEquals("savings", result.walletName)
            assertTrue("app data cleanup must succeed", result.appDataCleared)
            assertTrue("an inactive delete must not switch wallets", result.activeWalletSwitched)
            assertFalse("the inactive wallet file must be gone", File(walletDir, "savings").exists())
            assertTrue("the active wallet file must stay", File(walletDir, "stohn-wallet").exists())
            assertEquals("stohn-wallet", activeField.get(node))
            assertEquals("stohn-wallet", flow.value)
            assertEquals("stohn-wallet", prefs(node).getString("active_wallet_name_MAINNET", null))
            assertNull(
                "the inactive wallet app data must be removed",
                prefs(node).getString("receive_addresses_MAINNET_savings", null)
            )
        } finally {
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                remove("receive_addresses_MAINNET_savings")
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletFileFailureRestoresTheWalletAndKeepsTheActiveWallet() {
        val tempDataDir = java.nio.file.Files.createTempDirectory("delete-file-failure").toFile()
        val savingsDir = File(tempDataDir, "wallets/savings")
        try {
            File(tempDataDir, "wallets/stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            savingsDir.apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            assertTrue("the wallet folder must be read-only", savingsDir.setWritable(false))
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = tempDataDir
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("savings") }

                assertFalse("a file delete failure must not report a successful delete", result.deleted)
                assertTrue(
                    "the warning must say the file could not be deleted",
                    result.warning?.contains("could not be deleted") == true
                )
                assertEquals(listOf("savings"), backend.unloadCalls)
                assertEquals("the wallet must be opened again after the failure", listOf("savings"), backend.loadCalls)
                assertTrue("the wallet must be loaded again", "savings" in backend.loaded)
                assertTrue("the wallet file must stay", File(savingsDir, "wallet.dat").exists())
                assertEquals("the active wallet must stay", "stohn-wallet", activeWalletField().get(node))
                assertEquals("stohn-wallet", node.activeWallet.value)
            }
        } finally {
            savingsDir.setWritable(true)
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun failedActiveWalletDeleteRollsBackTheNextWalletLoad() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-active-failure").toFile()
        val targetDir = File(tempRoot, "wallets/stohn-wallet")
        try {
            File(tempRoot, "wallets/backup").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            targetDir.apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            assertTrue("the wallet folder must be read-only", targetDir.setWritable(false))
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet", "backup"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                assertFalse("a file delete failure must not report a successful delete", result.deleted)
                assertTrue("the wallet file must stay", File(targetDir, "wallet.dat").exists())
                assertEquals("the target must be loaded again", listOf("stohn-wallet"), backend.loaded)
                assertEquals(listOf("backup", "stohn-wallet"), backend.loadCalls)
                assertEquals(listOf("stohn-wallet", "backup"), backend.unloadCalls)
                assertEquals("the active wallet must stay", "stohn-wallet", activeWalletField().get(node))
                assertEquals("stohn-wallet", node.activeWallet.value)
                assertEquals(
                    "the saved active wallet must stay",
                    "stohn-wallet",
                    prefs(node).getString("active_wallet_name_MAINNET", null)
                )
            }
        } finally {
            targetDir.setWritable(true)
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletCleanupFailureReturnsDeletedWithWarningResult() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-cleanup-result").toFile()
        try {
            val walletDir = File(tempRoot, "wallets")
            listOf("stohn-wallet", "savings").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
                val realPrefs = prefsField.get(node) as SharedPreferences
                realPrefs.edit().putString("receive_addresses_MAINNET_savings", "[]").commit()
                prefsField.set(node, FailingPrefs(realPrefs, setOf("receive_addresses_MAINNET_savings")))
                try {
                    val outcome = runCatching { kotlinx.coroutines.runBlocking { node.deleteWallet("savings") } }

                    assertTrue("cleanup failure must not fail the delete", outcome.isSuccess)
                    val result = outcome.getOrThrow()
                    assertFalse("the result must carry the cleanup warning", result.appDataCleared)
                    assertEquals("savings", result.walletName)
                    assertTrue("the inactive delete must not report a switch", result.activeWalletSwitched)
                    assertFalse("the wallet file must be gone", File(walletDir, "savings").exists())
                } finally {
                    prefsField.set(node, realPrefs)
                    realPrefs.edit().remove("receive_addresses_MAINNET_savings").commit()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
    @Test
    fun deleteWalletClearsLegacyKeysAfterSwitchingWhenCleanupFails() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-legacy-before-switch").toFile()
        try {
            val walletDir = File(tempRoot, "wallets")
            listOf("stohn-wallet", "savings").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "savings"),
                onDisk = listOf("stohn-wallet", "savings"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
                val realPrefs = prefsField.get(node) as SharedPreferences
                realPrefs.edit()
                    .putLong("last_backup_at", 777L)
                    .putInt("sends_since_backup", 3)
                    .putString("receive_addresses_MAINNET_stohn-wallet", "[]")
                    .commit()
                prefsField.set(
                    node,
                    FailingPrefs(realPrefs, setOf("receive_addresses_MAINNET_stohn-wallet"))
                )
                try {
                    val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                    assertEquals("stohn-wallet", result.walletName)
                    assertFalse("cleanup failure must stay a warning", result.appDataCleared)
                    assertTrue("the active wallet must still switch", result.activeWalletSwitched)
                    assertFalse("the wallet file must be gone", File(walletDir, "stohn-wallet").exists())
                    assertEquals("savings", activeWalletField().get(node))
                    assertNull("the old backup time must be cleared", realPrefs.getAll()["last_backup_at"])
                    assertNull("the old send count must be cleared", realPrefs.getAll()["sends_since_backup"])
                    assertEquals(
                        "the next wallet must not inherit the old backup reminder",
                        0L,
                        node.backupReminder.value.lastBackupAt
                    )
                    assertEquals(
                        "the next wallet must not inherit the old send count",
                        0,
                        node.backupReminder.value.sendsSinceBackup
                    )
                } finally {
                    prefsField.set(node, realPrefs)
                    realPrefs.edit()
                        .remove("receive_addresses_MAINNET_stohn-wallet")
                        .remove("last_backup_at")
                        .remove("sends_since_backup")
                        .commit()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deletingLegacyOwnerClearsItsBackupNotificationAndPendingKeys() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-legacy-owner").toFile()
        try {
            val walletDir = File(tempRoot, "wallets")
            listOf("stohn-wallet", "backup").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "backup"),
                onDisk = listOf("stohn-wallet", "backup"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val appContext = NodeController::class.java.getDeclaredField("appContext")
                    .apply { isAccessible = true }.get(node) as Context
                val notifierPrefs = appContext.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
                prefs(node).edit()
                    .putLong("last_backup_at", 777L)
                    .putInt("sends_since_backup", 3)
                    .putString(PendingSendStore.KEY, "[]")
                    .putString(PendingSendStore.OWNER_KEY, NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "stohn-wallet"))
                    .putString(PendingSendStore.RETIRED_KEY, "[]")
                    .putString(PendingSendStore.DAMAGED_KEY, "[]")
                    .commit()
                notifierPrefs.edit()
                    .putString(PaymentNotifier.KEY_SEEN, "[\"txid\"]")
                    .putString(PaymentNotifier.KEY_CONFIRMED, "[\"txid\"]")
                    .commit()
                try {
                    val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                    assertEquals("stohn-wallet", result.walletName)
                    assertTrue("cleanup must succeed", result.appDataCleared)
                    assertTrue("the active wallet must switch", result.activeWalletSwitched)
                    assertFalse("the wallet file must be gone", File(walletDir, "stohn-wallet").exists())
                    assertEquals("backup", activeWalletField().get(node))
                    assertNull("the old backup time must be cleared", prefs(node).getAll()["last_backup_at"])
                    assertNull("the old send count must be cleared", prefs(node).getAll()["sends_since_backup"])
                    assertNull("the old pending record must be cleared", prefs(node).getAll()[PendingSendStore.KEY])
                    assertNull("the old pending owner must be cleared", prefs(node).getAll()[PendingSendStore.OWNER_KEY])
                    assertNull("the old retired pending record must be cleared", prefs(node).getAll()[PendingSendStore.RETIRED_KEY])
                    assertNull("the old damaged pending record must be cleared", prefs(node).getAll()[PendingSendStore.DAMAGED_KEY])
                    assertNull("the old notification seen key must be cleared", notifierPrefs.getAll()[PaymentNotifier.KEY_SEEN])
                    assertNull("the old notification confirmed key must be cleared", notifierPrefs.getAll()[PaymentNotifier.KEY_CONFIRMED])
                    assertEquals(
                        "the next wallet must not inherit the old reminder",
                        0L,
                        node.backupReminder.value.lastBackupAt
                    )
                } finally {
                    prefs(node).edit()
                        .remove("last_backup_at")
                        .remove("sends_since_backup")
                        .remove(PendingSendStore.KEY)
                        .remove(PendingSendStore.OWNER_KEY)
                        .remove(PendingSendStore.RETIRED_KEY)
                        .remove(PendingSendStore.DAMAGED_KEY)
                        .commit()
                    notifierPrefs.edit()
                        .remove(PaymentNotifier.KEY_SEEN)
                        .remove(PaymentNotifier.KEY_CONFIRMED)
                        .commit()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun failedWalletFileDeleteKeepsLegacyBackupNotificationAndPendingKeys() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-keeps-legacy").toFile()
        val targetDir = File(tempRoot, "wallets/stohn-wallet")
        try {
            File(tempRoot, "wallets/backup").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            targetDir.apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            assertTrue("the wallet folder must be read-only", targetDir.setWritable(false))
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet", "backup"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val notifierPrefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
                prefs(node).edit()
                    .putLong("last_backup_at", 777L)
                    .putInt("sends_since_backup", 3)
                    .putString(PendingSendStore.KEY, "[]")
                    .putString(PendingSendStore.OWNER_KEY, NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "stohn-wallet"))
                    .putString(PendingSendStore.RETIRED_KEY, "[]")
                    .commit()
                notifierPrefs.edit()
                    .putString(PaymentNotifier.KEY_SEEN, "[\"txid\"]")
                    .putString(PaymentNotifier.KEY_CONFIRMED, "[\"txid\"]")
                    .commit()
                try {
                    val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                    assertFalse("the file delete must not report a successful delete", result.deleted)
                    assertEquals("the legacy backup time must stay", 777L, prefs(node).getLong("last_backup_at", 0L))
                    assertEquals("the legacy send count must stay", 3, prefs(node).getInt("sends_since_backup", 0))
                    assertEquals("the legacy pending keys must stay", "[]", prefs(node).getString(PendingSendStore.KEY, null))
                    assertEquals(
                        "the legacy pending owner must stay",
                        NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "stohn-wallet"),
                        prefs(node).getString(PendingSendStore.OWNER_KEY, null)
                    )
                    assertEquals(
                        "the legacy notification seen key must stay",
                        "[\"txid\"]",
                        notifierPrefs.getString(PaymentNotifier.KEY_SEEN, null)
                    )
                    assertEquals(
                        "the legacy notification confirmed key must stay",
                        "[\"txid\"]",
                        notifierPrefs.getString(PaymentNotifier.KEY_CONFIRMED, null)
                    )
                } finally {
                    prefs(node).edit()
                        .remove("last_backup_at")
                        .remove("sends_since_backup")
                        .remove(PendingSendStore.KEY)
                        .remove(PendingSendStore.OWNER_KEY)
                        .remove(PendingSendStore.RETIRED_KEY)
                        .commit()
                    notifierPrefs.edit()
                        .remove(PaymentNotifier.KEY_SEEN)
                        .remove(PaymentNotifier.KEY_CONFIRMED)
                        .commit()
                }
            }
        } finally {
            targetDir.setWritable(true)
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletRemovesThePathCoreReportsWhenBothLayoutsExist() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-core-path").toFile()
        try {
            val liveRoot = File(tempRoot, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("legacy live wallet")
            }
            val otherRoot = File(tempRoot, "legacy-other").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("other legacy wallet")
            }
            val wallets = File(tempRoot, "wallets")
            File(wallets, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("new layout copy")
            }
            File(wallets, "new-other").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("other new wallet")
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet", "new-other"),
                onDisk = listOf("stohn-wallet", "new-other"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                assertEquals("stohn-wallet", result.walletName)
                assertFalse("Core's reported wallet path must be deleted", File(wallets, "stohn-wallet").exists())
                assertTrue(
                    "the duplicate in the other layout must stay untouched",
                    File(liveRoot, "wallet.dat").isFile
                )
                assertTrue("the other legacy wallet must stay", otherRoot.exists())
                assertTrue("the other Core wallet must stay", File(wallets, "new-other").exists())
                assertEquals("the active wallet must switch to Core's other wallet", "new-other", activeWalletField().get(node))
                assertEquals("new-other", node.activeWallet.value)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deleteWalletUsesTheWalletsFolderWhenBothLayoutsExist() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val tempDataDir = java.nio.file.Files.createTempDirectory("delete-both-layouts").toFile()
        try {
            val liveDir = File(tempDataDir, "wallets")
            listOf("stohn-wallet", "backup").forEach { name ->
                File(liveDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("live wallet")
                }
            }
            val legacyDir = File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("legacy wallet")
            }
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"

            val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

            assertEquals("stohn-wallet", result.walletName)
            assertFalse("the Core wallet folder copy must be deleted", File(liveDir, "stohn-wallet").exists())
            assertTrue("the legacy folder copy must stay untouched", File(legacyDir, "wallet.dat").isFile)
            assertTrue("the other Core wallet must stay", File(liveDir, "backup").exists())
            assertEquals("backup", activeWalletField().get(node))
            assertEquals("backup", flow.value)
            assertEquals("backup", prefs(node).getString("active_wallet_name_MAINNET", null))
        } finally {
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeChecksEncryptedWalletPassphraseWithTheWalletTool() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("delete-offline-passkey").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertEquals(true, kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertTrue(
                "the correct passkey must verify while stopped",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
            assertFalse(
                "a wrong passkey must fail while stopped",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "wrong passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenWalletToolIsMissing() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-missing-tool").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                toolMissing = true
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertNull("a missing wallet tool must not let the delete proceed", kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "a missing wallet tool must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenWalletToolReturnsAnError() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-tool-error").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoExitCode = 1
                infoStderr = "wallet tool failed"
                dumpExitCode = 1
                dumpStderr = "wallet tool failed"
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertNull("a failing wallet tool must not let the delete proceed", kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "a failing wallet tool must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenDumpHasNoMasterKey() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-no-mkey").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = "checksum,00"
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertEquals(true, kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "a dump without an mkey must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenWalletFileIsMissing() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-missing-file").toFile()
        try {
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertNull("a missing wallet file must not let the delete proceed", kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "a missing wallet file must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenWalletFileIsUnreadable() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-unreadable").toFile()
        val walletDir = File(tempDataDir, "stohn-wallet")
        try {
            walletDir.apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            assertTrue("the wallet file must be made unreadable", File(walletDir, "wallet.dat").setReadable(false))
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertNull("an unreadable wallet file must not let the delete proceed", kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "an unreadable wallet file must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            File(walletDir, "wallet.dat").setReadable(true)
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenWalletToolWorkspaceCannotBeCreated() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-workspace").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = object : WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir) {
                override fun createWalletToolWorkspace(prefix: String): File {
                    error("workspace creation failed")
                }
            }.apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertNull("a workspace creation failure must not let the delete proceed", kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "a workspace creation failure must not falsely accept a passkey",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", "offline passkey".toCharArray())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun failedLegacyNotificationCleanupAfterActiveSwitchDoesNotHandKeysToNextWallet() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-notification-cleanup").toFile()
        val walletDir = File(tempRoot, "wallets")
        val originalContext = context
        val companionField = NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val originalInstance = companionField.get(null)
        val wrapper = object : android.content.ContextWrapper(originalContext) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                return if (name == PaymentNotifier.PREFS) {
                    FailingPrefs(delegate, setOf(PaymentNotifier.KEY_SEEN, PaymentNotifier.KEY_CONFIRMED))
                } else {
                    delegate
                }
            }
        }
        val ctor = NodeController::class.java.getDeclaredConstructor(android.content.Context::class.java).apply { isAccessible = true }
        companionField.set(null, ctor.newInstance(wrapper))
        try {
            listOf("stohn-wallet", "backup").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet", "backup"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val realPrefs = prefs(node)
                realPrefs.edit()
                    .putLong("last_backup_at", 777L)
                    .putInt("sends_since_backup", 3)
                    .commit()
                val notificationPrefs = wrapper.getSharedPreferences(PaymentNotifier.PREFS, android.content.Context.MODE_PRIVATE)
                notificationPrefs.edit()
                    .putString(PaymentNotifier.KEY_SEEN, "[\"txid\"]")
                    .putString(PaymentNotifier.KEY_CONFIRMED, "[\"txid\"]")
                    .commit()

                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                assertTrue("the wallet file is gone", result.deleted)
                assertTrue("the active wallet still switches", result.activeWalletSwitched)
                assertFalse("failed cleanup stays a warning", result.appDataCleared)
                assertEquals("backup", activeWalletField().get(node))
                assertEquals(
                    "the old wallet stays the legacy owner after failed cleanup",
                    "MAINNET:stohn-wallet",
                    realPrefs.getString(NodeController.KEY_LEGACY_OWNER, null)
                )
                assertEquals(
                    "the next wallet must not inherit the old backup reminder",
                    0L,
                    node.backupReminder.value.lastBackupAt
                )
                val sets = PaymentNotifier.readScopeSets(notificationPrefs, "MAINNET:backup", NodeController.legacyOwnerScope(realPrefs))
                assertEquals("the next wallet must not inherit old seen ids", emptySet<String>(), sets.first)
                assertEquals("the next wallet must not inherit old confirmed ids", emptySet<String>(), sets.second)

                realPrefs.edit().remove(NodeController.KEY_LEGACY_OWNER).commit()
                notificationPrefs.edit()
                    .remove(PaymentNotifier.KEY_SEEN)
                    .remove(PaymentNotifier.KEY_CONFIRMED)
                    .commit()
                realPrefs.edit()
                    .remove("last_backup_at")
                    .remove("sends_since_backup")
                    .commit()
            }
        } finally {
            companionField.set(null, originalInstance)
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deletingAnEncryptedWalletWorksWhileTheNodeIsRunningAndTheWalletIsNotLoaded() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-encrypted-running").toFile()
        val walletDir = File(tempRoot, "wallets")
        try {
            listOf("stohn-wallet", "encrypted").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet", "encrypted"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("encrypted") }

                assertTrue("the delete must succeed", result.deleted)
                assertTrue("app data cleanup must succeed", result.appDataCleared)
                assertTrue("the active wallet must stay unchanged", result.activeWalletSwitched)
                assertFalse("the wallet file must be gone", File(walletDir, "encrypted").exists())
                assertEquals("stohn-wallet", activeWalletField().get(node))
                assertEquals("stohn-wallet", node.activeWallet.value)
                assertEquals("a non-loaded wallet must not be unloaded", emptyList<String>(), backend.unloadCalls)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deletingTheLegacyOwnerWalletWhileRunningRemovesTheLegacyOwnerOverride() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-legacy-owner-running").toFile()
        val walletDir = File(tempRoot, "wallets")
        try {
            listOf("stohn-wallet", "backup").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            val backend = WalletBackend(
                loaded = listOf("stohn-wallet"),
                onDisk = listOf("stohn-wallet", "backup"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "stohn-wallet") { node ->
                val realPrefs = prefs(node)
                realPrefs.edit().putString(NodeController.KEY_LEGACY_OWNER, "MAINNET:stohn-wallet").commit()

                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

                assertTrue("the delete must succeed", result.deleted)
                assertTrue("app data cleanup must succeed", result.appDataCleared)
                assertEquals("backup", activeWalletField().get(node))
                assertNull(
                    "the deleted wallet must not stay the legacy owner",
                    realPrefs.getString(NodeController.KEY_LEGACY_OWNER, null)
                )
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deletingTheLegacyOwnerWalletWhileStoppedRemovesTheLegacyOwnerOverride() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val tempDataDir = java.nio.file.Files.createTempDirectory("delete-legacy-owner-stopped").toFile()
        try {
            val walletDir = RuntimeBackend.walletDirectory(tempDataDir, RuntimeBackend.Network.MAINNET)
            listOf("stohn-wallet", "backup").forEach { name ->
                File(walletDir, name).apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            prefs(node).edit()
                .putString("active_wallet_name_MAINNET", "stohn-wallet")
                .putString(NodeController.KEY_LEGACY_OWNER, "MAINNET:stohn-wallet")
                .commit()
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"

            val result = kotlinx.coroutines.runBlocking { node.deleteWallet("stohn-wallet") }

            assertTrue("the delete must succeed", result.deleted)
            assertTrue("app data cleanup must succeed", result.appDataCleared)
            assertEquals("backup", activeField.get(node))
            assertNull(
                "the deleted wallet must not stay the legacy owner",
                prefs(node).getString(NodeController.KEY_LEGACY_OWNER, null)
            )
        } finally {
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }

    @Test
    fun deletingUsesCoresWalletDirectoryWhenBothLayoutsShareAName() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-both-layouts").toFile()
        try {
            listOf("backup").forEach { name ->
                File(tempRoot, "wallets/$name").apply {
                    mkdirs()
                    File(this, "wallet.dat").writeText("wallet")
                }
            }
            // Core reports a wallet path that escapes the `wallets` folder, so the legacy root copy
            // is Core's wallet even though the same name also exists under `wallets`.
            File(tempRoot, "wallets/shared").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("decoy wallet")
            }
            File(tempRoot, "shared").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("core wallet")
            }
            val backend = WalletBackend(
                loaded = listOf("backup"),
                onDisk = listOf("backup", "../shared"),
                dataDir = tempRoot
            )
            withWalletBackend(backend, active = "backup") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("shared") }

                assertTrue("Core's wallet must be deleted", result.deleted)
                assertFalse("Core's wallet file must be gone", File(tempRoot, "shared").exists())
                assertTrue("the wallets-folder copy must stay", File(tempRoot, "wallets/shared/wallet.dat").exists())
                assertEquals("backup", activeWalletField().get(node))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    /** SharedPreferences wrapper whose edits touching [failingKeys] fail to commit. */
    private class FailingPrefs(
        private val delegate: SharedPreferences,
        private val failingKeys: Set<String>
    ) : SharedPreferences {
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
            private fun watch(key: String?) { if (key in failingKeys) fail = true }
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
            override fun apply() { if (!fail) real.apply() }
        }
    }

    @Test
    fun stoppedNodeOfflinePasskeyFailsWhenPasskeyIsEmpty() {
        val node = node()
        val dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val activeField = activeWalletField()
        val flowField = NodeController::class.java.getDeclaredField("_activeWallet").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = flowField.get(node) as kotlinx.coroutines.flow.MutableStateFlow<String?>
        val previousDataDir = dataDirField.get(node)
        val previousBackend = backendField.get(node)
        val previousActive = activeField.get(node)
        val previousFlow = flow.value
        val previousPrefsActive = prefs(node).getString("active_wallet_name_MAINNET", null)
        val previousOfflineFactory = node.createOfflineWalletRuntime
        val tempDataDir = java.nio.file.Files.createTempDirectory("offline-passkey-empty").toFile()
        try {
            File(tempDataDir, "stohn-wallet").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("wallet")
            }
            dataDirField.set(node, tempDataDir)
            backendField.set(node, null)
            activeField.set(node, "stohn-wallet")
            flow.value = "stohn-wallet"
            prefs(node).edit().putString("active_wallet_name_MAINNET", "stohn-wallet").commit()
            val fakeRuntime = WalletBackend(emptyList(), emptyList(), dataDir = tempDataDir).apply {
                infoOutput = "Format: sqlite, encrypted with mkey"
                dumpContents = org.stohncoin.wallet.wallet.CoreMasterKeyFixture.dumpFor("offline passkey")
            }
            node.createOfflineWalletRuntime = { fakeRuntime }

            assertEquals(true, kotlinx.coroutines.runBlocking { node.walletIsEncrypted("stohn-wallet") })
            assertFalse(
                "an empty passkey must not be accepted while stopped",
                kotlinx.coroutines.runBlocking {
                    node.verifyWalletPassphrase("stohn-wallet", charArrayOf())
                }
            )
        } finally {
            node.createOfflineWalletRuntime = previousOfflineFactory
            dataDirField.set(node, previousDataDir)
            backendField.set(node, previousBackend)
            activeField.set(node, previousActive)
            flow.value = previousFlow
            prefs(node).edit().apply {
                if (previousPrefsActive == null) remove("active_wallet_name_MAINNET")
                else putString("active_wallet_name_MAINNET", previousPrefsActive)
            }.commit()
            tempDataDir.deleteRecursively()
        }
    }


    @Test
    fun failedActiveDeleteReportsNextWalletUnloadFailure() {
        val tempRoot = java.nio.file.Files.createTempDirectory("delete-failed-rollback").toFile()
        try {
            File(tempRoot, "wallets/backup").apply {
                mkdirs()
                File(this, "wallet.dat").writeText("backup wallet")
            }
            // "shared" is loaded and on disk, but has no file, so deletion fails after the switch.
            val backend = object : WalletBackend(
                loaded = listOf("shared"),
                onDisk = listOf("shared", "backup"),
                dataDir = tempRoot
            ) {
                override suspend fun rpcCall(method: String, params: org.json.JSONArray, walletName: String?, readTimeoutMillis: Int): org.json.JSONObject {
                    if (method == "unloadwallet" && params.optString(0) == "backup") {
                        throw org.stohncoin.wallet.runtime.CoreRpcException("cannot unload backup")
                    }
                    return super.rpcCall(method, params, walletName, readTimeoutMillis)
                }
            }
            withWalletBackend(backend, active = "shared") { node ->
                val result = kotlinx.coroutines.runBlocking { node.deleteWallet("shared") }

                assertFalse("delete must fail", result.deleted)
                assertTrue(
                    "warning must name the failed next-wallet unload",
                    result.warning?.contains("Could not unload wallet 'backup'") == true
                )
                assertEquals("shared", activeWalletField().get(node))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

}
