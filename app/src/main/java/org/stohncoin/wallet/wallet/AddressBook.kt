package org.stohncoin.wallet.wallet

import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * App-level address-book labels, persisted in `filesDir/addressbook/labels.json`.
 *
 * Core's own wallet keeps its own address labels inside the wallet database. Those travel with
 * the wallet on import/migration and are intentionally separate from this file, which is the
 * app's user-facing labels that the UI can show without loading the wallet.
 */
data class AddressBookLabel(
    val raw: String,
    val label: String
)

/** Round-trips `labels.json` without depending on any JSON library. */
/** Why an address-book load ended the way it did. */
sealed class AddressBookLoadState {
    class Loaded(val book: AddressBook) : AddressBookLoadState()
    object Empty : AddressBookLoadState()
    object KeystoreUnavailable : AddressBookLoadState()
    object Corrupted : AddressBookLoadState()
    object DecryptionFailed : AddressBookLoadState()
}


data class AddressBook(val labels: List<AddressBookLabel>) {
    companion object {
        private const val FILENAME = "labels.json"

        /** Root directory under filesDir that holds every wallet's address book. */
        const val DIR_NAME = "addressbook"

        /**
         * Directory for one wallet on one network, so labels never mix between wallets.
         *
         * The wallet name is URL-encoded and prefixed, so a wallet name can never be a path
         * segment such as `..` or contain a path separator.
         */
        fun scopedDir(filesDir: File, network: String, walletName: String?): File {
            val safeNetwork = network.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val wallet = walletName?.trim().orEmpty().ifEmpty { "default" }
            val encoded = URLEncoder.encode(wallet, "UTF-8").replace("+", "%20")
            return File(File(File(filesDir, DIR_NAME), safeNetwork), "wallet-$encoded")
        }

        /**
         * Directory for [network] and [walletName]. When [claimLegacy] is true for the fixed legacy
         * owner and the old shared `addressbook/labels.json` still exists, it is copied into this
         * wallet's directory and the old file is removed only after the copy is in place. Other
         * wallets leave the old file alone, so older labels stay with one wallet and never appear
         * in another.
         */
        fun scopedDir(
            filesDir: File,
            network: String,
            walletName: String?,
            claimLegacy: Boolean
        ): File = scopedDir(filesDir, network, walletName, claimLegacy, ::copyLegacyFile)

        internal fun scopedDir(
            filesDir: File,
            network: String,
            walletName: String?,
            claimLegacy: Boolean,
            legacyCopier: (File, File) -> Unit
        ): File {
            val dir = scopedDir(filesDir, network, walletName)
            if (!claimLegacy) return dir
            val legacy = File(File(filesDir, DIR_NAME), FILENAME)
            val target = File(dir, FILENAME)
            if (!legacy.isFile) return dir
            if (target.exists()) {
                when {
                    sameBytes(legacy, target) -> {
                        // A crash after the rename left the old book behind. Finish the cleanup so
                        // the old labels do not stay on the device.
                        runCatching { Files.deleteIfExists(legacy.toPath()) }
                        return dir
                    }
                    // A partial or damaged target from an interrupted copy must not block the
                    // migration; a readable target is real data and wins over the old book.
                    !isCompleteBook(target) -> runCatching { target.delete() }
                    else -> return dir
                }
            }
            dir.mkdirs()
            val copied = runCatching { legacyCopier(legacy, target) }.isSuccess && target.isFile
            if (!copied) {
                // A failed copy must not leave a partial target or temp file that looks claimed.
                runCatching { if (target.exists()) target.delete() }
                runCatching { File(dir, "$FILENAME.tmp").delete() }
                return dir
            }
            // The old book is deleted only after the complete new copy is in place.
            runCatching { Files.deleteIfExists(legacy.toPath()) }
            return dir
        }

        /** True when both files hold the same bytes. */
        private fun sameBytes(a: File, b: File): Boolean = runCatching {
            a.length() == b.length() && a.readBytes().contentEquals(b.readBytes())
        }.getOrDefault(false)

        /** True when [file] holds a complete, readable book. */
        private fun isCompleteBook(file: File): Boolean = runCatching {
            parse(String(file.readBytes(), Charsets.UTF_8))
        }.isSuccess

        private fun copyLegacyFile(legacy: File, target: File) {
            val tmp = File(target.parentFile, "$FILENAME.tmp")
            legacy.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out)
                    out.flush()
                    out.fd.sync()
                }
            }
            // The target appears only when the full synced copy is in place. If the filesystem
            // cannot do an atomic rename, the old book stays and a later read tries again.
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }

        /** Sensible bounds for a user-edited address book. */
        private const val MAX_ADDRESS_BOOK_TEXT_LENGTH = 1_048_576
        private const val MAX_ADDRESS_BOOK_ENTRIES = 10_000

        private const val IV_LEN = 12

        /** Leading bytes of an encrypted book: the file format's own marker. */
        private val MAGIC = "SAB1".toByteArray(Charsets.US_ASCII)

        /**
         * Reads the book, decrypting it when [key] is given and the file is encrypted. A plaintext
         * (legacy) file is still read so an existing book is not lost, and is migrated to the
         * encrypted form when [key] is available. With no [key], a plaintext book is still read,
         * but [save] refuses to write plaintext unless [save]'s `plaintextOk` is set for backup
         * staging; a device whose keystore is unavailable keeps the existing encrypted file.
         *
         * Callers that must tell an empty book apart from an unreadable one use [loadState].
         */
        fun load(dir: File, key: SecretKey? = null): AddressBook =
            when (val state = loadState(dir, key)) {
                is AddressBookLoadState.Loaded -> state.book
                else -> AddressBook(emptyList())
            }

        /** Reads the book and reports exactly which state it ended in. */
        fun loadState(dir: File, key: SecretKey? = null, migratePlaintext: Boolean = true): AddressBookLoadState {
            val file = File(dir, FILENAME)
            if (!file.isFile) return AddressBookLoadState.Empty
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return AddressBookLoadState.Corrupted
            if (bytes.isEmpty() || bytes.all { it.toInt() and 0xff in setOf(0x20, 0x09, 0x0a, 0x0d) }) {
                return AddressBookLoadState.Empty
            }
            // An encrypted file carries the marker, so its bytes cannot be mistaken for a book. A file
            // written before the marker existed has no such prefix, and its first byte is a plaintext
            // '{' or the first byte of a random IV - which is a '{' for one encrypted book in 256.
            // A plaintext read is therefore believed only when it parses; anything else is retried as
            // ciphertext. Sniffing alone returned an empty book for those, losing every label.
            val marked = isEncrypted(bytes)
            val body = if (marked) bytes.copyOfRange(MAGIC.size, bytes.size) else bytes
            val plainCandidate = !marked && body.isNotEmpty() && body[0] == '{'.code.toByte()
            if (plainCandidate) {
                val plain = runCatching { parse(String(body, Charsets.UTF_8)) }.getOrNull()
                if (plain != null) {
                    // Migrate a legacy plaintext book to encrypted storage on first read.
                    if (key != null && migratePlaintext) runCatching { save(dir, plain.labels, key) }
                    return AddressBookLoadState.Loaded(plain)
                }
            }
            if (key == null) {
                // An unmarked file that starts with '{' is damaged plaintext. Anything else may be
                // an encrypted book written before the marker existed, which needs the key.
                return if (plainCandidate) AddressBookLoadState.Corrupted else AddressBookLoadState.KeystoreUnavailable
            }
            val text = runCatching { decrypt(body, key) }.getOrNull()
                ?: return if (marked || !plainCandidate) AddressBookLoadState.DecryptionFailed else AddressBookLoadState.Corrupted
            if (text.isBlank()) return AddressBookLoadState.Corrupted
            val parsed = runCatching { parse(text) }.getOrNull() ?: return AddressBookLoadState.Corrupted
            return AddressBookLoadState.Loaded(parsed)
        }

        internal fun parse(text: String): AddressBook {
            // Sensible bounds: a book is user data, but an unbounded read is a denial-of-service
            // vector. Reject oversized or entry-heavy input atomically instead of parsing it.
            check(text.length <= MAX_ADDRESS_BOOK_TEXT_LENGTH) { "Address book is corrupted" }
            val list = mutableListOf<AddressBookLabel>()
            var i = 0
            val n = text.length

            // {"labels":[
            val headOk = n >= 11 &&
                text[0] == '{' && text[1] == '"' && text[2] == 'l' && text[3] == 'a' &&
                text[4] == 'b' && text[5] == 'e' && text[6] == 'l' && text[7] == 's' &&
                text[8] == '"' && text[9] == ':' && text[10] == '['
            check(headOk) { "Address book is corrupted" }
            i = 11

            while (i < n) {
                when {
                    text[i] == ']' -> break  // leave i at ']'
                    text[i] == ',' -> { i++; continue }
                    else -> {
                        check(text[i] == '{') { "Address book is corrupted" }
                        i++ // skip {
                        // "raw":"
                        check(i + 6 <= n && text[i] == '"' && text[i + 1] == 'r' && text[i + 2] == 'a' && text[i + 3] == 'w' && text[i + 4] == '"' && text[i + 5] == ':') { "Address book is corrupted" }
                        i += 6 // skip "raw":
                        check(i < n && text[i] == '"') { "Address book is corrupted" }
                        i++ // skip opening "
                        val raw = StringBuilder()
                        while (true) {
                            check(i < n) { "Address book is corrupted" }
                            val c = text[i]
                            if (c == '"') break
                            if (c == '\\') {
                                check(i + 1 < n) { "Address book is corrupted" }
                                when (text[i + 1]) {
                                    '"' -> raw.append('"')
                                    '\\' -> raw.append('\\')
                                    'n' -> raw.append('\n')
                                    'r' -> raw.append('\r')
                                    't' -> raw.append('\t')
                                    else -> error("Address book is corrupted")
                                }
                                i += 2
                            } else {
                                raw.append(c)
                                i++
                            }
                        }
                        i++ // skip closing "
                        // ,"label":"  (10 chars: comma + "label" key + : + opening quote of value)
                        val separatorOk = i + 10 <= n &&
                            text[i] == ',' && text[i + 1] == '"' && text[i + 2] == 'l' &&
                            text[i + 3] == 'a' && text[i + 4] == 'b' && text[i + 5] == 'e' &&
                            text[i + 6] == 'l' && text[i + 7] == '"' && text[i + 8] == ':' &&
                            text[i + 9] == '"'
                        check(separatorOk) { "Address book is corrupted" }
                        i += 10 // skip ,"label":"
                        // now at first char of label VALUE
                        val label = StringBuilder()
                        while (true) {
                            check(i < n) { "Address book is corrupted" }
                            val c = text[i]
                            if (c == '"') break
                            if (c == '\\') {
                                check(i + 1 < n) { "Address book is corrupted" }
                                when (text[i + 1]) {
                                    '"' -> label.append('"')
                                    '\\' -> label.append('\\')
                                    'n' -> label.append('\n')
                                    'r' -> label.append('\r')
                                    't' -> label.append('\t')
                                    else -> error("Address book is corrupted")
                                }
                                i += 2
                            } else {
                                label.append(c)
                                i++
                            }
                        }
                        i++ // skip closing "
                        check(i < n && text[i] == '}') { "Address book is corrupted" }
                        i++ // skip }
                        check(list.size < MAX_ADDRESS_BOOK_ENTRIES) { "Address book is corrupted" }
                        list.add(AddressBookLabel(raw.toString(), label.toString()))
                    }
                }
            }
            // ]}
            // Guarded like every check above it: without the bound, a file that ends at ']'
            // throws StringIndexOutOfBounds instead of the corruption this function promises.
            check(i + 1 < n && text[i] == ']' && text[i + 1] == '}') { "Address book is corrupted" }
            i += 2 // skip ]}
            return AddressBook(list)
        }

        /**
         * Writes the book, encrypted when [key] is given.
         *
         * Fail-closed: with no key the write is refused unless [plaintextOk] is set, and even then
         * it will not replace an encrypted book. A transient Keystore failure therefore cannot
         * create a plaintext copy or overwrite the readable encrypted one; the caller reports the
         * save failure instead. The one plaintext caller is the backup staging directory, which
         * lives in cache and is packaged into the encrypted container.
         *
         * An existing encrypted book that cannot be read is never replaced by a normal save: it
         * may hold every saved name, so it must be recovered or explicitly discarded first.
         */
        fun save(
            dir: File,
            labels: List<AddressBookLabel>,
            key: SecretKey? = null,
            plaintextOk: Boolean = false,
            replaceUnreadable: Boolean = false
        ): AddressBook {
            require(labels.all { it.raw.isNotBlank() && it.label.isNotBlank() }) { "Invalid address-book labels" }
            val existing = File(dir, FILENAME)
            if (key == null) {
                check(plaintextOk) { "Address-book encryption is unavailable; refusing to write plaintext" }
                check(!existing.isFile || !isEncrypted(existing.readBytes())) {
                    "Address-book encryption is unavailable; refusing to replace the encrypted book"
                }
            } else if (existing.isFile && !replaceUnreadable) {
                val state = loadState(dir, key, migratePlaintext = false)
                check(state !is AddressBookLoadState.Corrupted && state !is AddressBookLoadState.DecryptionFailed) {
                    "Address book is unreadable; refusing to replace it"
                }
            }
            dir.mkdirs()
            val sb = StringBuilder()
            sb.append("{\"labels\":[")
            labels.forEachIndexed { idx, l ->
                if (idx > 0) sb.append(",")
                sb.append("{\"raw\":\"")
                sb.append(escape(l.raw))
                sb.append("\",\"label\":\"")
                sb.append(escape(l.label))
                sb.append("\"}")
            }
            sb.append("]}")
            val plaintext = sb.toString()
            val target = File(dir, FILENAME)
            val tmp = File(dir, "$FILENAME.tmp")
            if (key == null) {
                FileOutputStream(tmp).use { out ->
                    out.write(plaintext.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
            } else {
                val bytes = encrypt(plaintext, key)
                FileOutputStream(tmp).use { out ->
                    out.write(MAGIC)
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                // Same-directory move normally supports an atomic replace. If a filesystem does
                // not, replace in one move rather than deleting the old file first.
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            return AddressBook(labels)
        }

        /** True when [bytes] start with the encrypted file's own marker. */
        internal fun isEncrypted(bytes: ByteArray): Boolean =
            bytes.size >= MAGIC.size && bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

        private fun encrypt(plaintext: String, key: SecretKey): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return iv + ct
        }

        private fun decrypt(data: ByteArray, key: SecretKey): String {
            require(data.size > IV_LEN) { "Address book is corrupted" }
            val iv = data.copyOfRange(0, IV_LEN)
            val ct = data.copyOfRange(IV_LEN, data.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return String(cipher.doFinal(ct), Charsets.UTF_8)
        }

        private fun escape(s: String): String {
            val sb = StringBuilder()
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }
    }

    /** Returns the label for [raw], or null when the address has no saved label. */
    fun labelFor(raw: String): String? = labels.firstOrNull { it.raw == raw }?.label

    /** All saved raw addresses. */
    val addressSet: Set<String> get() = labels.map { it.raw }.toSet()
}
