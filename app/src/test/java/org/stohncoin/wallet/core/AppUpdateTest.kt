package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * App updates keep app data, and these tests pin the guarantees the update steps rely on: stored
 * wallets and preferences survive a version change, cache cleanup touches only app-generated
 * copies, and a downgrade runs no forward step.
 */
@RunWith(RobolectricTestRunner::class)
class AppUpdateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun prefs(name: String): SharedPreferences {
        val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        p.edit().clear().commit()
        return p
    }

    private fun cacheDir(): File = File(context.cacheDir, "app-update-test").apply {
        deleteRecursively()
        mkdirs()
    }

    @Test
    fun upgradeNormalisesPeersAndCleansOnlyTemporaryCache() {
        val update = prefs(AppUpdate.UPDATE_PREFS)
        val wallet = prefs(AppUpdate.WALLET_PREFS)
        val data = File(context.filesDir, "app-update-wallet-sentinel.dat").apply { writeText("coins") }
        val walletFile = File(context.filesDir, "fullmode/stohn-data/wallets/stohn-wallet").apply {
            parentFile?.mkdirs()
            writeText("keys")
        }
        try {
            update.edit(commit = true) {
                putInt(AppUpdate.KEY_LAST_VERSION_CODE, 500)
                putString(AppUpdate.KEY_LAST_VERSION_NAME, "old")
                putInt(AppUpdate.KEY_SCHEMA_VERSION, 0)
            }
            wallet.edit(commit = true) {
                putString("mainnet_peer", " 64.23.178.66 , 1.2.3.999 , 64.23.178.66 ")
                putString("pending_send", "[sentinel]")
                putString("active_wallet_name_MAINNET", "stohn-wallet")
            }
            val cache = cacheDir()
            File(cache, "wallet-import-1.dat").writeText("x")
            File(cache, "stohn-backup-2.stohnbackup").writeText("x")
            File(cache, "stohn-backup-3.dat").writeText("x")
            File(cache, "keep-me.txt").writeText("x")
            File(cache, "qr-share").mkdirs()
            File(cache, "qr-share/old.png").writeText("x")

            val result = AppUpdate.apply(update, wallet, cache, currentVersionCode = 600, currentVersionName = "new")

            assertTrue(result.updatedApp)
            assertEquals(listOf(1, 2), result.applied)
            assertEquals(2, result.schema)
            assertEquals("64.23.178.66", wallet.getString("mainnet_peer", null))
            assertEquals("[sentinel]", wallet.getString("pending_send", null))
            assertEquals("stohn-wallet", wallet.getString("active_wallet_name_MAINNET", null))
            assertEquals("coins", data.readText())
            assertEquals("the update must not touch wallet files", "keys", walletFile.readText())
            assertFalse(File(cache, "wallet-import-1.dat").exists())
            assertFalse(File(cache, "stohn-backup-2.stohnbackup").exists())
            assertFalse(File(cache, "stohn-backup-3.dat").exists())
            assertFalse(File(cache, "qr-share/old.png").exists())
            assertTrue(File(cache, "keep-me.txt").isFile)
            assertEquals(600, update.getInt(AppUpdate.KEY_LAST_VERSION_CODE, 0))
            assertEquals(2, update.getInt(AppUpdate.KEY_SCHEMA_VERSION, 0))
        } finally {
            data.delete()
            walletFile.delete()
            File(context.cacheDir, "app-update-test").deleteRecursively()
        }
    }

    @Test
    fun secondStartAtSameVersionDoesNoWork() {
        val update = prefs(AppUpdate.UPDATE_PREFS)
        val wallet = prefs(AppUpdate.WALLET_PREFS)
        val cache = cacheDir()
        try {
            val first = AppUpdate.apply(update, wallet, cache, 600, "new")
            val second = AppUpdate.apply(update, wallet, cache, 600, "new")
            assertTrue(first.freshInstall)
            assertFalse(second.updatedApp)
            assertTrue(second.applied.isEmpty())
            assertEquals(2, second.schema)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun downgradeRunsNoStepsAndKeepsState() {
        val update = prefs(AppUpdate.UPDATE_PREFS)
        val wallet = prefs(AppUpdate.WALLET_PREFS)
        val cache = cacheDir()
        try {
            update.edit(commit = true) {
                putInt(AppUpdate.KEY_LAST_VERSION_CODE, 700)
                putInt(AppUpdate.KEY_SCHEMA_VERSION, 99)
            }
            wallet.edit(commit = true) { putString("mainnet_peer", "keep.example.org") }

            val result = AppUpdate.apply(update, wallet, cache, 600, "old")

            assertFalse(result.updatedApp)
            assertTrue(result.applied.isEmpty())
            assertEquals(700, update.getInt(AppUpdate.KEY_LAST_VERSION_CODE, 0))
            assertEquals(99, update.getInt(AppUpdate.KEY_SCHEMA_VERSION, 0))
            assertEquals("keep.example.org", wallet.getString("mainnet_peer", null))
        } finally {
            cache.deleteRecursively()
        }
    }
}
