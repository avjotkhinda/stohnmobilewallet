package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.ReceiveAddressBook
import org.stohncoin.wallet.wallet.ReceiveAddressRecord
import org.stohncoin.wallet.wallet.WalletBackupManager

/**
 * A backup restore through the controller must put the saved receive address list into the
 * restored wallet's own list, so the addresses remain visible after recovery.
 */
@RunWith(RobolectricTestRunner::class)
class ReceiveAddressRestoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var node: NodeController
    private lateinit var backendField: java.lang.reflect.Field
    private lateinit var activeWalletField: java.lang.reflect.Field
    private var previousBackend: RuntimeBackend? = null
    private var previousWallet: Any? = null

    private class FakeBackupNode(private val root: File) : RuntimeBackend {
        override val dataDir: File = root
        override val rpcPort: Int = 0
        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit

        override fun createWalletToolWorkspace(prefix: String): File =
            File(root, "tool-$prefix-${System.nanoTime()}").apply { mkdirs() }

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult {
            when (command) {
                "info" -> return RuntimeBackend.ToolResult(0, "Format: sqlite, encrypted with mkey", "")
                "dump" -> dumpFile?.writeText("dumped keys")
                "createfromdump" -> File(workspace, walletName).writeText("migrated wallet")
            }
            return RuntimeBackend.ToolResult(0, "", "")
        }

        override suspend fun rpcCall(method: String, params: JSONArray, walletName: String?, readTimeoutMillis: Int): JSONObject =
            JSONObject()

        override suspend fun rpcString(method: String, params: JSONArray, walletName: String?): String = ""

        override suspend fun rpcArray(method: String, params: JSONArray, walletName: String?): JSONArray =
            JSONArray()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        node = NodeController.get(context)
        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        activeWalletField = NodeController::class.java.getDeclaredField("activeWalletName").apply { isAccessible = true }
        previousBackend = backendField.get(node) as RuntimeBackend?
        previousWallet = activeWalletField.get(node)
    }

    @After
    fun tearDown() {
        backendField.set(node, previousBackend)
        activeWalletField.set(node, previousWallet)
    }

    @Test
    fun `restore puts the backup receive address list into the restored wallet list`() = runBlocking {
        val fake = FakeBackupNode(temporaryFolder.newFolder("runtime"))
        backendField.set(node, fake)
        activeWalletField.set(node, "stohn-wallet")
        val password = "correct horse battery staple"
        val records = listOf(
            ReceiveAddressRecord("SaddrRestoredOne", 111L),
            ReceiveAddressRecord("SaddrRestoredTwo", 222L)
        )
        val snapshot = temporaryFolder.newFile("wallet.dat").apply {
            writeBytes(ByteArray(256) { (it % 251).toByte() })
        }
        val backup = File(temporaryFolder.root, "restore.stohnbackup")
        val backupFiles = temporaryFolder.newFolder("files")
        WalletBackupManager(
            temporaryFolder.newFolder("cache"),
            backupFiles,
            fake,
            receiveAddresses = { records },
            addressBookDir = { walletName ->
                org.stohncoin.wallet.wallet.AddressBook.scopedDir(backupFiles, "MAINNET", walletName)
            },
            addressBookKey = { null }
        ).packageMigrationSnapshot(
            snapshot,
            backup,
            password.toCharArray(),
            "stohn-wallet",
            1234L
        )
        val destination = File(temporaryFolder.root, "restored-wallet")

        val result = node.restoreWalletBackup(
            backup,
            password.toCharArray(),
            destination,
            RuntimeBackend.Network.MAINNET
        )

        assertTrue("the restored wallet must be loaded", result.walletLoaded)
        assertTrue("the saved address list must be restored", result.receiveAddressesRestored)
        val saved = ReceiveAddressBook(
            prefs,
            ReceiveAddressBook.key(node.network().name, destination.name)
        ).all()
        assertEquals(
            "the restored wallet must keep the backup address list",
            listOf("SaddrRestoredOne", "SaddrRestoredTwo"),
            saved.map { it.address }
        )
        assertEquals(
            listOf(
                NodeController.ReceiveAddressSummary("SaddrRestoredOne", 0L, current = false),
                NodeController.ReceiveAddressSummary("SaddrRestoredTwo", 0L, current = true)
            ),
            node.receiveAddresses()
        )
    }

    @Test
    fun `restore succeeds when the active network still matches the expected network`() = runBlocking {
        val fake = FakeBackupNode(temporaryFolder.newFolder("runtime"))
        backendField.set(node, fake)
        node.applyNetwork(RuntimeBackend.Network.TESTNET)
        activeWalletField.set(node, "stohn-wallet")
        val password = "correct horse battery staple"
        val snapshot = temporaryFolder.newFile("wallet.dat").apply {
            writeBytes(ByteArray(256) { (it % 251).toByte() })
        }
        val backup = File(temporaryFolder.root, "testnet-restore.stohnbackup")
        val backupFiles = temporaryFolder.newFolder("files")
        WalletBackupManager(
            temporaryFolder.newFolder("cache"),
            backupFiles,
            fake,
            receiveAddresses = { emptyList() },
            addressBookDir = { walletName ->
                org.stohncoin.wallet.wallet.AddressBook.scopedDir(backupFiles, "TESTNET", walletName)
            },
            addressBookKey = { null }
        ).packageMigrationSnapshot(
            snapshot,
            backup,
            password.toCharArray(),
            "stohn-wallet",
            1234L
        )
        val destination = File(temporaryFolder.root, "restored-testnet-wallet")

        val result = node.restoreWalletBackup(
            backup,
            password.toCharArray(),
            destination,
            RuntimeBackend.Network.TESTNET
        )

        assertTrue("the restored wallet must be loaded", result.walletLoaded)
        assertTrue("the restored wallet must be installed", destination.exists())
    }

    @Test
    fun `restore is refused when the active network changed after selection`() = runBlocking {
        val fake = FakeBackupNode(temporaryFolder.newFolder("runtime"))
        backendField.set(node, fake)
        activeWalletField.set(node, "stohn-wallet")
        val backup = temporaryFolder.newFile("selected-on-testnet.stohnbackup").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val destination = File(temporaryFolder.root, "restored-wallet")
        val password = "password".toCharArray()

        val failure = runCatching {
            node.restoreWalletBackup(
                backup,
                password,
                destination,
                RuntimeBackend.Network.TESTNET
            )
        }.exceptionOrNull()

        assertTrue("the restore must be refused: $failure", failure != null)
        assertTrue("the refused restore must wipe the password", password.all { it == '\u0000' })
        assertTrue(
            "the failure must name the network change: $failure",
            failure!!.message.orEmpty().contains("network changed")
        )
        assertTrue("no wallet may be installed", !destination.exists())
    }
}
