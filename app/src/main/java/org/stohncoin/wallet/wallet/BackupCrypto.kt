package org.stohncoin.wallet.wallet

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-encrypted backup container. Plain wallet snapshots never leave this boundary.
 *
 * Container v3 (what [encrypt] writes):
 * ```
 * magic "STOHN-BACKUP-3" | version | kdf | logN | r | p | saltLen | salt | noncePrefix | chunkSize | plaintextLength
 * chunk i        : AES-GCM(key, nonce = noncePrefix|i, plaintext = chunk, aad = header|i|0|len)
 * terminal chunk : AES-GCM(key, nonce = noncePrefix|n, plaintext = empty, aad = header|n|1|0)
 * ```
 * Chunked AEAD keeps memory bounded whatever the wallet size, and binding the header, the chunk
 * index and the chunk length into the AAD means a truncated, reordered or spliced file cannot
 * decrypt. The terminal chunk authenticates the header even for an empty payload and makes
 * "nothing follows the last chunk" a verified fact.
 *
 * The key comes from scrypt ([Scrypt]) instead of PBKDF2, so each guess also costs 64 MiB.
 *
 * Container v2 is the same layout with the magic `STOHN-BACKUP-2` and a work factor of 32 MiB.
 * It stays readable through [decrypt] so backups from the previous release keep restoring, and
 * [migrateToLatest] re-encrypts one under the current cost. Container v1 stays readable too:
 * PBKDF2-HMAC-SHA256 (600k iterations) and one AES-GCM stream.
 */
object BackupCrypto {
    private val MAGIC_V1 = "STOHN-BACKUP-1".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "STOHN-BACKUP-2".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V3 = "STOHN-BACKUP-3".toByteArray(Charsets.US_ASCII)

    private const val VERSION_V1 = 1
    private const val VERSION_V2 = 2
    private const val VERSION_V3 = 3
    private const val KDF_SCRYPT = 1
    private const val SALT_BYTES = 16
    private const val NONCE_PREFIX_BYTES = 8
    private const val IV_BYTES = 12
    private const val KEY_BYTES = 32
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val TAG_BYTES = 16

    /**
     * scrypt N = 2^16, r = 8 costs 64 MiB per guess: twice the work of a v2 guess, and still
     * affordable on a phone because the cost is memory it already has to touch.
     */
    private const val LOG_N_V3 = 16

    /** The work factor every container v2 wrote. Read-only now, never written again. */
    private const val LOG_N_V2 = 15

    // The block size and parallelism of both profiles; only the memory cost differs between them.
    private const val SCRYPT_R = 8
    private const val SCRYPT_P = 1

    /** 1 MiB chunks: bounded memory, and damage is detected a chunk at a time. */
    private const val CHUNK_BYTES = 1 shl 20
    private const val MIN_CHUNK_BYTES = 64 * 1024
    private const val MAX_CHUNK_BYTES = 4 * 1024 * 1024

    /** magic + version + kdf + logN + r + p + saltLen + salt + noncePrefix + chunkSize + length. */
    private val HEADER_CHUNKED_BYTES = MAGIC_V3.size + 1 + 1 + 1 + 1 + 1 + 1 + SALT_BYTES +
        NONCE_PREFIX_BYTES + 4 + 8

    /** Default cap on how much a restore may write; callers pass their own in the app. */
    private const val DEFAULT_MAX_OUTPUT_BYTES = 600L * 1024 * 1024

    /** Writes a v3 container atomically; a failed export never leaves a partial file in place. */
    fun encrypt(input: File, output: File, password: CharArray) {
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        require(input.isFile) { "Backup input does not exist" }
        require(input.canonicalFile != output.canonicalFile) { "Backup input and output must differ" }
        val length = input.length()
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also(SecureRandom()::nextBytes)
        val header = headerChunked(MAGIC_V3, VERSION_V3, LOG_N_V3, salt, noncePrefix, CHUNK_BYTES, length)
        val temp = File(output.parentFile ?: File("."), ".${output.name}.${java.util.UUID.randomUUID()}.part")
        val key = Scrypt.derive(password, salt, 1 shl LOG_N_V3, SCRYPT_R, SCRYPT_P, KEY_BYTES)
        // Allocated inside the try so a failed allocation still reaches the wipe of the key.
        var plainBuffer: ByteArray? = null
        var cipherBuffer: ByteArray? = null
        try {
            plainBuffer = ByteArray(CHUNK_BYTES)
            cipherBuffer = ByteArray(CHUNK_BYTES + TAG_BYTES)
            val plain = plainBuffer
            val cipher = cipherBuffer
            temp.parentFile?.mkdirs()
            DataOutputStream(FileOutputStream(temp)).use { out ->
                out.write(header)
                DataInputStream(FileInputStream(input)).use { inputStream ->
                    var index = 0
                    var remaining = length
                    while (remaining > 0L) {
                        val take = minOf(remaining, CHUNK_BYTES.toLong()).toInt()
                        inputStream.readFully(plain, 0, take)
                        val sealed = sealInto(key, noncePrefix, index, header, plain, take, isLast = false, cipher)
                        out.write(cipher, 0, sealed)
                        remaining -= take
                        index++
                    }
                    val sealed = sealInto(key, noncePrefix, index, header, plain, 0, isLast = true, cipher)
                    out.write(cipher, 0, sealed)
                }
            }
            if (!temp.renameTo(output)) error("Unable to atomically install encrypted backup")
        } finally {
            key.fill(0)
            plainBuffer?.fill(0)
            cipherBuffer?.fill(0)
            if (temp.exists()) temp.delete()
        }
    }

    /** Decrypts atomically: authentication failure can never leave plaintext at the requested path. */
    fun decrypt(
        input: File,
        output: File,
        password: CharArray,
        maxOutputBytes: Long = DEFAULT_MAX_OUTPUT_BYTES
    ) {
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        require(input.isFile) { "Backup input does not exist" }
        require(input.canonicalFile != output.canonicalFile) { "Backup input and output must differ" }
        require(maxOutputBytes > 0L) { "Backup output limit must be positive" }
        val temp = File(output.parentFile ?: File("."), ".${output.name}.${java.util.UUID.randomUUID()}.part")
        try {
            DataInputStream(FileInputStream(input)).use { raw ->
                val magic = ByteArray(MAGIC_V1.size).also(raw::readFully)
                when {
                    magic.contentEquals(MAGIC_V3) ->
                        decryptChunked(raw, magic, password, temp, maxOutputBytes, VERSION_V3, LOG_N_V3)
                    magic.contentEquals(MAGIC_V2) ->
                        decryptChunked(raw, magic, password, temp, maxOutputBytes, VERSION_V2, LOG_N_V2)
                    magic.contentEquals(MAGIC_V1) -> decryptV1(raw, password, temp, maxOutputBytes)
                    else -> error("Invalid Stohn backup")
                }
            }
            if (!temp.renameTo(output)) error("Unable to atomically install restored backup")
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** True when [header] starts with a Stohn backup magic, so a picker can reject other files early. */
    fun hasBackupMagic(header: ByteArray): Boolean =
        listOf(MAGIC_V1, MAGIC_V2, MAGIC_V3).any { magic ->
            header.size >= magic.size && magic.indices.all { header[it] == magic[it] }
        }

    /**
     * The container format of [input]: 1, 2 or 3. Only the 14-byte magic is read, so this is cheap
     * and works without the passphrase. A file that is not a Stohn backup is refused.
     */
    fun containerVersion(input: File): Int {
        require(input.isFile) { "Backup input does not exist" }
        DataInputStream(FileInputStream(input)).use { raw ->
            val magic = ByteArray(MAGIC_V1.size).also(raw::readFully)
            return when {
                magic.contentEquals(MAGIC_V3) -> VERSION_V3
                magic.contentEquals(MAGIC_V2) -> VERSION_V2
                magic.contentEquals(MAGIC_V1) -> VERSION_V1
                else -> error("Invalid Stohn backup")
            }
        }
    }

    /** True when [input] can be opened but is not yet written under the current KDF cost. */
    fun needsMigration(input: File): Boolean = containerVersion(input) < VERSION_V3

    /**
     * Rewrites an older container as a v3 container, so a backup taken by an earlier release gets
     * the higher scrypt cost without the user picking a new passphrase.
     *
     * The input is decrypted to a temporary file beside [output] and encrypted again under the same
     * passphrase. A wrong passphrase or a damaged file fails before [output] is touched, and the
     * temporary plaintext is deleted on every path. A container that is already v3 is refused: the
     * caller can treat that as "nothing to do".
     */
    fun migrateToLatest(
        input: File,
        output: File,
        password: CharArray,
        maxOutputBytes: Long = DEFAULT_MAX_OUTPUT_BYTES
    ) {
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        require(input.isFile) { "Backup input does not exist" }
        require(input.canonicalFile != output.canonicalFile) { "Backup input and output must differ" }
        require(maxOutputBytes > 0L) { "Backup output limit must be positive" }
        require(containerVersion(input) < VERSION_V3) { "Backup is already the newest container format" }
        val plaintext = File(output.parentFile ?: File("."), ".${output.name}.${java.util.UUID.randomUUID()}.migrate")
        try {
            decrypt(input, plaintext, password, maxOutputBytes)
            encrypt(plaintext, output, password)
        } finally {
            if (plaintext.exists()) plaintext.delete()
        }
    }

    private fun decryptChunked(
        raw: DataInputStream,
        magic: ByteArray,
        password: CharArray,
        target: File,
        maxOutputBytes: Long,
        expectedVersion: Int,
        acceptedLogN: Int
    ) {
        // The AAD has to be byte-identical to what was written, so the header is re-read verbatim
        // and only then parsed.
        val rest = ByteArray(HEADER_CHUNKED_BYTES - magic.size).also(raw::readFully)
        val header = magic + rest
        val fields = ByteBuffer.wrap(rest)
        val version = fields.get().toInt() and 0xFF
        require(version == expectedVersion) { "Unsupported Stohn backup version $version" }
        val kdf = fields.get().toInt() and 0xFF
        require(kdf == KDF_SCRYPT) { "Unsupported Stohn backup key derivation" }
        val logN = fields.get().toInt() and 0xFF
        val r = fields.get().toInt() and 0xFF
        val p = fields.get().toInt() and 0xFF
        // The header names its own work factor, so it is attacker input. Only the profile this app
        // writes for this container version is accepted: a permissive range let a crafted file ask
        // for 512 MiB (logN 18, r 16) and derive a key with it before the passphrase was ever
        // checked. A v2 file must still name the v2 cost and a v3 file the v3 cost, so neither
        // version can be relabelled to make a guess cheaper or a restore heavier than it should be.
        require(logN == acceptedLogN && r == SCRYPT_R && p == SCRYPT_P) { "Invalid backup KDF parameters" }
        val saltLength = fields.get().toInt() and 0xFF
        require(saltLength == SALT_BYTES) { "Invalid backup salt length" }
        val salt = ByteArray(saltLength).also { fields.get(it) }
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also { fields.get(it) }
        val chunkBytes = fields.int
        require(chunkBytes in MIN_CHUNK_BYTES..MAX_CHUNK_BYTES) { "Invalid backup chunk size" }
        val length = fields.long
        require(length in 0L..maxOutputBytes) { "Decrypted backup exceeds safety limit" }

        val key = Scrypt.derive(password, salt, 1 shl logN, r, p, KEY_BYTES)
        // Allocated inside the try so a failed allocation still reaches the wipe of the key.
        var cipherBuffer: ByteArray? = null
        var plainBuffer: ByteArray? = null
        try {
            cipherBuffer = ByteArray(chunkBytes + TAG_BYTES)
            plainBuffer = ByteArray(chunkBytes)
            val cipher = cipherBuffer
            val plain = plainBuffer
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { out ->
                var index = 0
                var remaining = length
                while (remaining > 0L) {
                    val take = minOf(remaining, chunkBytes.toLong()).toInt()
                    raw.readFully(cipher, 0, take + TAG_BYTES)
                    val opened = openInto(key, noncePrefix, index, header, cipher, take + TAG_BYTES, take, isLast = false, plain)
                    out.write(plain, 0, opened)
                    remaining -= take
                    index++
                }
                raw.readFully(cipher, 0, TAG_BYTES)
                openInto(key, noncePrefix, index, header, cipher, TAG_BYTES, 0, isLast = true, plain)
                require(raw.read() == -1) { "Backup contains unexpected trailing data" }
                out.fd.sync()
            }
        } finally {
            key.fill(0)
            cipherBuffer?.fill(0)
            plainBuffer?.fill(0)
        }
    }

    /** Reads a backup written by an earlier release; the single-stream format is kept intact. */
    private fun decryptV1(raw: DataInputStream, password: CharArray, target: File, maxOutputBytes: Long) {
        val iterations = raw.readInt()
        require(iterations in 100_000..1_500_000) { "Invalid backup KDF parameters" }
        val saltLength = raw.readUnsignedByte()
        require(saltLength == SALT_BYTES) { "Invalid backup salt length" }
        val salt = ByteArray(saltLength).also(raw::readFully)
        val ivLength = raw.readUnsignedByte()
        require(ivLength == IV_BYTES) { "Invalid backup IV length" }
        val iv = ByteArray(ivLength).also(raw::readFully)
        val cipher = legacyCipher(Cipher.DECRYPT_MODE, password, salt, iv, iterations)
        target.parentFile?.mkdirs()
        CipherInputStream(raw, cipher).use { decrypted ->
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(64 * 1024)
                try {
                    var total = 0L
                    while (true) {
                        val n = decrypted.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= maxOutputBytes) { "Decrypted backup exceeds safety limit" }
                        out.write(buffer, 0, n)
                    }
                    out.fd.sync()
                } finally {
                    buffer.fill(0)
                }
            }
        }
    }

    private fun headerChunked(
        magic: ByteArray,
        version: Int,
        logN: Int,
        salt: ByteArray,
        noncePrefix: ByteArray,
        chunkBytes: Int,
        length: Long
    ): ByteArray =
        ByteBuffer.allocate(HEADER_CHUNKED_BYTES)
            .put(magic)
            .put(version.toByte())
            .put(KDF_SCRYPT.toByte())
            .put(logN.toByte())
            .put(SCRYPT_R.toByte())
            .put(SCRYPT_P.toByte())
            .put(SALT_BYTES.toByte())
            .put(salt)
            .put(noncePrefix)
            .putInt(chunkBytes)
            .putLong(length)
            .array()

    /**
     * Encrypts one chunk into [destination] and returns the number of bytes written. The caller
     * reuses one ciphertext buffer for the whole stream, so a v3 export or restore holds only one
     * chunk copy beside the scrypt array instead of allocating a new array per chunk.
     */
    private fun sealInto(
        key: ByteArray,
        noncePrefix: ByteArray,
        index: Int,
        header: ByteArray,
        data: ByteArray,
        length: Int,
        isLast: Boolean,
        destination: ByteArray
    ): Int {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce(noncePrefix, index)))
        cipher.updateAAD(aad(header, index, isLast, length))
        return cipher.doFinal(data, 0, length, destination, 0)
    }

    /** Decrypts one chunk into [destination] and returns the number of plaintext bytes written. */
    private fun openInto(
        key: ByteArray,
        noncePrefix: ByteArray,
        index: Int,
        header: ByteArray,
        cipherText: ByteArray,
        cipherLength: Int,
        plainLength: Int,
        isLast: Boolean,
        destination: ByteArray
    ): Int {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce(noncePrefix, index)))
        cipher.updateAAD(aad(header, index, isLast, plainLength))
        return try {
            cipher.doFinal(cipherText, 0, cipherLength, destination, 0)
        } catch (t: GeneralSecurityException) {
            throw SecurityException("Backup could not be authenticated: wrong password or damaged file", t)
        }
    }

    private fun aad(header: ByteArray, index: Int, isLast: Boolean, length: Int): ByteArray =
        ByteBuffer.allocate(header.size + 9)
            .put(header)
            .putInt(index)
            .put(if (isLast) 1 else 0)
            .putInt(length)
            .array()

    private fun nonce(noncePrefix: ByteArray, index: Int): ByteArray =
        ByteBuffer.allocate(IV_BYTES).put(noncePrefix).putInt(index).array()

    private fun legacyCipher(
        mode: Int,
        password: CharArray,
        salt: ByteArray,
        iv: ByteArray,
        iterations: Int
    ): Cipher {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            }
        } finally {
            key.fill(0)
        }
    }
}
