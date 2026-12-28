package org.stohncoin.wallet.ui

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.wallet.BackupContainer
import org.stohncoin.wallet.wallet.BackupCrypto
import org.stohncoin.wallet.wallet.BackupManifest

@RunWith(RobolectricTestRunner::class)
class WalletSetupVerifyBackupTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val password = "correct horse battery staple"

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun buildBackup(file: File) {
        val wallet = ByteArray(128) { (it % 251).toByte() }
        val archive = File(temp.root, "wallet.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_WALLET))
            zip.write(wallet)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_MANIFEST))
            zip.write(
                BackupManifest.render("0.28.2-fullmode", "stohn-wallet", 123_456L, sha256Hex(wallet))
                    .toByteArray(Charsets.US_ASCII)
            )
            zip.closeEntry()
        }
        BackupCrypto.encrypt(archive, file, password.toCharArray())
        archive.delete()
    }

    private fun verify(name: String, givenPassword: String) = runCatching {
        val context: Context = ApplicationProvider.getApplicationContext()
        val backup = File(temp.root, "$name.stohnbackup")
        buildBackup(backup)
        runBlocking {
            verifySavedBackup(context, NodeController.get(context), Uri.fromFile(backup), givenPassword.toCharArray())
        }
    }

    @Test
    fun `a valid saved backup verifies`() {
        val result = verify("backup", password).getOrThrow()

        assertTrue(result.walletBytes > 0)
        assertTrue(result.walletSha256.isNotBlank())
    }

    @Test
    fun `a wrong password is refused`() {
        val failure = verify("backup2", "wrong password").exceptionOrNull()

        assertTrue("expected a failure but got $failure", failure != null)
    }
}
