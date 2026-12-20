package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.stohncoin.wallet.BuildConfig
import org.stohncoin.wallet.runtime.TestnetPeer
import java.io.File

/**
 * Brings app-managed state forward after an APK or Play Store update.
 *
 * An update replaces the APK and keeps the app's data directory, so the wallet, chain, coins,
 * backups and address book are already preserved by Android. This class only handles what the app
 * itself must adapt between versions: preference formats and transient cache files.
 *
 * It deliberately receives only preferences and cache directories, never the app files directory,
 * so a migration cannot delete or rewrite a wallet or chain file. Every step is ordered, idempotent
 * and recorded only after it succeeds, so an interrupted update retries on the next start instead
 * of leaving half-migrated state behind.
 */
object AppUpdate {
    /** Current preference schema. Bump it and add the matching step in [migrations]. */
    const val SCHEMA_VERSION = 2

    internal const val UPDATE_PREFS = "stohn_app_update"
    internal const val WALLET_PREFS = "stohn_wallet"
    internal const val KEY_SCHEMA_VERSION = "schema_version"
    internal const val KEY_LAST_VERSION_CODE = "last_version_code"
    internal const val KEY_LAST_VERSION_NAME = "last_version_name"
    private const val KEY_TESTNET_PEER = "testnet_peer"
    private const val KEY_MAINNET_PEER = "mainnet_peer"
    private const val QR_SHARE_DIR = "qr-share"

    data class Result(
        val previousVersionCode: Int,
        val currentVersionCode: Int,
        val previousVersionName: String?,
        val currentVersionName: String,
        val previousSchema: Int,
        val schema: Int,
        val applied: List<Int>
    ) {
        /** True when a previously installed build was replaced and this start runs new code. */
        val updatedApp: Boolean get() = previousVersionCode in 1 until currentVersionCode

        /** True on the first launch after a fresh install. */
        val freshInstall: Boolean get() = previousVersionCode == 0
    }

    /** Ordered schema steps. Step N moves stored state from schema N-1 to schema N. */
    private fun migrations(
        walletPrefs: SharedPreferences,
        cacheDir: File
    ): List<Pair<Int, () -> Unit>> = listOf(
        // Schema 1: saved peers now carry a comma-separated list under stricter rules. Keep every
        // valid entry, drop duplicates and invalid leftovers from older builds.
        1 to {
            for (key in listOf(KEY_TESTNET_PEER, KEY_MAINNET_PEER)) {
                val raw = walletPrefs.getString(key, null) ?: continue
                val peers = TestnetPeer.peersOrEmpty(raw)
                walletPrefs.edit(commit = true) {
                    if (peers.isEmpty()) remove(key) else putString(key, peers.joinToString(","))
                }
            }
        },
        // Schema 2: remove only the temporary copies this app writes into the cache (shared QR
        // images, staged import and backup copies). The cache is disposable and is never the
        // wallet, chain or backup location.
        2 to {
            cacheDir.listFiles()?.forEach { entry ->
                if (entry.isFile && isTransientCacheFile(entry.name)) entry.delete()
            }
            File(cacheDir, QR_SHARE_DIR).listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    )

    /**
     * Runs every migration newer than the stored schema, then records the build that ran them.
     * A migration that throws leaves its marker untouched, so the next start retries it.
     */
    fun apply(
        updatePrefs: SharedPreferences,
        walletPrefs: SharedPreferences,
        cacheDir: File,
        currentVersionCode: Int,
        currentVersionName: String
    ): Result {
        val previousVersionCode = updatePrefs.getInt(KEY_LAST_VERSION_CODE, 0)
        val previousVersionName = updatePrefs.getString(KEY_LAST_VERSION_NAME, null)
        val previousSchema = updatePrefs.getInt(KEY_SCHEMA_VERSION, 0)
        val applied = mutableListOf<Int>()
        var schema = previousSchema
        // A build older than the stored state (sideloaded downgrade) runs no forward step and
        // leaves the newer schema marker alone, so the wallet data is untouched.
        for ((target, step) in migrations(walletPrefs, cacheDir)) {
            if (target <= schema) continue
            step()
            schema = target
            applied += target
            updatePrefs.edit(commit = true) { putInt(KEY_SCHEMA_VERSION, schema) }
        }
        updatePrefs.edit(commit = true) {
            putInt(KEY_SCHEMA_VERSION, schema)
            putInt(KEY_LAST_VERSION_CODE, maxOf(previousVersionCode, currentVersionCode))
            putString(KEY_LAST_VERSION_NAME, currentVersionName)
        }
        return Result(
            previousVersionCode = previousVersionCode,
            currentVersionCode = currentVersionCode,
            previousVersionName = previousVersionName,
            currentVersionName = currentVersionName,
            previousSchema = previousSchema,
            schema = schema,
            applied = applied
        )
    }

    /** Entry point the app calls on start, before any screen or node reads its preferences. */
    fun apply(context: Context): Result {
        val appContext = context.applicationContext
        return apply(
            updatePrefs = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE),
            walletPrefs = appContext.getSharedPreferences(WALLET_PREFS, Context.MODE_PRIVATE),
            cacheDir = appContext.cacheDir,
            currentVersionCode = BuildConfig.VERSION_CODE,
            currentVersionName = BuildConfig.VERSION_NAME
        )
    }

    /** The one-time notice shown after an update so the user knows the wallet was kept. */
    fun updatedMessage(previousVersionName: String?, currentVersionName: String): String =
        if (previousVersionName.isNullOrBlank()) {
            "Updated to $currentVersionName. Your wallet and coins are unchanged."
        } else {
            "Updated from $previousVersionName to $currentVersionName. Your wallet and coins are unchanged."
        }

    /** Cache files that are safe to drop: app-generated copies only, never user data. */
    fun isTransientCacheFile(name: String): Boolean =
        (name.startsWith("wallet-import-") && name.endsWith(".dat")) ||
            (name.startsWith("stohn-backup-") && (name.endsWith(".dat") || name.endsWith(".stohnbackup")))
}
