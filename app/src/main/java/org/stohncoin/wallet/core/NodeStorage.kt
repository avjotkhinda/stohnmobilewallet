package org.stohncoin.wallet.core

import java.io.File
import java.util.Locale
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Chain-storage accounting and prune-mode rules for the local node.
 *
 * Deliberately free of Android types so the size walk, the human formatting, and — most importantly
 * — the exact set of paths a mode change is allowed to delete are unit tested on the JVM. Deleting
 * one directory too many here would take the wallet with it.
 */
object NodeStorage {
    /**
     * Modes offered in the UI. Core only accepts `-prune` when it starts, and refuses to reuse a
     * chain database built under a different mode, which is why switching clears the chain.
     */
    enum class Mode(val pruneMiB: Int, val label: String, val detail: String) {
        FULL(0, "Full chain", "Keeps every block and serves old ones to other nodes"),
        MINIMAL(550, "Pruned · 550 MiB", "Keeps only recent blocks; the smallest footprint"),
        COMPACT(5500, "Pruned · 5.5 GiB", "Keeps more history than the minimal mode")
    }

    data class Usage(val bytes: Long, val files: Int)

    /**
     * The only directories a mode change may delete. `wallets`, `stohn.conf`, the RPC cookie and
     * every backup artefact live next to these and are never in the list.
     */
    private val CHAIN_DIRECTORIES = listOf("blocks", "chainstate", "indexes")

    /**
     * Core keeps mainnet's chain in [dataDir] and testnet's chain below `testnet3`. The returned
     * path is checked so a symlinked `testnet3` cannot redirect a reset outside [dataDir].
     */
    fun chainDirectory(dataDir: File, network: RuntimeBackend.Network): File {
        if (network == RuntimeBackend.Network.MAINNET) return dataDir
        val testnet = File(dataDir, "testnet3")
        require(testnet.canonicalFile.parentFile?.canonicalPath == dataDir.canonicalPath) {
            "Refusing to use a chain directory outside the node data directory"
        }
        return testnet
    }

    /** Total bytes and file count under [root]; a missing directory measures as empty. */
    fun measure(root: File): Usage {
        if (!root.isDirectory) return Usage(0L, 0)
        var bytes = 0L
        var files = 0
        // A walk that hits an unreadable entry must not abort the whole measurement: report what
        // could be read rather than failing the storage screen or a mode change.
        runCatching {
            root.walkTopDown().forEach { entry ->
                if (entry.isFile) {
                    bytes += entry.length()
                    files++
                }
            }
        }
        return Usage(bytes, files)
    }

    /** Binary units with one decimal, formatted with a fixed locale so tests and UI agree. */
    fun format(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024.0
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit])
    }

    /**
     * Clears the chain database so Core will start under a new prune mode. Only [CHAIN_DIRECTORIES]
     * is touched, and each target is re-checked to be a direct child of [dataDir] first, so a
     * doctored path cannot turn this into a wider delete.
     *
     * Each directory is renamed out of Core's view before it is deleted. A crash during the delete
     * then leaves a `.reset-` copy that Core ignores, never a half-deleted chain directory.
     */
    fun resetChainData(dataDir: File, network: RuntimeBackend.Network): Usage {
        require(dataDir.isDirectory) { "The node data directory does not exist" }
        val chainRoot = chainDirectory(dataDir, network)
        // A testnet node may not have created testnet3 yet. There is no chain to clear then.
        if (!chainRoot.isDirectory) return Usage(0L, 0)
        cleanupStagedDeletes(dataDir, network)
        val before = measure(chainRoot)
        val stamp = System.currentTimeMillis()
        val staged = mutableListOf<File>()
        for (name in CHAIN_DIRECTORIES) {
            val target = File(chainRoot, name)
            require(target.parentFile?.canonicalPath == chainRoot.canonicalPath) {
                "Refusing to delete outside the active chain directory"
            }
            if (!target.exists()) continue
            val trash = File(chainRoot, "$name.reset-$stamp")
            require(trash.parentFile?.canonicalPath == chainRoot.canonicalPath) {
                "Refusing to delete outside the active chain directory"
            }
            if (!target.renameTo(trash)) {
                error("Unable to remove ${target.name} from the active chain directory")
            }
            staged += trash
        }
        for (trash in staged) {
            if (trash.exists() && !trash.deleteRecursively()) {
                error("Unable to remove ${trash.name} from the active chain directory")
            }
        }
        val after = measure(chainRoot)
        return Usage(
            bytes = (before.bytes - after.bytes).coerceAtLeast(0L),
            files = (before.files - after.files).coerceAtLeast(0)
        )
    }

    /**
     * Finishes a chain reset that was interrupted by a crash.
     *
     * A staged `.reset-` copy means the reset had started. Some chain folders may already be
     * staged while others still have their original names. Remove every original chain folder
     * first, then the staged copies, so Core never sees a half-cleared chain. Wallet, config and
     * the RPC cookie are never in either list.
     */
    fun cleanupStagedDeletes(dataDir: File, network: RuntimeBackend.Network) {
        val chainRoot = chainDirectory(dataDir, network)
        if (!chainRoot.isDirectory) return
        val staged = chainRoot.listFiles().orEmpty().filter { entry ->
            CHAIN_DIRECTORIES.any { entry.name.startsWith("$it.reset-") } &&
                entry.parentFile?.canonicalPath == chainRoot.canonicalPath
        }
        if (staged.isEmpty()) return
        for (name in CHAIN_DIRECTORIES) {
            val target = File(chainRoot, name)
            require(target.parentFile?.canonicalPath == chainRoot.canonicalPath) {
                "Refusing to delete outside the active chain directory"
            }
            if (target.exists() && !target.deleteRecursively()) {
                error("Unable to remove ${target.name} from the active chain directory")
            }
        }
        for (entry in staged) {
            if (entry.exists() && !entry.deleteRecursively()) {
                error("Unable to remove ${entry.name} from the active chain directory")
            }
        }
    }
}
