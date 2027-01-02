package org.stohncoin.wallet.wallet

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.runtime.RuntimeBackend
import java.io.File

/** Migration boundary around the official Stohn Core wallet tool.
 * No Berkeley DB/SQLite records are parsed by Android code. Only `info`, `dump` (encrypted key
 * records) and `createfromdump` reach Core; plaintext key export is refused by
 * [org.stohncoin.wallet.runtime.KeyExportGuard].
 */
class CoreWalletMigration(private val runtime: RuntimeBackend) : WalletMigration {
    private val runtimeNetwork: RuntimeBackend.Network get() = runtime.network()

    /** Where Core looks for a wallet file on this network: flat for mainnet, a subdir otherwise. */
    private fun networkSubdir(network: RuntimeBackend.Network): String =
        when (network) {
            RuntimeBackend.Network.MAINNET -> ""
            RuntimeBackend.Network.TESTNET -> "testnet3"
        }

    private fun walletFile(workspace: File, network: RuntimeBackend.Network): File {
        val subdir = networkSubdir(network)
        val dir = if (subdir.isEmpty()) workspace else File(workspace, subdir).apply { mkdirs() }
        return File(dir, "wallet.dat")
    }

    /** True when [file] is a single-file SQLite wallet (e.g. a `backupwallet` copy or a
     *  copied `wallet.dat`), as opposed to a Berkeley DB file or a full wallet directory. */
    private fun isSqliteWallet(file: File): Boolean {
        if (!file.isFile || file.length() < 16) return false
        val header = ByteArray(16)
        file.inputStream().use { stream ->
            var read = 0
            while (read < header.size) {
                val n = stream.read(header, read, header.size - read)
                if (n < 0) return false
                read += n
            }
        }
        val magic = "SQLite format 3\u0000"
        return header.contentEquals(magic.toByteArray(Charsets.US_ASCII))
    }

    /** Copies [staged] into the slot Core's wallet tool reads ([destination], which is always
     *  named `wallet.dat`) for [network]. A single-file SQLite wallet is stored as a directory
     *  named `wallet.dat` containing `wallet.dat`, because Core v3.2's wallet tool only recognises
     *  SQLite wallets in that directory form; Berkeley DB files are copied as-is. */
    private fun stageWallet(staged: File, destination: File) {
        if (isSqliteWallet(staged)) {
            destination.mkdirs()
            staged.copyTo(File(destination, "wallet.dat"))
        } else {
            destination.parentFile?.mkdirs()
            staged.copyTo(destination)
        }
    }

    private fun migratedWalletLocation(workspace: File, network: RuntimeBackend.Network, name: String): File {
        val subdir = networkSubdir(network)
        return if (subdir.isEmpty()) File(workspace, name) else File(File(workspace, subdir), name)
    }

    override suspend fun inspect(source: File): WalletInfo = withContext(Dispatchers.IO) {
        val staged = requireReadable(source)
        val workspace = runtime.createWalletToolWorkspace("inspect")
        try {
            val sourceCopy = walletFile(workspace, runtimeNetwork)
            stageWallet(staged, sourceCopy)
            val result = runtime.runWalletTool(workspace, "wallet.dat", "info", network = runtimeNetwork)
            if (result.exitCode != 0) {
                val combined = combinedToolOutput(result)
                // A wallet created on another network is rejected by Core as "not in recognized
                // format"; try the other network so the user gets a precise mismatch message
                // instead of a cryptic format error.
                if (combined.contains("not in recognized format", ignoreCase = true)) {
                    val other = otherNetwork(runtimeNetwork)
                    val otherWorkspace = runtime.createWalletToolWorkspace("inspect")
                    try {
                        val otherCopy = walletFile(otherWorkspace, other)
                        stageWallet(staged, otherCopy)
                        val otherResult = runtime.runWalletTool(otherWorkspace, "wallet.dat", "info", network = other)
                        if (otherResult.exitCode == 0) {
                            error(
                                "This wallet was created on ${other.label}, but this app is configured for ${runtimeNetwork.label}."
                            )
                        }
                    } finally {
                        if (!otherWorkspace.deleteRecursively()) {
                            Log.w("CoreWalletMigration", "migration workspace cleanup failed for ${otherWorkspace.name}")
                        }
                    }
                }
                check(false) { "wallet info failed: $combined" }
            }
            parseInfo(result.stdout + "\n" + result.stderr)
        } finally {
            if (!workspace.deleteRecursively()) {
                Log.w("CoreWalletMigration", "migration workspace cleanup failed for ${workspace.name}")
            }
        }
    }

    /**
     * Checks [passphrase] against the encrypted master key of [source] while the node is stopped.
     * The wallet is copied to a fresh workspace; the live wallet is never opened or changed.
     */
    suspend fun checkPassphrase(source: File, passphrase: CharArray): Boolean = withContext(Dispatchers.IO) {
        val staged = try {
            requireReadable(source)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w("CoreWalletMigration", "passphrase check failed", t)
            return@withContext false
        }
        var workspace: File? = null
        try {
            val ws = runtime.createWalletToolWorkspace("passphrase")
            workspace = ws
            val sourceCopy = walletFile(ws, runtimeNetwork)
            stageWallet(staged, sourceCopy)
            val dump = File(ws, "wallet.dump")
            val dumpResult = runtime.runWalletTool(ws, "wallet.dat", "dump", dump, network = runtimeNetwork)
            if (dumpResult.exitCode != 0 || !dump.isFile || dump.length() == 0L) return@withContext false
            val masterKey = CoreWalletPassphrase.findMasterKeyValue(dump) ?: return@withContext false
            CoreWalletPassphrase.matches(masterKey, passphrase)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("CoreWalletMigration", "passphrase check failed", t)
            false
        } finally {
            workspace?.let { ws ->
                if (!ws.deleteRecursively()) {
                    Log.w("CoreWalletMigration", "passphrase workspace cleanup failed for ${ws.name}")
                }
            }
        }
    }

    override suspend fun import(source: File, destination: File): ImportResult =
        withContext(Dispatchers.IO) {
            val staged = requireReadable(source)
            val sourceInfo = inspect(staged)
            require(sourceInfo.format == "sqlite" || sourceInfo.format == "bdb") {
                "Unrecognized wallet database format; import was stopped without changing the source."
            }
            require(!destination.exists()) {
                "Migration destination already exists"
            }
            destination.parentFile?.mkdirs()
            require(destination.parentFile?.isDirectory == true) {
                "Migration destination parent is unavailable"
            }
            val workspace = runtime.createWalletToolWorkspace("import")
            try {
                // Core's record dump preserves encrypted key records. Ask Core to create a modern
                // SQLite wallet even when the source was Berkeley DB; Android never decrypts keys.
                val dump = File(workspace, "wallet.dump")
                val sourceCopy = walletFile(workspace, runtimeNetwork)
                stageWallet(staged, sourceCopy)
                val dumpResult = runtime.runWalletTool(workspace, "wallet.dat", "dump", dump, network = runtimeNetwork)
                check(dumpResult.exitCode == 0) { "wallet dump failed: ${combinedToolOutput(dumpResult)}" }
                check(dump.isFile && dump.length() > 0) { "Core produced no wallet dump" }

                val migratedName = "migrated-wallet"
                val createResult = runtime.runWalletTool(
                    workspace,
                    migratedName,
                    "createfromdump",
                    dump,
                    walletFormat = "sqlite",
                    network = runtimeNetwork
                )
                // Core creates the migrated wallet under the network subdir for non-mainnet
                // networks, so look there first and fall back to the flat (mainnet) location.
                val newWallet = migratedWalletLocation(workspace, runtimeNetwork, migratedName)
                check(createResult.exitCode == 0) {
                    "wallet createfromdump failed: ${combinedToolOutput(createResult)}"
                }
                check(newWallet.exists()) { "Core did not create the migrated wallet" }
                check(!destination.exists()) { "Migration destination was created unexpectedly" }
                check(newWallet.renameTo(destination)) { "Unable to move migrated wallet into destination" }
                ImportResult(destination, addressesImported = -1)
            } finally {
                if (!workspace.deleteRecursively()) {
                    Log.w("CoreWalletMigration", "migration workspace cleanup failed for ${workspace.name}")
                }
            }
        }

    private fun otherNetwork(network: RuntimeBackend.Network): RuntimeBackend.Network =
        if (network == RuntimeBackend.Network.MAINNET) RuntimeBackend.Network.TESTNET else RuntimeBackend.Network.MAINNET

    private fun combinedToolOutput(result: RuntimeBackend.ToolResult): String {
        val streams = listOf(result.stderr, result.stdout)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return streams.joinToString(" | ").ifBlank { "no output" }
    }

    private fun requireReadable(source: File): File {
        require(source.isFile && source.canRead()) { "wallet.dat is not readable" }
        return source
    }

    private fun parseInfo(text: String): WalletInfo {
        val lower = text.lowercase()
        val format = when {
            "sqlite" in lower -> "sqlite"
            "bdb" in lower || "berkeley" in lower -> "bdb"
            else -> "unknown"
        }
        return WalletInfo(
            format = format,
            encrypted = "encrypted" in lower || "mkey" in lower,
            descriptors = "descriptor" in lower,
            hd = "hd" in lower || "hdseed" in lower
        )
    }
}
