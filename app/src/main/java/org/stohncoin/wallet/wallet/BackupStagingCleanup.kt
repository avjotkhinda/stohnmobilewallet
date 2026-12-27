package org.stohncoin.wallet.wallet

import java.io.File

/**
 * Collects plaintext backup staging left behind by a process that died mid-export or mid-restore.
 *
 * A normal run deletes its staging directory in a `finally` block, but a force-stop, a crash or a
 * low-memory kill bypasses that. The names below are the only staging shapes this app creates, so
 * purging them at a cold start (when no operation can be in flight) cannot touch a live backup or
 * any other app file.
 */
object BackupStagingCleanup {

    /** Directory names this app creates for plaintext backup staging. */
    private val STAGING_PREFIXES = listOf(
        "stohn-backup-staging-",
        "stohn-restore-",
        "stohn-verify-",
        "backup-verify"
    )

    /**
     * Deletes stale staging entries directly under [cacheDir]. Returns how many were removed.
     * Only direct children of [cacheDir] whose names match a known staging shape are touched, and
     * the cache directory itself must be a real directory, so a doctored path cannot widen the
     * delete.
     */
    fun purge(cacheDir: File): Int {
        if (!cacheDir.isDirectory) return 0
        if (cacheDir.canonicalFile != cacheDir.absoluteFile.canonicalFile) return 0
        val entries = cacheDir.listFiles().orEmpty()
        var removed = 0
        for (entry in entries) {
            if (!isStagingName(entry.name)) continue
            if (entry.canonicalFile.parentFile != cacheDir.canonicalFile) continue
            if (entry.deleteRecursively()) removed++
        }
        return removed
    }

    private fun isStagingName(name: String): Boolean =
        STAGING_PREFIXES.any { name == it || name.startsWith(it) }
}
