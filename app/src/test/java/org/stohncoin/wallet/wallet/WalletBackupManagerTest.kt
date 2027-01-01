package org.stohncoin.wallet.wallet

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Covers the backup and restore paths end to end on the JVM: a real container is written by the
 * manager and read back by the manager, with only Core's wallet tool faked out.
 */
class WalletBackupManagerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val password = "correct horse battery staple"

    /** Answers wallet-tool calls the way Core does, writing the files the migration expects. */
    private class FakeRuntime(private val workspaceRoot: File) : RuntimeBackend {
        data class ToolCall(
            val walletName: String,
            val command: String,
            val dumpFile: File?,
            val walletFormat: String?
        )

        val toolCalls = mutableListOf<ToolCall>()
        private val snapshots = mutableListOf<Pair<String, String?>>()
        var snapshotBytes: ByteArray = ByteArray(256) { (it % 251).toByte() }
        var walletToolResult: (ToolCall) -> RuntimeBackend.ToolResult = { RuntimeBackend.ToolResult(0, "", "") }
        var networkAwareToolResult: ((ToolCall, RuntimeBackend.Network?) -> RuntimeBackend.ToolResult)? = null
        var snapshotFailure: Throwable? = null

        val requestedSnapshots: List<Pair<String, String?>> get() = snapshots

        override val dataDir: File = workspaceRoot
        override val rpcPort: Int = 0

        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit

        override fun createWalletToolWorkspace(prefix: String): File =
            File(workspaceRoot, "tool-$prefix-${System.nanoTime()}").apply { assertTrue(mkdirs()) }

        override suspend fun backupWalletSnapshot(snapshotName: String, walletName: String?): File {
            snapshotFailure?.let { throw it }
            snapshots += snapshotName to walletName
            return File(workspaceRoot, "snapshot-$snapshotName.dat").apply {
                writeBytes(snapshotBytes)
            }
        }

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult {
            val call = ToolCall(walletName, command, dumpFile, walletFormat)
            toolCalls += call
            networkAwareToolResult?.let { return it(call, network) }
            when (command) {
                "info" -> return RuntimeBackend.ToolResult(0, "Format: sqlite, encrypted with mkey", "")
                "dump" -> dumpFile?.writeText("dumped keys")
                "createfromdump" -> File(workspace, walletName).writeText("migrated wallet")
            }
            return walletToolResult(call)
        }
    }

    private fun manager(runtime: RuntimeBackend): WalletBackupManager =
        newManager(cacheDir(), filesDir(), runtime)

    /** A real AES key stands in for the Android Keystore, which no JVM test can reach. */
    private val addressBookKey: javax.crypto.SecretKey =
        javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun scopedAddressBookDir(
        files: File,
        network: String = "MAINNET"
    ): (String) -> File = { walletName ->
        AddressBook.scopedDir(files, network, walletName)
    }

    private fun newManager(
        cache: File,
        files: File,
        runtime: RuntimeBackend,
        receiveAddresses: () -> List<ReceiveAddressRecord> = { emptyList() },
        restoreReceiveAddresses: (String, List<ReceiveAddressRecord>) -> Boolean = { _, _ -> true }
    ): WalletBackupManager =
        WalletBackupManager(
            cache,
            files,
            runtime,
            receiveAddresses,
            restoreReceiveAddresses,
            scopedAddressBookDir(files)
        ) { addressBookKey }

    private fun cacheDir(): File = temporaryFolder.newFolder("cache-${System.nanoTime()}")

    private fun filesDir(): File = temporaryFolder.newFolder("files-${System.nanoTime()}")

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun snapshot(name: String = "wallet.dat"): File =
        temporaryFolder.newFile(name).apply { writeBytes(ByteArray(200) { (it % 97).toByte() }) }

    private fun saveLabels(
        filesDir: File,
        labels: List<AddressBookLabel>,
        walletName: String = "stohn-wallet"
    ) {
        val dir = AddressBook.scopedDir(filesDir, "MAINNET", walletName)
        AddressBook.save(dir, labels, plaintextOk = true)
    }

    private fun loadLabels(
        filesDir: File,
        walletName: String = "stohn-wallet"
    ): List<AddressBookLabel> =
        AddressBook.load(AddressBook.scopedDir(filesDir, "MAINNET", walletName), addressBookKey).labels

    /** Builds a container the way a backup does, so restore has something real to open. */
    private fun backupFile(name: String = "backup.stohnbackup"): File {
        val destination = File(temporaryFolder.root, name)
        manager(FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), destination, password.toCharArray(), "stohn-wallet", 1000L)
        return destination
    }

    // ---- packaging -----------------------------------------------------------------------

    @Test
    fun `packaging writes an encrypted container that reads back as the same wallet`() {
        val source = snapshot()
        val destination = File(temporaryFolder.root, "backup.stohnbackup")
        val filesDir = filesDir()
        saveLabels(filesDir, listOf(AddressBookLabel("SaddrAlice", "Alice")))

        val result = newManager(cacheDir(), filesDir, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(source, destination, password.toCharArray(), "stohn-wallet", 1000L)

        assertEquals(destination, result.file)
        assertEquals(sha256(destination), result.sha256)
        val plaintext = File(temporaryFolder.root, "roundtrip.snapshot")
        BackupCrypto.decrypt(destination, plaintext, password.toCharArray())
        val wallet = File(temporaryFolder.root, "roundtrip-wallet.dat")
        val contents = BackupContainer.restore(plaintext, wallet, 1024 * 1024)

        assertEquals("stohn-wallet", contents.manifest.walletName)
        assertEquals(1000L, contents.manifest.creationHeight)
        assertEquals("the manifest must pin the wallet it describes", sha256(source), contents.walletSha256)
        assertEquals(listOf(AddressBookLabel("SaddrAlice", "Alice")), contents.labels)
        assertEquals(source.readBytes().toList(), wallet.readBytes().toList())
    }

    @Test
    fun `packaging records the app version the backup was taken with`() {
        val destination = File(temporaryFolder.root, "versioned.stohnbackup")
        newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), destination, password.toCharArray(), "stohn-wallet", 7L)

        val plaintext = File(temporaryFolder.root, "versioned.snapshot")
        BackupCrypto.decrypt(destination, plaintext, password.toCharArray())
        val contents = BackupContainer.restore(plaintext, File(temporaryFolder.root, "v-wallet.dat"), 1024 * 1024)

        // The build suffix is deliberately dropped: a manifest records a plain version number.
        assertEquals(
            BackupManifest.normalizeVersion(org.stohncoin.wallet.runtime.RuntimeManifest.APP_VERSION),
            contents.manifest.appVersion
        )
        assertTrue("the manifest must not carry the -fullmode build suffix", contents.manifest.appVersion?.contains("-") != true)
    }

    @Test
    fun `packaging omits labels when the address book does not exist`() {
        val destination = File(temporaryFolder.root, "no-labels.stohnbackup")

        newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), destination, password.toCharArray(), "stohn-wallet", 1L)

        val plaintext = File(temporaryFolder.root, "no-labels.snapshot")
        BackupCrypto.decrypt(destination, plaintext, password.toCharArray())
        val contents = BackupContainer.restore(plaintext, File(temporaryFolder.root, "nl-wallet.dat"), 1024 * 1024)

        assertTrue(contents.labels.isEmpty())
    }

    @Test
    fun `a failed packaging removes the plaintext staging directory and leaves no partial backup`() {
        // The parent exists but is a regular file, so encryption cannot create its temporary file.
        // The failure happens after the staging archive was built, which is the window the cleanup
        // must cover.
        val cacheDir = cacheDir()
        val blockedParent = temporaryFolder.newFile("blocked-parent")
        val destination = File(blockedParent, "failed.stohnbackup")
        val captured = password.toCharArray()

        val failure = runCatching {
            newManager(cacheDir, filesDir(), FakeRuntime(temporaryFolder.root)).packageMigrationSnapshot(
                snapshot(),
                destination,
                captured,
                "stohn-wallet",
                1L
            )
        }.exceptionOrNull()

        assertNotNull("packaging into a file path was unexpectedly accepted", failure)
        assertTrue("the plaintext staging directory survived a failed packaging", cacheDir.listFiles().isNullOrEmpty())
        assertFalse("a failed packaging left a backup behind", destination.exists())
        assertTrue("the password must be wiped on failure", captured.all { it == '\u0000' })
    }

    @Test
    fun `the password is wiped when a packaging or restore check fails before work starts`() {
        val manager = newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))
        val source = snapshot("package-check.dat")
        val packageChars = password.toCharArray()
        val packaging = runCatching {
            manager.packageMigrationSnapshot(source, source, packageChars, "stohn-wallet", 1L)
        }.exceptionOrNull()
        assertNotNull("packaging the snapshot onto itself must fail", packaging)
        assertTrue("packaging must wipe the password on an early check", packageChars.all { it == '\u0000' })

        val backup = backupFile("validation.stohnbackup")
        val restoreChars = password.toCharArray()
        val existing = temporaryFolder.newFile("existing-wallet.dat")
        val restore = runCatching {
            runBlocking { manager.restoreCoreBackup(backup, restoreChars, existing) }
        }.exceptionOrNull()
        assertNotNull("restoring over an existing wallet must fail", restore)
        assertTrue("restore must wipe the password on an early check", restoreChars.all { it == '\u0000' })
    }

    @Test
    fun `packaging leaves no plaintext behind and wipes the password`() {
        val cacheDir = cacheDir()
        val captured = password.toCharArray()

        newManager(cacheDir, filesDir(), FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), File(temporaryFolder.root, "clean.stohnbackup"), captured, "stohn-wallet", 1L)

        assertTrue("the plaintext archive must not survive packaging", cacheDir.listFiles().isNullOrEmpty())
        assertTrue("the password must be wiped", captured.all { it == '\u0000' })
    }

    @Test
    fun `packaging refuses a missing snapshot, an empty password or a destination that is the snapshot`() {
        val source = snapshot()
        val manager = newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))

        expectFailure("Backup snapshot does not exist") {
            manager.packageMigrationSnapshot(
                File(temporaryFolder.root, "absent.dat"),
                File(temporaryFolder.root, "x.stohnbackup"),
                password.toCharArray(),
                "stohn-wallet",
                1L
            )
        }
        expectFailure("Backup password is required") {
            manager.packageMigrationSnapshot(source, File(temporaryFolder.root, "x.stohnbackup"), CharArray(0), "stohn-wallet", 1L)
        }
        expectFailure("Backup destination must differ from the source snapshot") {
            manager.packageMigrationSnapshot(source, source, password.toCharArray(), "stohn-wallet", 1L)
        }
        expectFailure("Backup destination directory does not exist") {
            manager.packageMigrationSnapshot(
                source,
                File(temporaryFolder.root, "missing-dir/deep/x.stohnbackup"),
                password.toCharArray(),
                "stohn-wallet",
                1L
            )
        }
    }

    @Test
    fun `the container cannot be opened without the password it was written with`() {
        val destination = backupFile("locked.stohnbackup")

        val failure = runCatching {
            BackupCrypto.decrypt(destination, File(temporaryFolder.root, "out.snapshot"), "not the password".toCharArray())
        }.exceptionOrNull()

        assertNotNull("a wrong password must not decrypt the container", failure)
    }

    // ---- createCoreBackup ----------------------------------------------------------------

    @Test
    fun `createCoreBackup asks for a fresh snapshot and deletes it afterwards`() = runBlocking {
        val runtime = FakeRuntime(temporaryFolder.root)
        val destination = File(temporaryFolder.root, "created.stohnbackup")
        val manager = newManager(cacheDir(), filesDir(), runtime)

        val result = manager.createCoreBackup(destination, password.toCharArray(), "stohn-wallet", 4242L)

        assertEquals(destination, result.file)
        assertTrue(result.file.isFile)
        val (snapshotName, walletName) = runtime.requestedSnapshots.single()
        assertEquals("stohn-wallet", walletName)
        assertTrue("the snapshot name must be an opaque token", snapshotName.matches(Regex("[0-9a-f]{32}")))
        assertFalse(
            "the raw Core snapshot must not be left on disk",
            File(temporaryFolder.root, "snapshot-$snapshotName.dat").exists()
        )
    }

    @Test
    fun `createCoreBackup deletes the snapshot even when packaging fails`() = runBlocking {
        val runtime = FakeRuntime(temporaryFolder.root)
        val manager = newManager(cacheDir(), filesDir(), runtime)
        val unwritable = File(temporaryFolder.root, "no-such-dir/backup.stohnbackup")

        runCatching { manager.createCoreBackup(unwritable, password.toCharArray(), "stohn-wallet", 1L) }
            .onSuccess { error("packaging into a missing directory was unexpectedly accepted") }

        val snapshotName = runtime.requestedSnapshots.single().first
        assertFalse(File(temporaryFolder.root, "snapshot-$snapshotName.dat").exists())
    }

    @Test
    fun `createCoreBackup validates its arguments before touching the runtime`() = runBlocking {
        val runtime = FakeRuntime(temporaryFolder.root)
        val manager = newManager(cacheDir(), filesDir(), runtime)
        val destination = File(temporaryFolder.root, "never.stohnbackup")

        expectFailure("Backup password is required") {
            runBlocking { manager.createCoreBackup(destination, CharArray(0), "stohn-wallet", 1L) }
        }
        expectFailure("Wallet name is required") {
            runBlocking { manager.createCoreBackup(destination, password.toCharArray(), "  ", 1L) }
        }
        expectFailure("Creation height cannot be negative") {
            runBlocking { manager.createCoreBackup(destination, password.toCharArray(), "stohn-wallet", -1L) }
        }
        assertTrue("no snapshot should be requested for a rejected call", runtime.requestedSnapshots.isEmpty())
    }

    // ---- restoreCoreBackup ---------------------------------------------------------------

    @Test
    fun `restoreCoreBackup imports the wallet and reports the manifest it carried`() = runBlocking {
        val backup = backupFile("restore-me.stohnbackup")
        val runtime = FakeRuntime(temporaryFolder.root)
        val filesDir = filesDir()
        val destination = File(temporaryFolder.root, "restored-wallet.dat")

        val result = newManager(cacheDir(), filesDir, runtime)
            .restoreCoreBackup(backup, password.toCharArray(), destination)

        assertEquals(destination, result.import.destination)
        assertTrue(result.import.destination.isFile)
        assertEquals(-1, result.import.addressesImported)
        assertEquals("stohn-wallet", result.manifest.walletName)
        assertEquals(1000L, result.manifest.creationHeight)
        assertEquals(listOf("info", "dump", "createfromdump"), runtime.toolCalls.map { it.command })
        assertEquals("Core must be asked for a modern wallet", "sqlite", runtime.toolCalls.last().walletFormat)
    }

    @Test
    fun `restoreCoreBackup brings the address book back and keeps labels saved since the backup`() {
        val filesDir = filesDir()
        val destination = File(temporaryFolder.root, "restored-labels.dat")
        saveLabels(
            filesDir,
            listOf(
                AddressBookLabel("SaddrOld", "Saved after the backup"),
                AddressBookLabel("SaddrAlice", "Stale name")
            ),
            destination.name
        )
        val backup = File(temporaryFolder.root, "labels.stohnbackup")
        val packingFiles = filesDir()
        saveLabels(packingFiles, listOf(AddressBookLabel("SaddrAlice", "Alice"), AddressBookLabel("SaddrBob", "Bob")))
        newManager(cacheDir(), packingFiles, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "stohn-wallet", 1L)

        val result = runBlocking {
            newManager(cacheDir(), filesDir, FakeRuntime(temporaryFolder.root))
                .restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertTrue("a keyed restore must report its labels as applied", result.labelsRestored)
        val restored = loadLabels(filesDir, destination.name).associate { it.raw to it.label }
        assertEquals("Saved after the backup", restored["SaddrOld"])
        assertEquals("the backup wins for an address it contains", "Alice", restored["SaddrAlice"])
        assertEquals("Bob", restored["SaddrBob"])
    }

    @Test
    fun `a scoped backup and restore use only the wallet's own address book`() {
        val files = filesDir()
        AddressBook.save(
            AddressBook.scopedDir(files, "MAINNET", "wallet-a"),
            listOf(AddressBookLabel("SaddrA", "Alice")),
            plaintextOk = true
        )
        val backup = File(temporaryFolder.root, "scoped.stohnbackup")
        newManager(cacheDir(), files, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "wallet-a", 1L)

        val destination = File(temporaryFolder.root, "restored-wallet-b")
        val result = runBlocking {
            newManager(cacheDir(), files, FakeRuntime(temporaryFolder.root))
                .restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertTrue(result.labelsRestored)
        assertEquals(
            listOf(AddressBookLabel("SaddrA", "Alice")),
            AddressBook.load(AddressBook.scopedDir(files, "MAINNET", destination.name), addressBookKey).labels
        )
        assertEquals(
            "wallet-a's own book stays unchanged",
            listOf(AddressBookLabel("SaddrA", "Alice")),
            AddressBook.load(AddressBook.scopedDir(files, "MAINNET", "wallet-a"), addressBookKey).labels
        )
    }

    @Test
    fun `backup carries the saved receive address list and restore returns it`() {
        val records = listOf(
            ReceiveAddressRecord("SaddrReceive1", 111L),
            ReceiveAddressRecord("SaddrReceive2", 222L)
        )
        val backup = File(temporaryFolder.root, "addresses.stohnbackup")
        newManager(
            cacheDir(),
            filesDir(),
            FakeRuntime(temporaryFolder.root),
            receiveAddresses = { records }
        ).packageMigrationSnapshot(
            snapshot(),
            backup,
            password.toCharArray(),
            "stohn-wallet",
            1L
        )
        var restoredFor: String? = null
        var restoredRecords: List<ReceiveAddressRecord>? = null
        val destination = File(temporaryFolder.root, "restored-addresses.dat")

        val result = runBlocking {
            newManager(
                cacheDir(),
                filesDir(),
                FakeRuntime(temporaryFolder.root),
                restoreReceiveAddresses = { name, saved ->
                    restoredFor = name
                    restoredRecords = saved
                    true
                }
            ).restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertEquals(destination.name, restoredFor)
        assertEquals(records, restoredRecords)
        assertEquals(records, result.receiveAddresses)
        assertTrue("the restored address list must be reported as applied", result.receiveAddressesRestored)
    }

    @Test
    fun `restore reports a failed receive address write without failing the wallet`() {
        val records = listOf(ReceiveAddressRecord("SaddrReceive1", 111L))
        val backup = File(temporaryFolder.root, "addresses-fail.stohnbackup")
        newManager(
            cacheDir(),
            filesDir(),
            FakeRuntime(temporaryFolder.root),
            receiveAddresses = { records }
        ).packageMigrationSnapshot(
            snapshot(),
            backup,
            password.toCharArray(),
            "stohn-wallet",
            1L
        )
        val destination = File(temporaryFolder.root, "restored-addresses-fail.dat")

        val result = runBlocking {
            newManager(
                cacheDir(),
                filesDir(),
                FakeRuntime(temporaryFolder.root),
                restoreReceiveAddresses = { _, _ -> error("write failed") }
            ).restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertTrue("the wallet import must still count as done", destination.isFile)
        assertFalse("a failed address-list write must be reported", result.receiveAddressesRestored)
        assertEquals(records, result.receiveAddresses)
    }

    @Test
    fun `restoreCoreBackup leaves the address book alone when the backup has no labels`() {
        val filesDir = filesDir()
        saveLabels(filesDir, listOf(AddressBookLabel("SaddrOld", "Kept")))
        val backup = File(temporaryFolder.root, "plain.stohnbackup")
        newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "stohn-wallet", 1L)

        runBlocking {
            newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))
                .restoreCoreBackup(backup, password.toCharArray(), File(temporaryFolder.root, "restored-plain.dat"))
        }

        assertEquals(listOf(AddressBookLabel("SaddrOld", "Kept")), loadLabels(filesDir))
    }

    @Test
    fun `restoreCoreBackup still installs the wallet when no address-book key is available`() {
        // The import has already run when the labels are written, so a missing Keystore key may
        // cost the names but must never turn a finished import into a reported failure.
        val filesDir = filesDir()
        val packingFiles = filesDir()
        saveLabels(packingFiles, listOf(AddressBookLabel("SaddrAlice", "Alice")))
        val backup = File(temporaryFolder.root, "labels-nokey.stohnbackup")
        newManager(cacheDir(), packingFiles, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "stohn-wallet", 1L)
        val destination = File(temporaryFolder.root, "restored-nokey.dat")

        val result = runBlocking {
            WalletBackupManager(
                cacheDir(),
                filesDir,
                FakeRuntime(temporaryFolder.root),
                addressBookDir = scopedAddressBookDir(filesDir),
                addressBookKey = { null }
            ).restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertEquals("the wallet import must count as done", destination, result.import.destination)
        assertTrue(destination.isFile)
        assertFalse("labels that could not be written must be reported", result.labelsRestored)
        assertFalse(
            "a book must never be written in plaintext when the key is unavailable",
            File(AddressBook.scopedDir(filesDir, "MAINNET", destination.name), "labels.json").exists()
        )
    }

    @Test
    fun `restoreCoreBackup still installs the wallet when the address-book key provider throws`() {
        // A Keystore failure can surface as an exception, not just a null key. It happens after the
        // import, so it must be reported as missing labels, never as a failed restore.
        val filesDir = filesDir()
        val packingFiles = filesDir()
        saveLabels(packingFiles, listOf(AddressBookLabel("SaddrAlice", "Alice")))
        val backup = File(temporaryFolder.root, "labels-keythrows.stohnbackup")
        newManager(cacheDir(), packingFiles, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "stohn-wallet", 1L)
        val destination = File(temporaryFolder.root, "restored-keythrows.dat")

        val result = runBlocking {
            WalletBackupManager(
                cacheDir(),
                filesDir,
                FakeRuntime(temporaryFolder.root),
                addressBookDir = scopedAddressBookDir(filesDir),
                addressBookKey = { throw IllegalStateException("Keystore unavailable") }
            ).restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertEquals("the wallet import must count as done", destination, result.import.destination)
        assertTrue(destination.isFile)
        assertFalse("a thrown key failure must be reported as missing labels", result.labelsRestored)
        assertFalse(
            "a book must never be written in plaintext when the key is unavailable",
            File(AddressBook.scopedDir(filesDir, "MAINNET", destination.name), "labels.json").exists()
        )
    }

    @Test
    fun `restoreCoreBackup keeps an existing encrypted book when no key is available`() {
        val filesDir = filesDir()
        val destination = File(temporaryFolder.root, "restored-nokey-keep.dat")
        val destinationDir = AddressBook.scopedDir(filesDir, "MAINNET", destination.name)
        AddressBook.save(destinationDir, listOf(AddressBookLabel("SaddrKeep", "Keep")), addressBookKey)
        val book = File(destinationDir, "labels.json")
        val before = book.readBytes().toList()

        val packingFiles = filesDir()
        saveLabels(packingFiles, listOf(AddressBookLabel("SaddrAlice", "Alice")))
        val backup = File(temporaryFolder.root, "labels-nokey-keep.stohnbackup")
        // The packing side gets its own plaintext book, so the encrypted one under test is untouched.
        newManager(cacheDir(), packingFiles, FakeRuntime(temporaryFolder.root))
            .packageMigrationSnapshot(snapshot(), backup, password.toCharArray(), "stohn-wallet", 1L)

        val result = runBlocking {
            WalletBackupManager(
                cacheDir(),
                filesDir,
                FakeRuntime(temporaryFolder.root),
                addressBookDir = scopedAddressBookDir(filesDir),
                addressBookKey = { null }
            ).restoreCoreBackup(backup, password.toCharArray(), destination)
        }

        assertFalse(result.labelsRestored)
        assertEquals("the readable book must survive a failed label write", before, book.readBytes().toList())
        assertEquals(listOf(AddressBookLabel("SaddrKeep", "Keep")), loadLabels(filesDir, destination.name))
    }

    @Test
    fun `restoreCoreBackup cleans up its temporary files and wipes the password`() {
        val backup = backupFile("cleanup.stohnbackup")
        val cacheDir = cacheDir()
        val captured = password.toCharArray()

        runBlocking {
            newManager(cacheDir, filesDir(), FakeRuntime(temporaryFolder.root))
                .restoreCoreBackup(backup, captured, File(temporaryFolder.root, "restored-clean.dat"))
        }

        assertTrue("decrypted plaintext must not survive the restore", cacheDir.listFiles().isNullOrEmpty())
        assertTrue("the password must be wiped", captured.all { it == '\u0000' })
    }

    @Test
    fun `restoreCoreBackup cleans up temporary files when the password is wrong`() {
        val backup = backupFile("wrong-restore-pass.stohnbackup")
        val cacheDir = cacheDir()
        val captured = "not the backup password".toCharArray()
        val destination = File(temporaryFolder.root, "restored-wrong-pass.dat")

        val failure = runCatching {
            runBlocking {
                newManager(cacheDir, filesDir(), FakeRuntime(temporaryFolder.root))
                    .restoreCoreBackup(backup, captured, destination)
            }
        }.exceptionOrNull()

        assertNotNull("a wrong restore password was unexpectedly accepted", failure)
        assertTrue("decrypted temporary files survived a failed restore", cacheDir.listFiles().isNullOrEmpty())
        assertFalse("a failed restore left a wallet at the destination", destination.exists())
        assertTrue("the password must be wiped on failure", captured.all { it == '\u0000' })
    }

    @Test
    fun `restoreCoreBackup wipes the password and cleans up when Core rejects the wallet`() {
        val backup = backupFile("rejected.stohnbackup")
        val cacheDir = cacheDir()
        val captured = password.toCharArray()
        val runtime = FakeRuntime(temporaryFolder.root)
        runtime.walletToolResult = { RuntimeBackend.ToolResult(1, "", "wallet dump failed") }

        val failure = runCatching {
            runBlocking {
                newManager(cacheDir, filesDir(), runtime)
                    .restoreCoreBackup(backup, captured, File(temporaryFolder.root, "restored-rejected.dat"))
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("wallet dump failed"))
        assertTrue(captured.all { it == '\u0000' })
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `restoreCoreBackup refuses a container whose wallet does not match its checksum`() {
        val archive = temporaryFolder.newFile("tampered.zip")
        val wallet = ByteArray(64) { it.toByte() }
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_WALLET))
            zip.write(wallet)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_MANIFEST))
            zip.write(BackupManifest.render("0.28.2", "stohn-wallet", 1L, "0".repeat(64)).toByteArray())
            zip.closeEntry()
        }
        val backup = File(temporaryFolder.root, "tampered.stohnbackup")
        BackupCrypto.encrypt(archive, backup, password.toCharArray())
        val destination = File(temporaryFolder.root, "tampered-restore.dat")
        val cacheDir = cacheDir()

        expectFailure("Backup wallet checksum mismatch") {
            runBlocking {
                newManager(cacheDir, filesDir(), FakeRuntime(temporaryFolder.root))
                    .restoreCoreBackup(backup, password.toCharArray(), destination)
            }
        }
        assertFalse("a rejected backup must not leave a wallet behind", destination.exists())
        assertTrue("a rejected backup left decrypted temporary files in cache", cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `restoreCoreBackup refuses a wallet created on another network`() {
        val backup = backupFile()
        val destination = File(temporaryFolder.root, "network-mismatch.dat")
        val cacheDir = cacheDir()
        val runtime = FakeRuntime(temporaryFolder.root)
        runtime.networkAwareToolResult = { call, network ->
            if (call.command == "info") {
                if (network == RuntimeBackend.Network.MAINNET) {
                    RuntimeBackend.ToolResult(1, "", "Failed to load database path '/workspace/wallet.dat'. Data is not in recognized format.")
                } else {
                    RuntimeBackend.ToolResult(0, "Wallet info\nFormat: sqlite\n", "")
                }
            } else {
                RuntimeBackend.ToolResult(0, "", "")
            }
        }

        val failure = runCatching {
            runBlocking { newManager(cacheDir, filesDir(), runtime).restoreCoreBackup(backup, password.toCharArray(), destination) }
        }.exceptionOrNull()

        assertTrue(
            "expected a network mismatch message but got $failure",
            failure != null && failure.message.orEmpty().contains("created on Testnet") &&
                failure.message.orEmpty().contains("configured for Mainnet")
        )
        assertFalse("a rejected backup must not leave a wallet behind", destination.exists())
        assertTrue("a rejected backup left decrypted temporary files in cache", cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `restoreCoreBackup validates its arguments before reading the container`() {
        val backup = backupFile("validated.stohnbackup")
        val existing = temporaryFolder.newFile("already-there.dat")
        val manager = newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))

        expectFailure("Backup file does not exist") {
            runBlocking { manager.restoreCoreBackup(File(temporaryFolder.root, "nope.stohnbackup"), password.toCharArray(), File(temporaryFolder.root, "a.dat")) }
        }
        expectFailure("Backup password is required") {
            runBlocking { manager.restoreCoreBackup(backup, CharArray(0), File(temporaryFolder.root, "b.dat")) }
        }
        expectFailure("Restore destination must not already exist") {
            runBlocking { manager.restoreCoreBackup(backup, password.toCharArray(), existing) }
        }
        // Restoring onto the backup itself trips the "already exists" guard first: an input that
        // is a readable file always exists, so the differ-from-backup check below it never fires.
        expectFailure("Restore destination must not already exist") {
            runBlocking { manager.restoreCoreBackup(backup, password.toCharArray(), backup) }
        }
    }

    @Test
    fun `restoreCoreBackup refuses a container larger than the safety limit`() {
        // A sparse file: the length is over the 600 MiB limit without occupying 600 MiB of disk.
        val huge = File(temporaryFolder.root, "huge.stohnbackup")
        java.io.RandomAccessFile(huge, "rw").use { it.setLength(600L * 1024 * 1024 + 1) }
        val manager = newManager(cacheDir(), filesDir(), FakeRuntime(temporaryFolder.root))

        expectFailure("Backup file exceeds safety limit") {
            runBlocking { manager.restoreCoreBackup(huge, password.toCharArray(), File(temporaryFolder.root, "huge.dat")) }
        }
        maybeDelete(huge)
    }

    @Test
    fun `a backup refuses to run when an existing encrypted address book cannot be read`() {
        val files = filesDir()
        val cache = cacheDir()
        AddressBook.save(
            AddressBook.scopedDir(files, "MAINNET", "stohn-wallet"),
            listOf(AddressBookLabel("SaddrKeep", "Keep")),
            addressBookKey
        )
        val destination = File(temporaryFolder.root, "no-labels.stohnbackup")
        val manager = WalletBackupManager(
            cache,
            files,
            FakeRuntime(temporaryFolder.root),
            receiveAddresses = { emptyList() },
            restoreReceiveAddresses = { _, _ -> true },
            addressBookDir = scopedAddressBookDir(files),
            addressBookKey = { null }
        )

        expectFailure("Address-book labels could not be read") {
            manager.packageMigrationSnapshot(snapshot(), destination, password.toCharArray(), "stohn-wallet", 1L)
        }
        assertFalse("a refused backup must not leave a file", destination.exists())
        assertTrue("a refused backup must not leave plaintext in cache", cache.listFiles().isNullOrEmpty())
    }

    // ---- helpers -------------------------------------------------------------------------

    private fun maybeDelete(file: File) {
        if (file.exists() && !file.delete()) file.writeBytes(ByteArray(0))
    }

    private fun expectFailure(expected: String, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
            ?: error("expected a failure containing \"$expected\"")
        assertTrue(
            "expected \"$expected\" but got \"${failure.message}\"",
            failure.message.orEmpty().contains(expected)
        )
    }
}
