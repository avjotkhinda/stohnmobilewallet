package org.stohncoin.wallet.wallet

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.runtime.RuntimeBackend
import java.io.File

/**
 * Migration boundary around the official Stohn Core wallet tool.
 * No Berkeley DB/SQLite records are parsed by Android code. Only `info`, `dump` (encrypted key
 * records) and `createfromdump` reach Core; plaintext key export is refused by
 * [org.stohncoin.wallet.runtime.KeyExportGuard].
 */
class CoreWalletMigration(private val runtime: RuntimeBackend) : WalletMigration {
    override suspend fun inspect(source: File): WalletInfo = withContext(Dispatchers.IO) {
        val staged = requireReadable(source)
        val workspace = runtime.createWalletToolWorkspace("inspect")
        try {
            val sourceCopy = File(workspace, "wallet.dat")
            staged.copyTo(sourceCopy)
            val result = runtime.runWalletTool(workspace, "wallet.dat", "info")
            check(result.exitCode == 0) { "wallet info failed: ${combinedToolOutput(result)}" }
            parseInfo(result.stdout + "\n" + result.stderr)
        } finally {
            if (!workspace.deleteRecursively()) {
                Log.w("CoreWalletMigration", "migration workspace cleanup failed for ${workspace.name}")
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
                val sourceCopy = File(workspace, "wallet.dat")
                staged.copyTo(sourceCopy)
                val dumpResult = runtime.runWalletTool(workspace, "wallet.dat", "dump", dump)
                check(dumpResult.exitCode == 0) { "wallet dump failed: ${combinedToolOutput(dumpResult)}" }
                check(dump.isFile && dump.length() > 0) { "Core produced no wallet dump" }

                val migratedName = "migrated-wallet"
                val createResult = runtime.runWalletTool(
                    workspace,
                    migratedName,
                    "createfromdump",
                    dump,
                    walletFormat = "sqlite"
                )
                val newWallet = File(workspace, migratedName)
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
