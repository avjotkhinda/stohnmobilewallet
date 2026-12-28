package org.stohncoin.wallet.wallet

import java.io.File
import java.nio.file.Files

/**
 * Collects backup staging left behind by a process that died mid-export, mid-verify or
 * mid-restore.
 *
 * A normal run deletes its staging file or directory in a `finally` block, but a force-stop, a
 * crash or a low-memory kill bypasses that. The names below are the only staging shapes this app
 * creates, so purging them at a cold start (when no operation can be in flight) cannot touch a
 * live backup or any other app file.
 */
object BackupStagingCleanup {

    /** Prefix of the encrypted copy created while a saved backup is verified. */
    const val VERIFICATION_PREFIX = "stohn-backup-verify-"

    /** Directory and file prefixes this app creates for backup staging. */
    private val STAGING_PREFIXES = listOf(
        "stohn-backup-staging-",
        "stohn-restore-",
        "stohn-verify-",
        VERIFICATION_PREFIX,
        "backup-verify"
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
        purge(cacheDir, { it.deleteRecursively() }, onFailure)

    internal fun purge(
        cacheDir: File,
        delete: (File) -> Boolean,
        onFailure: (File, Throwable?) -> Unit
    ): Int {
        if (!cacheDir.isDirectory) return 0
        val canonicalCache = try {
            cacheDir.canonicalFile
        } catch (t: Throwable) {
            onFailure(cacheDir, t)
            return 0
        }
        if (Files.isSymbolicLink(cacheDir.toPath())) {
            onFailure(cacheDir, null)
            return 0
        }
        val entries = try {
            cacheDir.listFiles()
        } catch (t: Throwable) {
            onFailure(cacheDir, t)
            return 0
        } ?: return 0
        var removed = 0
        for (entry in entries) {
            if (!isStagingName(entry.name)) continue
            // Never follow a link out of the cache. Refuse it and report it instead.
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
            if (canonical.parentFile != canonicalCache) {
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

    private fun isStagingName(name: String): Boolean =
        STAGING_PREFIXES.any { name == it || name.startsWith(it) }
}
