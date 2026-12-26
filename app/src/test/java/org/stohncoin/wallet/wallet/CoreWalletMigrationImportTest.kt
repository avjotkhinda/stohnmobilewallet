package org.stohncoin.wallet.wallet

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Importing a wallet through Core, and every way it must refuse instead.
 *
 * The happy path already runs through the restore tests; what is untested is the decision not to
 * move a wallet: an unrecognised format, a destination that already exists, a dump that failed or
 * came out empty, a createfromdump that reported success without producing a wallet, and a
 * destination that appeared while the tool was running. In each case the promise is that the source
 * wallet is untouched and no half-migrated file is left at the destination.
 */
class CoreWalletMigrationImportTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** Stands in for Core's wallet tool: answers `info` and reports whatever the test asks for. */
    private class FakeRuntime(private val root: File) : RuntimeBackend {
        var info = RuntimeBackend.ToolResult(0, "Format: sqlite, encrypted with mkey", "")
        /** Result returned for `info` on a network other than this runtime's (mainnet). */
        var infoForOtherNetwork: RuntimeBackend.ToolResult? = null
        var dump = RuntimeBackend.ToolResult(0, "", "")
        var create = RuntimeBackend.ToolResult(0, "", "")
        var dumpBytes: ByteArray? = "dumped keys".toByteArray()
        var createWallet = true
        /** Runs at createfromdump time, for the case where something appears at the destination. */
        var whileCreating: (File) -> Unit = {}
        /** Optional hook that answers `info` from the staged workspace layout instead of [info]. */
        var infoFromWorkspace: ((File) -> RuntimeBackend.ToolResult)? = null

        val commands = mutableListOf<String>()
        val workspaces = mutableListOf<File>()
        var destinationAtCreation: File? = null

        override val dataDir: File = root
        override val rpcPort: Int = 0

        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit

        override fun createWalletToolWorkspace(prefix: String): File =
            File(root, "tool-$prefix-${System.nanoTime()}").apply {
                assertTrue(mkdirs())
                workspaces += this
            }

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult {
            commands += command
            return when (command) {
                "info" -> infoFromWorkspace?.invoke(workspace)
                    ?: if (network != null && network != RuntimeBackend.Network.MAINNET && infoForOtherNetwork != null) infoForOtherNetwork!! else info
                "dump" -> {
                    dumpBytes?.let { bytes -> dumpFile?.writeBytes(bytes) }
                    dump
                }
                "createfromdump" -> {
                    if (createWallet) File(workspace, walletName).writeText("migrated wallet")
                    destinationAtCreation?.let { whileCreating(it) }
                    create
                }
                else -> RuntimeBackend.ToolResult(0, "", "")
            }
        }
    }

    private fun runtime(): FakeRuntime = FakeRuntime(temporaryFolder.newFolder("runtime-${System.nanoTime()}"))

    private fun source(name: String = "wallet.dat"): File =
        File(temporaryFolder.root, name).apply { writeBytes(ByteArray(256) { (it % 251).toByte() }) }

    private fun destination(name: String = "restored-${System.nanoTime()}.dat"): File =
        File(temporaryFolder.root, name)

    private fun import(runtime: FakeRuntime, from: File, to: File): ImportResult =
        runBlocking { CoreWalletMigration(runtime).import(from, to) }

    private fun failure(runtime: FakeRuntime, from: File, to: File): Throwable? =
        runCatching { import(runtime, from, to) }.exceptionOrNull()

    private fun expectRefused(message: String, runtime: FakeRuntime, from: File, to: File) {
        val failure = failure(runtime, from, to)
        assertTrue(
            "expected a refusal containing '$message' but got $failure",
            failure != null && failure.message.orEmpty().contains(message)
        )
        assertFalse("a refused import left a wallet at the destination", to.exists())
    }

    @Test
    fun `a readable wallet is imported and ends up at the destination`() {
        val runtime = runtime()
        val from = source()
        val to = destination()

        val result = import(runtime, from, to)

        assertEquals(to, result.destination)
        assertEquals(-1, result.addressesImported)
        assertTrue(to.isFile)
        assertTrue("the source was modified", from.exists())
        assertEquals(listOf("info", "dump", "createfromdump"), runtime.commands)
    }

    @Test
    fun `an unreadable source is refused before Core is asked anything`() {
        val runtime = runtime()
        val absent = File(temporaryFolder.root, "absent.dat")

        expectRefused("wallet.dat is not readable", runtime, absent, destination())

        assertTrue("the wallet tool ran on an unreadable source", runtime.commands.isEmpty())
    }

    @Test
    fun `a format Core does not recognise stops the import`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(0, "Format: unknown, plain", "")

        expectRefused("Unrecognized wallet database format", runtime, source(), destination())

        assertEquals("the dump ran despite an unknown format", listOf("info"), runtime.commands)
    }

    @Test
    fun `an existing destination is never overwritten`() {
        val to = destination().apply { writeText("a wallet that is already there") }

        val failure = failure(runtime(), source(), to)

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("Migration destination already exists"))
        assertEquals("the existing wallet was overwritten", "a wallet that is already there", to.readText())
    }

    @Test
    fun `a destination whose parent is a file is refused`() {
        val blockedParent = File(temporaryFolder.root, "not-a-directory").apply { writeText("x") }
        val to = File(blockedParent, "restored.dat")

        expectRefused("Migration destination parent is unavailable", runtime(), source(), to)
    }

    @Test
    fun `a failed dump is reported with Core's own error`() {
        val runtime = runtime()
        runtime.dump = RuntimeBackend.ToolResult(1, "", "cannot dump a corrupt wallet")

        expectRefused("wallet dump failed: cannot dump a corrupt wallet", runtime, source(), destination())

        assertEquals("createfromdump ran on a failed dump", listOf("info", "dump"), runtime.commands)
    }

    @Test
    fun `a dump that produced nothing is refused`() {
        val runtime = runtime()
        runtime.dumpBytes = null

        expectRefused("Core produced no wallet dump", runtime, source(), destination())
    }

    @Test
    fun `an empty dump file is refused too`() {
        val runtime = runtime()
        runtime.dumpBytes = ByteArray(0)

        expectRefused("Core produced no wallet dump", runtime, source(), destination())
    }

    @Test
    fun `a failed createfromdump is reported and leaves no wallet behind`() {
        val runtime = runtime()
        runtime.create = RuntimeBackend.ToolResult(1, "boom", "")

        expectRefused("wallet createfromdump failed: boom", runtime, source(), destination())
    }

    @Test
    fun `createfromdump reporting success without a wallet is refused`() {
        val runtime = runtime()
        runtime.createWallet = false

        expectRefused("Core did not create the migrated wallet", runtime, source(), destination())
    }

    @Test
    fun `a wallet appearing at the destination mid-import is refused rather than replaced`() {
        // Something wrote the destination while the tool was running; whatever it is, it is not ours
        // to overwrite, and the import must not claim success.
        val to = destination()
        val runtime = runtime().apply {
            destinationAtCreation = to
            whileCreating = { it.writeText("someone else's wallet") }
        }

        val failure = failure(runtime, source(), to)

        assertTrue(failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("Migration destination was created unexpectedly"))
        assertEquals("the wallet that appeared was overwritten", "someone else's wallet", to.readText())
    }

    @Test
    fun `a Berkeley DB wallet is migrated too`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(0, "Format: Berkeley DB (BDB), encrypted with mkey", "")
        val to = destination()

        import(runtime, source(), to)

        assertTrue(to.isFile)
        assertEquals(listOf("info", "dump", "createfromdump"), runtime.commands)
    }

    @Test
    fun `a failing wallet info is reported instead of being treated as an unknown format`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(1, "", "wallet tool: cannot open file")

        expectRefused("wallet info failed: wallet tool: cannot open file", runtime, source(), destination())
    }

    @Test
    fun `a destination with no directory of its own is refused`() {
        // A bare relative name has no parent to create, so the import cannot know where it would
        // land and must stop before touching the source.
        expectRefused("Migration destination parent is unavailable", runtime(), source(), File("bare-restore.dat"))
    }

    @Test
    fun `a destination the filesystem cannot accept is reported`() {
        // The rename is what installs the wallet; if the filesystem rejects the name the user has to
        // be told instead of being left with a cleared workspace and no wallet.
        val tooLong = File(temporaryFolder.newFolder("long-name"), "w".repeat(300) + ".dat")

        expectRefused("Unable to move migrated wallet into destination", runtime(), source(), tooLong)
    }

    @Test
    fun `an hd seed only wallet is reported as hd`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(0, "Format: sqlite, hdseed present", "")

        val info = runBlocking { CoreWalletMigration(runtime).inspect(source()) }

        assertTrue("an hdseed wallet must be reported as hd", info.hd)
        assertEquals("sqlite", info.format)
    }

    @Test
    fun `a successful import deletes its wallet-tool workspaces and the dump copy`() {
        val runtime = runtime()

        import(runtime, source(), destination())

        assertTrue("the import should have used at least one workspace", runtime.workspaces.isNotEmpty())
        assertTrue(
            "a workspace with the wallet copy or dump survived: ${runtime.workspaces.map { it.name }}",
            runtime.workspaces.none { it.exists() }
        )
    }

    @Test
    fun `a failed import deletes the workspace that held the key-record dump`() {
        // The dump can exist before createfromdump fails; deleting the workspace is the only thing
        // that removes that encrypted key material from disk.
        val runtime = runtime()
        runtime.create = RuntimeBackend.ToolResult(1, "boom", "")

        expectRefused("wallet createfromdump failed: boom", runtime, source(), destination())

        assertTrue("the failed import created no workspace", runtime.workspaces.isNotEmpty())
        assertTrue(
            "a key-record dump survived in a workspace: ${runtime.workspaces.map { it.name }}",
            runtime.workspaces.none { it.exists() }
        )
    }

    @Test
    fun `a wallet created on another network is reported as a network mismatch`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(1, "Failed to load database path '/workspace/wallet.dat'. Data is not in recognized format.", "")
        runtime.infoForOtherNetwork = RuntimeBackend.ToolResult(0, "Wallet info\nFormat: sqlite\n", "")

        val failure = runCatching { runBlocking { CoreWalletMigration(runtime).inspect(source()) } }.exceptionOrNull()

        assertTrue(
            "expected a network mismatch message but got $failure",
            failure != null && failure.message.orEmpty().contains("created on Testnet") &&
                failure.message.orEmpty().contains("configured for Mainnet")
        )
        assertEquals("the tool must be tried on both networks", listOf("info", "info"), runtime.commands)
        assertTrue(
            "a workspace from the mismatch probe survived: ${runtime.workspaces.map { it.name }}",
            runtime.workspaces.none { it.exists() }
        )
    }

    @Test
    fun `a wallet no network accepts reports the original info failure`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(1, "", "Failed to load database path '/workspace/wallet.dat'. Data is not in recognized format.")
        runtime.infoForOtherNetwork = RuntimeBackend.ToolResult(1, "", "Failed to load database path '/workspace/wallet.dat'. Data is not in recognized format.")

        expectRefused("wallet info failed:", runtime, source(), destination())

        val failure = failure(runtime, source(), destination())
        assertTrue(
            "the original Core error must survive: ${failure?.message}",
            failure?.message.orEmpty().contains("not in recognized format")
        )
        assertTrue(
            "a workspace from the mismatch probe survived: ${runtime.workspaces.map { it.name }}",
            runtime.workspaces.none { it.exists() }
        )
    }

    @Test
    fun `a single-file SQLite wallet is staged as a wallet directory`() {
        // Core v3.2's wallet tool only recognises SQLite wallets as a directory named `wallet.dat`
        // that contains `wallet.dat`. A single SQLite file (a backupwallet copy, or a copied
        // wallet.dat) fails `info` with "Data is not in recognized format" when staged flat.
        val sqliteSource = File(temporaryFolder.root, "new testable.dat").apply {
            writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(240))
        }
        val runtime = runtime().apply {
            infoFromWorkspace = { workspace ->
                val staged = File(workspace, "wallet.dat")
                val inner = File(staged, "wallet.dat")
                if (staged.isDirectory && inner.isFile) {
                    RuntimeBackend.ToolResult(0, "Wallet info\nFormat: sqlite\n", "")
                } else {
                    RuntimeBackend.ToolResult(1, "Failed to load database path '/workspace/wallet.dat'. Data is not in recognized format.", "")
                }
            }
        }
        val to = destination()

        import(runtime, sqliteSource, to)

        assertTrue(to.isFile)
        assertEquals(listOf("info", "dump", "createfromdump"), runtime.commands)
    }

    @Test
    fun `a single Berkeley DB wallet is still staged as a flat file`() {
        // A BDB wallet file is recognised flat, and wrapping it would break it.
        val bdbSource = File(temporaryFolder.root, "legacy.dat").apply {
            writeBytes(ByteArray(256) { (it % 251).toByte() })
        }
        val runtime = runtime().apply {
            infoFromWorkspace = { workspace ->
                val staged = File(workspace, "wallet.dat")
                if (staged.isFile) {
                    RuntimeBackend.ToolResult(0, "Wallet info\nFormat: bdb\n", "")
                } else {
                    RuntimeBackend.ToolResult(1, "Failed to load database path '/workspace/wallet.dat'. Path does not exist.", "")
                }
            }
        }

        import(runtime, bdbSource, destination())

        assertEquals(listOf("info", "dump", "createfromdump"), runtime.commands)
    }

    @Test
    fun `a failed inspect deletes its wallet copy workspace`() {
        val runtime = runtime()
        runtime.info = RuntimeBackend.ToolResult(1, "", "wallet tool: cannot open file")

        val failure = runCatching { runBlocking { CoreWalletMigration(runtime).inspect(source()) } }.exceptionOrNull()

        assertTrue(failure!!.message.orEmpty().contains("wallet info failed"))
        assertTrue("inspect created no workspace", runtime.workspaces.isNotEmpty())
        assertTrue(
            "the copied wallet survived a failed inspect: ${runtime.workspaces.map { it.name }}",
            runtime.workspaces.none { it.exists() }
        )
    }
}
