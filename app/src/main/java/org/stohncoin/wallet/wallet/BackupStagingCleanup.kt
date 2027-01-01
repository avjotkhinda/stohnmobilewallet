package org.stohncoin.wallet.wallet

import java.io.File
import java.nio.file.Files

/**
 * Collects backup and import staging left behind by a process that died mid-export, mid-verify,
 * mid-restore or mid-import.
 *
 * A normal run deletes its staging file or directory in a `finally` block, but a force-stop, a
 * crash or a low-memory kill bypasses that. The names below are the only staging shapes this app
 * creates, so purging them at a cold start (when no operation can be in flight) cannot touch a
 * live backup or any other app file.
 *
 * It also collects temporary Core wallet snapshots from the node data directory. Those snapshots
 * are written outside the cache, so they need their own purge with the same path checks.
 */
object BackupStagingCleanup {

    /** Prefix of the encrypted copy created while a saved backup is verified. */
    const val VERIFICATION_PREFIX = "stohn-backup-verify-"

    /**
     * Directory and file prefixes this app creates for backup and import staging.
     *
     * `stohn-backup-` covers the staging directory, verification copy, import copy, upgraded copy
     * and temporary export. `wallet-import-` covers a copied wallet.dat.
     */
    private val STAGING_PREFIXES = listOf(
        "stohn-backup-",
        "stohn-restore-",
        "stohn-verify-",
        "wallet-import-",
        "backup-verify"
    )

    /**
     * Hidden temporary file written beside a backup, restore or verification output by
     * BackupCrypto (`.output.<uuid>.part` or `.output.<uuid>.migrate`). The UUID suffix and the
     * known staging prefix keep an unrelated hidden file out of reach.
     */
    private val HIDDEN_CRYPTO_TEMP_NAME = Regex(
        "\\.(?:stohn-backup-|stohn-restore-|stohn-verify-|wallet-import-|backup-verify)" +
            "[A-Za-z0-9._-]*\\.[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
            "[0-9a-fA-F]{12}\\.(?:part|migrate)"
    )

    /** Name of a Core wallet snapshot, matching RuntimeBackend.backupWalletSnapshot. */
    private val CORE_SNAPSHOT_NAME = Regex("backup-[A-Za-z0-9._-]{1,80}\\.dat")

    /** Name of a wallet-tool workspace, matching RuntimeBackend.createWalletToolWorkspace. */
    private val MIGRATION_WORKSPACE_NAME = Regex(
        "migration-(?:inspect|import)-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    )

    /**
     * Creates the cache copy used to verify a saved backup. Name generation stays here beside the
     * cleanup allowlist, so a new staging shape cannot be created without being collected.
     */
    fun verificationStagingFile(cacheDir: File): File =
        File.createTempFile(VERIFICATION_PREFIX, ".dat", cacheDir)

    /**
     * Deletes stale staging entries directly under [cacheDir]. Returns how many were removed.
     * Only direct children of [cacheDir] whose names match a known staging shape are touched, and
     * the cache directory itself must be a real directory, so a doctored path cannot widen the
     * delete. [onFailure] receives every entry that could not be removed or was refused.
     */
    fun purge(cacheDir: File): Int = purge(cacheDir) { _, _ -> }

    fun purge(cacheDir: File, onFailure: (File, Throwable?) -> Unit): Int =
        purge(cacheDir, { deleteEntry(it) }, onFailure)

    internal fun purge(
        cacheDir: File,
        delete: (File) -> Boolean,
        onFailure: (File, Throwable?) -> Unit
    ): Int = purgeEntries(cacheDir, { isStagingName(it.name) }, delete, onFailure)

    /**
     * Deletes stale Core wallet snapshots directly under the node data directory. Returns how
     * many were removed. Only direct, non-symlink files whose names have the exact snapshot shape
     * are touched; nested files and unrelated data-directory files stay in place.
     */
    fun purgeCoreSnapshots(dataDir: File): Int = purgeCoreSnapshots(dataDir) { _, _ -> }

    fun purgeCoreSnapshots(dataDir: File, onFailure: (File, Throwable?) -> Unit): Int =
        purgeCoreSnapshots(dataDir, { it.isFile && it.delete() }, onFailure)

    internal fun purgeCoreSnapshots(
        dataDir: File,
        delete: (File) -> Boolean,
        onFailure: (File, Throwable?) -> Unit
    ): Int = purgeEntries(dataDir, { isCoreSnapshotName(it.name) }, delete, onFailure)

    /**
     * Deletes stale wallet-tool workspaces directly under the node data directory. These are
     * created with a copy of the wallet (plus a dump and migrated wallet for an import), so a
     * crash that bypasses their `finally` block would leave a plaintext wallet file behind.
     * Only entries with the exact generated name shape are touched.
     */
    fun purgeMigrationWorkspaces(dataDir: File): Int =
        purgeMigrationWorkspaces(dataDir) { _, _ -> }

    fun purgeMigrationWorkspaces(dataDir: File, onFailure: (File, Throwable?) -> Unit): Int =
        purgeMigrationWorkspaces(dataDir, { deleteEntry(it) }, onFailure)

    internal fun purgeMigrationWorkspaces(
        dataDir: File,
        delete: (File) -> Boolean,
        onFailure: (File, Throwable?) -> Unit
    ): Int = purgeEntries(dataDir, { isMigrationWorkspaceName(it.name) }, delete, onFailure)

    private fun purgeEntries(
        directory: File,
        accept: (File) -> Boolean,
        delete: (File) -> Boolean,
        onFailure: (File, Throwable?) -> Unit
    ): Int {
        if (!directory.isDirectory) return 0
        val canonicalDirectory = try {
            directory.canonicalFile
        } catch (t: Throwable) {
            onFailure(directory, t)
            return 0
        }
        if (Files.isSymbolicLink(directory.toPath())) {
            onFailure(directory, null)
            return 0
        }
        val entries = try {
            directory.listFiles()
        } catch (t: Throwable) {
            onFailure(directory, t)
            return 0
        } ?: return 0
        var removed = 0
        for (entry in entries) {
            if (!accept(entry)) continue
            // Never follow a link out of the directory. Refuse it and report it instead.
            if (Files.isSymbolicLink(entry.toPath())) {
                onFailure(entry, null)
                continue
            }
            val canonical = try {
                entry.canonicalFile
            } catch (t: Throwable) {
                onFailure(entry, t)
                continue
            }
            if (canonical.parentFile != canonicalDirectory) {
                onFailure(entry, null)
                continue
            }
            val deleted = try {
                delete(entry)
            } catch (t: Throwable) {
                onFailure(entry, t)
                false
            }
            if (deleted) removed++ else if (entry.exists()) onFailure(entry, null)
        }
        return removed
    }

    /** Deletes a file or directory tree without following a symlink out of the entry. */
    private fun deleteEntry(entry: File): Boolean {
        if (Files.isSymbolicLink(entry.toPath())) return entry.delete()
        if (!entry.isDirectory) return entry.delete()
        val children = entry.listFiles() ?: return false
        var allDeleted = true
        for (child in children) {
            if (!deleteEntry(child)) allDeleted = false
        }
        return entry.delete() && allDeleted
    }

    private fun isStagingName(name: String): Boolean =
        STAGING_PREFIXES.any { name == it || name.startsWith(it) } ||
            HIDDEN_CRYPTO_TEMP_NAME.matches(name)

    private fun isCoreSnapshotName(name: String): Boolean = CORE_SNAPSHOT_NAME.matches(name)

    internal fun isMigrationWorkspaceName(name: String): Boolean = MIGRATION_WORKSPACE_NAME.matches(name)
}
