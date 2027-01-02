package org.stohncoin.wallet.wallet

import java.io.File
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.stohncoin.wallet.security.Utf8Chars

/**
 * Checks a wallet passkey against the encrypted master key record from Core's wallet tool dump.
 *
 * Core encrypts the master key with AES-256-CBC using a key and IV derived from the passkey and
 * salt with repeated SHA-512 (derivation method 0). A correct passkey decrypts the record to the
 * 32-byte master key; a wrong passkey fails the padding check. Only the encrypted `mkey` record
 * is read, never a plaintext key.
 */
internal object CoreWalletPassphrase {
    private const val MAX_ITERATIONS = 10_000_000L
    private const val MASTER_KEY_SIZE = 32
    private const val WALLET_CRYPTO_KEY_SIZE = 32
    private const val WALLET_CRYPTO_SALT_SIZE = 8

    private class MasterKey(
        val cryptedKey: ByteArray,
        val salt: ByteArray,
        val derivationMethod: Long,
        val iterations: Long
    )

    private class Reader(private val data: ByteArray) {
        var pos = 0
            private set

        fun uint32Le(): Long? {
            if (pos + 4 > data.size) return null
            val value = (data[pos].toLong() and 0xff) or
                ((data[pos + 1].toLong() and 0xff) shl 8) or
                ((data[pos + 2].toLong() and 0xff) shl 16) or
                ((data[pos + 3].toLong() and 0xff) shl 24)
            pos += 4
            return value
        }

        fun bytes(count: Int): ByteArray? {
            if (count < 0 || count > data.size - pos) return null
            val out = data.copyOfRange(pos, pos + count)
            pos += count
            return out
        }

        fun compactSize(): Int? {
            if (pos >= data.size) return null
            val first = data[pos++].toInt() and 0xff
            val value: Long = when {
                first < 0xfd -> first.toLong()
                first == 0xfd -> {
                    if (pos + 2 > data.size) return null
                    val value = (data[pos].toLong() and 0xff) or ((data[pos + 1].toLong() and 0xff) shl 8)
                    pos += 2
                    if (value < 0xfd) return null
                    value
                }
                first == 0xfe -> {
                    val value = uint32Le() ?: return null
                    if (value < 0x10000L) return null
                    value
                }
                else -> return null
            }
            if (value < 0 || value > Int.MAX_VALUE) return null
            return value.toInt()
        }
    }

    private fun parseMasterKey(value: ByteArray): MasterKey? {
        val reader = Reader(value)
        val cryptedLen = reader.compactSize() ?: return null
        if (cryptedLen <= 0 || cryptedLen % 16 != 0) return null
        val crypted = reader.bytes(cryptedLen) ?: return null
        val saltLen = reader.compactSize() ?: return null
        if (saltLen != WALLET_CRYPTO_SALT_SIZE) return null
        val salt = reader.bytes(saltLen) ?: return null
        val method = reader.uint32Le() ?: return null
        if (method != 0L) return null
        val iterations = reader.uint32Le() ?: return null
        if (iterations !in 1..MAX_ITERATIONS) return null
        val otherLen = reader.compactSize() ?: return null
        if (otherLen != 0) return null
        if (reader.bytes(otherLen) == null) return null
        if (reader.pos != value.size) return null
        return MasterKey(crypted, salt, method, iterations)
    }

    /** Returns the encrypted `mkey` record value from a Core wallet tool dump, or null if absent. */
    fun findMasterKeyValue(dump: File): ByteArray? {
        dump.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val comma = line.indexOf(',')
                if (comma <= 0) continue
                val key = decodeHex(line.substring(0, comma)) ?: continue
                if (key.size != 9 || key[0].toInt() != 4) continue
                if (String(key, 1, 4, Charsets.US_ASCII) != "mkey") continue
                return decodeHex(line.substring(comma + 1))
            }
        }
        return null
    }

    /** True when [passphrase] decrypts [masterKeyValue] to a 32-byte master key. */
    fun matches(masterKeyValue: ByteArray, passphrase: CharArray): Boolean {
        val master = parseMasterKey(masterKeyValue) ?: return false
        val password = Utf8Chars.toBytes(passphrase)
        val buffer = ByteArray(64)
        val key = ByteArray(WALLET_CRYPTO_KEY_SIZE)
        val iv = ByteArray(16)
        var plain: ByteArray? = null
        try {
            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(password)
            digest.update(master.salt)
            digest.digest(buffer, 0, buffer.size)
            var round = 1L
            while (round < master.iterations) {
                digest.update(buffer)
                digest.digest(buffer, 0, buffer.size)
                round++
            }
            System.arraycopy(buffer, 0, key, 0, key.size)
            System.arraycopy(buffer, key.size, iv, 0, iv.size)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            plain = try {
                cipher.doFinal(master.cryptedKey)
            } catch (e: GeneralSecurityException) {
                null
            } ?: return false
            return plain.size == MASTER_KEY_SIZE
        } finally {
            password.fill(0)
            buffer.fill(0)
            key.fill(0)
            iv.fill(0)
            plain?.fill(0)
        }
    }

    private fun decodeHex(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val digits = text
        val out = ByteArray(digits.length / 2)
        for (i in out.indices) {
            val high = hexDigit(digits[i * 2]) ?: return null
            val low = hexDigit(digits[i * 2 + 1]) ?: return null
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun hexDigit(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }
}
