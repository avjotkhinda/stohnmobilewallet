package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend

@RunWith(RobolectricTestRunner::class)
class NodeControllerPruneModeTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var stateFlow: kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>
    private lateinit var prefsField: java.lang.reflect.Field
    private lateinit var dataDirField: java.lang.reflect.Field
    private lateinit var activeWalletField: java.lang.reflect.Field
    private lateinit var storageFailureField: java.lang.reflect.Field
    private var previousDataDir: File? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        prefsField = NodeController::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        dataDirField = NodeController::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        activeWalletField = NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
        storageFailureField = NodeController::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }
        stateFlow = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(node)
            as kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>
        previousDataDir = dataDirField.get(node) as File
        NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
            .set(node, RuntimeBackend.Network.MAINNET)
        activeWalletField.set(node, "stohn-wallet")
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
        storageFailureField.set(node, null)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
        // Reset prune mode to FULL for a clean baseline.
        (prefsField.get(node) as SharedPreferences).edit().remove("prune_mode").commit()
    }

    @After
    fun tearDown() {
        dataDirField.set(node, previousDataDir)
        storageFailureField.set(node, null)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
    }

    private class FailingPrefs(private val delegate: SharedPreferences) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = delegate.getStringSet(key, defValues)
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

    @Test
    fun `a failed chain delete throws and leaves the prune mode unchanged`() = runBlocking {
        val realPrefs = prefsField.get(node) as SharedPreferences
        val missing = File(context.cacheDir, "prune-missing-${System.currentTimeMillis()}") // does not exist
        dataDirField.set(node, missing)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)

        val failure = runCatching { node.applyPruneMode(NodeStorage.Mode.MINIMAL) }.exceptionOrNull()

        assertTrue("a chain delete failure must be reported: $failure", failure != null)
        assertEquals("the prune mode must stay FULL", NodeStorage.Mode.FULL, node.pruneMode())
    }

    @Test
    fun `a failed chain delete while running restarts the node and still reports failure`() = runBlocking {
        val realPrefs = prefsField.get(node) as SharedPreferences
        val missing = File(context.cacheDir, "prune-missing-run-${System.currentTimeMillis()}")
        dataDirField.set(node, missing)
        stateFlow.value = NodeController.State(status = NodeController.Status.READY)

        val failure = runCatching { node.applyPruneMode(NodeStorage.Mode.MINIMAL) }.exceptionOrNull()

        assertTrue("a chain delete failure must be reported: $failure", failure != null)
        assertEquals("the prune mode must stay FULL", NodeStorage.Mode.FULL, node.pruneMode())
    }

    @Test
    fun `a failed prune mode save throws and leaves the prune mode unchanged`() = runBlocking {
        val realPrefs = prefsField.get(node) as SharedPreferences
        val dataDir = File(context.cacheDir, "prune-ok-${System.currentTimeMillis()}").apply { mkdirs() }
        dataDirField.set(node, dataDir)
        prefsField.set(node, FailingPrefs(realPrefs))
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
        try {
            val failure = runCatching { node.applyPruneMode(NodeStorage.Mode.MINIMAL) }.exceptionOrNull()

            assertTrue("a mode-save failure must be reported: $failure", failure != null)
            assertEquals("the prune mode must stay FULL", NodeStorage.Mode.FULL, node.pruneMode())
            assertEquals("a failed save must not write the mode", null, realPrefs.getString("prune_mode", null))
        } finally {
            prefsField.set(node, realPrefs)
        }
    }

    @Test
    fun `applyPruneMode resets only the active testnet chain`() = runBlocking {
        val dir = File(context.cacheDir, "prune-testnet-${System.currentTimeMillis()}").apply { mkdirs() }
        val mainnetBlock = File(dir, "blocks/blk00000.dat").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64))
        }
        val testnetBlock = File(dir, "testnet3/blocks/blk00000.dat").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(32))
        }
        dataDirField.set(node, dir)
        val networkField =
            NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
        val previousNetwork = networkField.get(node)
        networkField.set(node, RuntimeBackend.Network.TESTNET)
        try {
            val freed = node.applyPruneMode(NodeStorage.Mode.MINIMAL)

            assertEquals(32L, freed.bytes)
            assertFalse("testnet chain must be cleared", testnetBlock.exists())
            assertTrue("mainnet chain must be kept", mainnetBlock.isFile)
        } finally {
            networkField.set(node, previousNetwork)
        }
    }

    @Test
    fun `applyPruneMode on testnet before testnet3 exists frees nothing and keeps mainnet data`() = runBlocking {
        val dir = File(context.cacheDir, "prune-testnet-missing-${System.currentTimeMillis()}").apply { mkdirs() }
        val mainnetBlock = File(dir, "blocks/blk00000.dat").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64))
        }
        val mainnetBytes = mainnetBlock.readBytes().toList()
        dataDirField.set(node, dir)
        val networkField =
            NodeController::class.java.getDeclaredField("activeNetwork").apply { isAccessible = true }
        val previousNetwork = networkField.get(node)
        networkField.set(node, RuntimeBackend.Network.TESTNET)
        try {
            val freed = node.applyPruneMode(NodeStorage.Mode.MINIMAL)

            assertEquals("no testnet chain exists, so nothing is freed", 0L, freed.bytes)
            assertEquals("no testnet files exist, so none are freed", 0, freed.files)
            assertFalse("a reset must not create testnet3", File(dir, "testnet3").exists())
            assertTrue("mainnet chain must be kept", mainnetBlock.isFile)
            assertEquals("mainnet chain content must be unchanged", mainnetBytes, mainnetBlock.readBytes().toList())
            assertEquals("the new prune mode must be saved", NodeStorage.Mode.MINIMAL, node.pruneMode())
        } finally {
            networkField.set(node, previousNetwork)
        }
    }

    @Test
    fun `applyPruneMode waits for a wallet operation to finish`() = runBlocking {
        val dir = File(context.cacheDir, "prune-wait-${System.currentTimeMillis()}").apply { mkdirs() }
        val block = File(dir, "blocks/blk00000.dat").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64))
        }
        dataDirField.set(node, dir)
        val mutex = NodeController::class.java.getDeclaredField("walletMutex").apply { isAccessible = true }
            .get(node) as kotlinx.coroutines.sync.Mutex
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            mutex.withLock {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val change = async(Dispatchers.Default) { node.applyPruneMode(NodeStorage.Mode.MINIMAL) }
        delay(200)
        assertFalse("a prune-mode change must wait for the wallet operation", change.isCompleted)
        assertEquals("the prune mode must not change while the wallet lock is held", NodeStorage.Mode.FULL, node.pruneMode())
        assertTrue("the chain must stay while the wallet lock is held", block.isFile)
        release.complete(Unit)
        change.await()
        holder.join()
        assertEquals("the new prune mode must be saved", NodeStorage.Mode.MINIMAL, node.pruneMode())
        assertFalse("the chain is cleared after the wallet operation finishes", block.exists())
    }

    @Test
    fun `a failed prune mode save while running restarts the node and still reports failure`() = runBlocking {
        val realPrefs = prefsField.get(node) as SharedPreferences
        val dataDir = File(context.cacheDir, "prune-ok-run-${System.currentTimeMillis()}").apply { mkdirs() }
        dataDirField.set(node, dataDir)
        prefsField.set(node, FailingPrefs(realPrefs))
        stateFlow.value = NodeController.State(status = NodeController.Status.READY)
        try {
            val failure = runCatching { node.applyPruneMode(NodeStorage.Mode.MINIMAL) }.exceptionOrNull()

            assertTrue("a mode-save failure must be reported: $failure", failure != null)
            assertEquals("the prune mode must stay FULL", NodeStorage.Mode.FULL, node.pruneMode())
        } finally {
            prefsField.set(node, realPrefs)
        }
    }
}
