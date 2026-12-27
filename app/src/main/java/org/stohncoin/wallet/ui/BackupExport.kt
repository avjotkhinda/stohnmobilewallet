package org.stohncoin.wallet.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.core.NodeController
import java.io.File

/**
 * Writes an encrypted backup of the active wallet to [uri], the file the user picked in a save
 * dialog.
 *
 * This is the one save path for both the Backup screen and the wallet setup screen. A refused name
 * or a failed save deletes the empty document the picker created, so no half-written backup is left
 * behind. [password] is wiped before this returns, whether it succeeded or not.
 *
 * Failures are thrown: each screen turns them into the message it shows.
 */
internal suspend fun saveWalletBackupToUri(
    context: Context,
    node: NodeController,
    uri: Uri,
    password: CharArray
) {
    val encryptedFile = File(context.cacheDir, "stohn-backup-${System.currentTimeMillis()}.dat")
    try {
        node.createWalletBackup(encryptedFile, password)
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri)?.use { output ->
                encryptedFile.inputStream().use { it.copyTo(output) }
            } ?: error("Unable to write the backup file")
        }
    } catch (t: Throwable) {
        // CreateDocument has already made the file, so a failed save removes it instead of leaving
        // an empty document where the user expects a backup.
        discardCreatedDocument(context, uri)
        throw t
    } finally {
        password.fill('\u0000')
        encryptedFile.delete()
    }
}

/** Removes the empty document a save picker created when the save does not finish. */
internal suspend fun discardCreatedDocument(context: Context, uri: Uri) {
    withContext(Dispatchers.IO) {
        val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            .getOrDefault(false)
        if (!deleted) runCatching { context.contentResolver.delete(uri, null, null) }
    }
}
