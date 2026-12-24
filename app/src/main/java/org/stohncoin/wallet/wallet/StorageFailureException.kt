package org.stohncoin.wallet.wallet

import java.util.Locale

/**
 * A wallet or payment write failed because storage is full or the database could not be written.
 *
 * The message is safe to show: it names the operation and keeps the low-level detail as the
 * cause. Callers must leave wallet data and saved records as they are, so a failure cannot turn
 * into a partial or destructive write.
 */
open class StorageFailureException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * True when this error, or anything it wraps, reports a full disk or a failed wallet/database
 * write. The checks accept Core, SQLite and app-storage wording, so one detection rule covers
 * status RPC failures during sync and wallet or send-path writes.
 */
fun Throwable.reportsStorageFailure(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is StorageFailureException) return true
        val message = current.message?.lowercase(Locale.ROOT).orEmpty()
        if (isStorageMessage(message)) return true
        if (current is java.io.IOException &&
            (current.javaClass.simpleName.contains("Errno", ignoreCase = true) ||
                message.contains("errno 28") ||
                message.contains("errno=28") ||
                message.contains("errno 122") ||
                message.contains("errno=122") ||
                message.contains("space") ||
                message.contains("disk") ||
                message.contains("storage") ||
                message.contains("quota"))
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

private fun isStorageMessage(message: String): Boolean {
    if (message.isEmpty()) return false
    if (message.contains("no space left") ||
        message.contains("not enough space") ||
        message.contains("out of space") ||
        message.contains("out of disk space") ||
        message.contains("insufficient space") ||
        message.contains("file system full") ||
        message.contains("storage quota") ||
        message.contains("disk quota exceeded") ||
        message.contains("i/o error") ||
        message.contains("input/output error") ||
        message.contains("enospc") ||
        message.contains("disk full") ||
        message.contains("disk is full") ||
        message.contains("storage full") ||
        message.contains("storage is full") ||
        message.contains("database or disk is full") ||
        message.contains("sqlite_full") ||
        message.contains("database is full") ||
        message.contains("database full") ||
        message.contains("disk quota") ||
        message.contains("edquot") ||
        message.contains("read-only file system") ||
        message.contains("disk i/o error")
    ) {
        return true
    }
    val database = message.contains("database") || message.contains("sqlite") || message.contains("db")
    val wallet = message.contains("wallet")
    val write = message.contains("write") ||
        message.contains("writing") ||
        message.contains("wrote") ||
        message.contains("commit") ||
        message.contains("flush") ||
        message.contains("save") ||
        message.contains("persist")
    if ((database || wallet) && write) return true
    val disk = message.contains("disk") || message.contains("storage")
    return disk && (write || message.contains("fail") || message.contains("error"))
}
