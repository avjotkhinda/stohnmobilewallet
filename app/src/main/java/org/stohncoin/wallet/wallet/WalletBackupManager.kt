package org.stohncoin.wallet.wallet

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.BuildConfig
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.RuntimeManifest
import org.stohncoin.wallet.security.AddressBookKey

/**
 * Creates an app-owned encrypted-wallet backup container without ever modifying a live Core wallet.
 * The actual wallet.dat import remains delegated to the official Core migration engine.
 */
class WalletBackupManager internal constructor(
    private val cacheDir: File,
    private val filesDir: File,
    private val runtime: RuntimeBackend,
    private val receiveAddresses: () -> List<ReceiveAddressRecord> = { emptyList() },
    private val restoreReceiveAddresses: (String, List<ReceiveAddressRecord>) -> Boolean = { _, _ -> true },
    // Per-wallet address-book directory, scoped to the network and wallet. It has no shared
    // fallback, so a caller must pass the wallet's own book or the build fails.
    private val addressBookDir: (String) -> File,
    private val addressBookKey: () -> javax.crypto.SecretKey? = { AddressBookKey.get() }
) {
    /**
     * The app constructs it with a [Context]; the two directories it actually uses are taken
     * instead of the context itself so the backup and restore paths stay unit-testable on the JVM.
     *
     * [addressBookDir] must return the wallet's own scoped address-book directory.
     * [addressBookKey] is a provider rather than a key so the Keystore is only touched when labels
     * are actually read or written, and a test can hand in its own AES key.
     */
    constructor(
        context: Context,
        runtime: RuntimeBackend,
        receiveAddresses: () -> List<ReceiveAddressRecord> = { emptyList() },
        restoreReceiveAddresses: (String, List<ReceiveAddressRecord>) -> Boolean = { _, _ -> true },
        addressBookDir: (String) -> File,
        addressBookKey: () -> javax.crypto.SecretKey? = { AddressBookKey.get() }
    ) : this(context.cacheDir, context.filesDir, runtime, receiveAddresses, restoreReceiveAddresses, addressBookDir, addressBookKey)

    /**
     * [creationHeight] is the wallet's birthday as this app knows it: the chain height at which the
     * wallet first appeared on this device, carried forward by later restores. It is written into
     * the manifest so a restore can say which wallet it is about to install, and from when.
     */
    suspend fun createCoreBackup(
        destination: File,
        password: CharArray,
        walletName: String,
        creationHeight: Long
    ): BackupResult = withContext(Dispatchers.IO) {
        var snapshot: File? = null
        try {
            require(password.isNotEmpty()) { "Backup password is required" }
            require(walletName.isNotBlank()) { "Wallet name is required" }
            require(creationHeight >= 0L) { "Creation height cannot be negative" }
            val core = runtime
            val snap = core.backupWalletSnapshot(java.util.UUID.randomUUID().toString().replace("-", ""), walletName)
            snapshot = snap
            packageMigrationSnapshot(snap, destination, password, walletName, creationHeight)
        } finally {
            snapshot?.let {
                if (!it.delete() && it.exists()) {
                    Log.w("WalletBackupManager", "temporary Core snapshot deletion failed")
                }
            }
            password.fill('\u0000')
        }
    }


    suspend fun restoreCoreBackup(input: File, password: CharArray, destination: File): RestoreResult = withContext(Dispatchers.IO) {
        var decrypted: File? = null
        var stagedWallet: File? = null
        try {
            require(input.isFile) { "Backup file does not exist" }
            require(password.isNotEmpty()) { "Backup password is required" }
            require(!destination.exists()) { "Restore destination must not already exist" }
            require(destination.canonicalFile != input.canonicalFile) { "Restore destination must differ from the backup" }
            require(input.length() <= MAX_BACKUP_CONTAINER_BYTES) { "Backup file exceeds safety limit" }
            val decryptedFile = File.createTempFile("stohn-restore-", ".snapshot", cacheDir)
            decrypted = decryptedFile
            val stagedFile = File.createTempFile("stohn-restore-wallet-", ".dat", cacheDir)
            stagedWallet = stagedFile
            val decryptStart = System.currentTimeMillis()
            BackupCrypto.decrypt(input, decryptedFile, password, MAX_BACKUP_PLAINTEXT_BYTES)
            val decryptMs = System.currentTimeMillis() - decryptStart
            val containerStart = System.currentTimeMillis()
            val contents = BackupContainer.restore(decryptedFile, stagedFile, MAX_WALLET_BYTES)
            val containerMs = System.currentTimeMillis() - containerStart
            destination.parentFile?.mkdirs()
            val importStart = System.currentTimeMillis()
            val imported = CoreWalletMigration(runtime).import(contents.wallet, destination)
            val importMs = System.currentTimeMillis() - importStart
            if (BuildConfig.DEBUG) runCatching {
                Log.d("WalletBackupManager", "restore decrypt=${decryptMs}ms container=${containerMs}ms import=${importMs}ms total=${decryptMs + containerMs + importMs}ms")
            }
            // Labels live outside the wallet file, so re-apply them only after the import succeeds.
            // At this point the wallet is installed, so a label failure must not throw: that would
            // tell the user the restore failed and send them into a second import of a wallet that
            // is already on disk. It is reported as a partial result instead.
            val labelsRestored = restoreAddressBook(contents.labels, destination.name)
            val receiveAddressesRestored = if (contents.receiveAddresses.isEmpty()) {
                true
            } else {
                runCatching {
                    restoreReceiveAddresses(destination.name, contents.receiveAddresses)
                }.getOrDefault(false)
            }
            RestoreResult(
                imported,
                contents.manifest,
                labelsRestored,
                receiveAddressesRestored = receiveAddressesRestored,
                receiveAddresses = contents.receiveAddresses
            )
        } finally {
            decrypted?.let {
                if (!it.delete() && it.exists()) {
                    Log.w("WalletBackupManager", "restore staging cleanup failed for decrypted snapshot")
                }
            }
            stagedWallet?.let {
                if (it.exists() && !it.delete()) {
                    Log.w("WalletBackupManager", "restore staging cleanup failed for staged wallet")
                }
            }
            password.fill('\u0000')
        }
    }

    /**
     * Re-applies the backup's labels, and says whether they are now in place.
     *
     * False means the wallet was imported but the labels could not be written: no Keystore key is
     * available, the key provider threw, or the read or write failed. Nothing is written in
     * plaintext and an existing encrypted book is left as it is, so the user loses names, never a
     * wallet and never the old labels.
     *
     * This call runs after the wallet is installed, so it must never throw: any failure is one
     * missing part of a finished restore, not a failed restore.
     */
    private fun restoreAddressBook(restored: List<AddressBookLabel>, walletName: String): Boolean = runCatching {
        val usable = restored.filter { it.raw.isNotBlank() && it.label.isNotBlank() }
        if (usable.isEmpty()) return@runCatching true
        val dir = addressBookDir(walletName)
        val key = addressBookKey() ?: return@runCatching false
        // Keep labels saved after the backup was taken; the backup wins for the same address.
        // An unreadable existing book is left alone: merging into an empty stand-in would replace
        // the unreadable file with only the backup's labels.
        val merged = LinkedHashMap<String, AddressBookLabel>()
        when (val state = AddressBook.loadState(dir, key)) {
            is AddressBookLoadState.Loaded -> state.book.labels.forEach { merged[it.raw] = it }
            AddressBookLoadState.Empty -> Unit
            else -> return@runCatching false
        }
        usable.forEach { merged[it.raw] = it }
        AddressBook.save(dir, merged.values.toList(), key)
        true
    }.getOrDefault(false)

    fun packageMigrationSnapshot(
        snapshot: File,
        destination: File,
        password: CharArray,
        walletName: String,
        creationHeight: Long
    ): BackupResult {
        // All plaintext staging happens in one dedicated cache directory inside one try/finally,
        // so a failure at any step removes every file this backup wrote.
        val staging = File(cacheDir, "stohn-backup-staging-${java.util.UUID.randomUUID()}")
        try {
            require(snapshot.isFile) { "Backup snapshot does not exist" }
            require(password.isNotEmpty()) { "Backup password is required" }
            require(snapshot.canonicalFile != destination.canonicalFile) {
                "Backup destination must differ from the source snapshot"
            }
            require(destination.canonicalFile.parentFile?.exists() == true) {
                "Backup destination directory does not exist"
            }
            check(staging.mkdirs()) { "Unable to create backup staging directory" }
            val plaintext = File(staging, "backup.snapshot")
            // Decrypt the address book into a temporary plaintext file so an encrypted book is
            // packaged as JSON rather than as ciphertext. If an existing book cannot be read,
            // refuse the backup instead of silently leaving contact labels out of it.
            val labelsDir = addressBookDir(walletName)
            val labelsKey = addressBookKey()
            val labelsBook = when (val state = AddressBook.loadState(labelsDir, labelsKey)) {
                is AddressBookLoadState.Loaded -> state.book
                AddressBookLoadState.Empty -> AddressBook(emptyList())
                else -> error("Address-book labels could not be read; refusing to create an incomplete backup")
            }
            val plainLabels = if (labelsBook.labels.isNotEmpty()) {
                // Explicit plaintext staging: the directory is app-private cache and the file is
                // packaged into the encrypted container immediately, then removed with the directory.
                AddressBook.save(staging, labelsBook.labels, key = null, plaintextOk = true)
                File(staging, "labels.json")
            } else null
            val savedReceiveAddresses = receiveAddresses()
            val plainReceive = if (savedReceiveAddresses.isNotEmpty()) {
                File(staging, BackupContainer.ENTRY_RECEIVE_ADDRESSES).apply {
                    writeText(ReceiveAddressBook.encode(savedReceiveAddresses))
                }
            } else null
            // Keep the temporary plaintext inside app-private cache and delete it immediately.
            // The writer lives next to the reader in BackupContainer so the two cannot drift, and
            // the manifest and the address-book labels ride along in the same archive.
            BackupContainer.packageSnapshot(
                snapshot = snapshot,
                archive = plaintext,
                maxWalletBytes = MAX_WALLET_BYTES,
                manifest = BackupManifest.render(
                    appVersion = RuntimeManifest.APP_VERSION,
                    walletName = walletName,
                    creationHeight = creationHeight,
                    walletSha256 = sha256(snapshot)
                ),
                labels = plainLabels,
                receiveAddresses = plainReceive
            )
            BackupCrypto.encrypt(plaintext, destination, password)
            return BackupResult(destination, sha256(destination))
        } finally {
            if (!staging.deleteRecursively()) {
                Log.w("WalletBackupManager", "backup staging cleanup failed")
            }
            password.fill('\u0000')
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    data class BackupResult(val file: File, val sha256: String)

    /**
     * What a restore installed, plus the manifest that identified the wallet before it ran.
     *
     * [labelsRestored] is false when the wallet is in place but the backup's address-book labels
     * could not be re-applied. [walletLoaded] is false when Core could not open the wallet after
     * the import. Both still count as a finished restore: a retry would hit an existing
     * destination and confuse the user about which wallet they have.
     */
    data class RestoreResult(
        val import: ImportResult,
        val manifest: BackupManifest,
        val labelsRestored: Boolean = true,
        val walletLoaded: Boolean = true,
        val receiveAddressesRestored: Boolean = true,
        val receiveAddresses: List<ReceiveAddressRecord> = emptyList()
    )

    companion object {
        private const val MAX_WALLET_BYTES = 512L * 1024 * 1024
        private const val MAX_BACKUP_PLAINTEXT_BYTES = 520L * 1024 * 1024
        private const val MAX_BACKUP_CONTAINER_BYTES = 600L * 1024 * 1024
        internal const val ENTRY_WALLET = "wallet.dat"

        internal const val ENTRY_MANIFEST = "MANIFEST.sha256"

        internal const val ENTRY_LABELS = "labels.json"

    }
}

/**
 * Zip-safety boundary for restored backup archives: strict entry whitelist, path-traversal and
 * duplicate-entry rejection, plus per-entry and overall size limits. Kept free of Android
 * dependencies so the restore rules stay unit-testable on the JVM.
 */
object BackupContainer {

    internal const val ENTRY_WALLET = "wallet.dat"
    internal const val ENTRY_MANIFEST = "MANIFEST.sha256"
    internal const val ENTRY_LABELS = "labels.json"
    internal const val ENTRY_RECEIVE_ADDRESSES = "receive-addresses.json"

    /** The largest `labels.json` a restore reads, enforced as the entry streams. */
    internal const val MAX_LABELS_BYTES = 1024L * 1024

    /** The largest `receive-addresses.json` a restore reads, enforced while streaming. */
    internal const val MAX_RECEIVE_ADDRESSES_BYTES = 1024L * 1024

    data class Contents(
        val wallet: File,
        val walletSha256: String,
        val labels: List<AddressBookLabel>,
        val manifest: BackupManifest,
        val receiveAddresses: List<ReceiveAddressRecord> = emptyList()
    )

    /**
     * Writes the archive [restore] accepts, so writer and reader cannot disagree.
     *
     * [manifest] carries the wallet name, creation height and app version a versioned backup
     * records; without it the entry holds the bare wallet checksum of an older backup. [labels]
     * is the app's address-book file and [receiveAddresses] is the saved receiving address list;
     * both are copied in so a restore brings the names and the address list back too.
     */
    fun packageSnapshot(
        snapshot: File,
        archive: File,
        maxWalletBytes: Long,
        manifest: String? = null,
        labels: File? = null,
        maxLabelsBytes: Long = MAX_LABELS_BYTES,
        receiveAddresses: File? = null,
        maxReceiveAddressesBytes: Long = MAX_RECEIVE_ADDRESSES_BYTES
    ) {
        require(snapshot.isFile) { "Backup snapshot does not exist" }
        require(maxWalletBytes > 0L) { "Backup wallet size limit must be positive" }
        java.util.zip.ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry(ENTRY_WALLET))
            FileInputStream(snapshot).use { copyLimited(it, zip, maxWalletBytes) }
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            zip.write((manifest ?: sha256(snapshot)).toByteArray(Charsets.US_ASCII))
            zip.closeEntry()
            if (labels != null && labels.isFile) {
                zip.putNextEntry(ZipEntry(ENTRY_LABELS))
                FileInputStream(labels).use { copyLimited(it, zip, maxLabelsBytes) }
                zip.closeEntry()
            }
            if (receiveAddresses != null && receiveAddresses.isFile) {
                zip.putNextEntry(ZipEntry(ENTRY_RECEIVE_ADDRESSES))
                FileInputStream(receiveAddresses).use { copyLimited(it, zip, maxReceiveAddressesBytes) }
                zip.closeEntry()
            }
        }
    }

    fun restore(archive: File, stagedWallet: File, maxWalletBytes: Long): Contents {
        require(archive.isFile) { "Backup archive does not exist" }
        require(maxWalletBytes > 0L) { "Restore wallet size limit must be positive" }
        var manifestText: String? = null
        var foundWallet = false
        var entries = 0
        var total = 0L
        var labelsJson: String? = null
        var receiveAddressesJson: String? = null
        ZipInputStream(FileInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= 8) { "Backup contains too many entries" }
                val name = entry.name.replace('\\', '/')
                require(
                    name == ENTRY_WALLET || name == ENTRY_MANIFEST ||
                        name == ENTRY_LABELS || name == ENTRY_RECEIVE_ADDRESSES
                ) { "Unexpected backup entry" }
                require(!entry.isDirectory && !name.contains("..") && !name.startsWith('/')) { "Unsafe backup entry" }
                when (name) {
                    ENTRY_WALLET -> {
                        require(!foundWallet) { "Backup contains duplicate wallet.dat entries" }
                        FileOutputStream(stagedWallet).use { out ->
                            val remaining = maxWalletBytes - total
                            require(remaining > 0L) { "Restored wallet exceeds safety limit" }
                            total += copyLimited(zip, out, remaining)
                        }
                        foundWallet = true
                    }
                    ENTRY_LABELS -> {
                        require(labelsJson == null) { "Backup contains duplicate labels.json entries" }
                        // Enforced while the entry streams: reading it all first lets a crafted
                        // entry grow the heap as far as the ZIP allows before any check runs.
                        val baos = java.io.ByteArrayOutputStream()
                        copyLimited(zip, baos, MAX_LABELS_BYTES, "Backup labels.json")
                        labelsJson = String(baos.toByteArray(), Charsets.UTF_8)
                    }
                    ENTRY_RECEIVE_ADDRESSES -> {
                        require(receiveAddressesJson == null) {
                            "Backup contains duplicate receive-addresses.json entries"
                        }
                        val baos = java.io.ByteArrayOutputStream()
                        copyLimited(
                            zip,
                            baos,
                            MAX_RECEIVE_ADDRESSES_BYTES,
                            "Backup receive-addresses.json"
                        )
                        receiveAddressesJson = String(baos.toByteArray(), Charsets.UTF_8)
                    }
                    else -> {
                        require(manifestText == null) { "Backup contains duplicate manifest entries" }
                        // A stream read may return fewer bytes than asked for; loop to the limit
                        // and reject one more byte so a long manifest cannot be truncated silently.
                        val manifest = ByteArray(1024)
                        var count = 0
                        while (count < manifest.size) {
                            val n = zip.read(manifest, count, manifest.size - count)
                            if (n < 0) break
                            count += n
                        }
                        require(count > 0) { "Unable to read backup manifest" }
                        require(zip.read() < 0) { "Backup manifest is too large" }
                        manifestText = String(manifest, 0, count, Charsets.US_ASCII)
                    }
                }
                require(total <= maxWalletBytes) { "Restored wallet exceeds safety limit" }
                zip.closeEntry()
            }
        }
        require(foundWallet && stagedWallet.length() > 0L) { "Backup contains no wallet.dat" }
        val manifest = BackupManifest.parse(manifestText ?: error("Backup manifest is missing"))
        val walletSha256 = sha256(stagedWallet)
        require(walletSha256 == manifest.walletSha256) { "Backup wallet checksum mismatch" }
        val labels = if (labelsJson != null) AddressBook.parse(labelsJson).labels else emptyList()
        val receiveAddresses = ReceiveAddressBook.decode(receiveAddressesJson)
        return Contents(stagedWallet, walletSha256, labels, manifest, receiveAddresses)
    }

    private fun copyLimited(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        limit: Long,
        what: String = "Restored wallet"
    ): Long {
        require(limit >= 0L) { "Invalid copy limit" }
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val maxRead = minOf(buffer.size.toLong(), limit - total).toInt()
            if (maxRead == 0) {
                // A further byte means the entry exceeds the limit.
                require(input.read() < 0) { "$what exceeds safety limit" }
                break
            }
            val n = input.read(buffer, 0, maxRead)
            if (n < 0) break
            total += n
            output.write(buffer, 0, n)
        }
        return total
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
