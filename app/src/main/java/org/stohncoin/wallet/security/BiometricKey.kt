package org.stohncoin.wallet.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A Keystore-backed AES key used to gate biometric unlock. The prompt carries a [Cipher] built
 * from this key; access is granted only when decryption of the stored token succeeds, so a
 * bypassed callback cannot unlock on its own.
 *
 * Pure JVM-free only where the Keystore allows: the key lives in AndroidKeyStore and cannot
 * exist off-device, so this object is exercised on a device or an emulator with a keystore.
 */
object BiometricKey {
    private const val KEY_ALIAS = "stohn_biometric_unlock"
    private const val TOKEN_FILE = "biometric_token.bin"
    private const val TOKEN_BYTES = 16

    /** Generates the key if it is missing. Returns null when the Keystore cannot provide one. */
    fun getOrCreateKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            if (existing != null) {
                // A key invalidated by a biometric change (or a stale key) must be replaced, not
                // reused: init() throws KeyPermanentlyInvalidatedException in that case.
                return try {
                    Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, existing)
                    existing
                } catch (e: Exception) {
                    try { ks.deleteEntry(KEY_ALIAS) } catch (ignored: Exception) { }
                    generateKey()
                }
            }
            generateKey()
        } catch (e: Exception) {
            null
        }
    }

    private fun generateKey(): SecretKey? = try {
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .setKeySize(256)
            .build()
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(spec)
        gen.generateKey()
    } catch (e: Exception) {
        null
    }

    /** True when a usable key and a stored token both exist. */
    fun isAvailable(context: Context): Boolean =
        getOrCreateKey() != null && File(context.filesDir, TOKEN_FILE).exists()

    /**
     * Creates a fresh token encrypted under the key and stores it. Returns false when the key or
     * the encryption cannot be produced, so the caller can keep biometric disabled.
     */
    fun createToken(context: Context): Boolean {
        val key = getOrCreateKey() ?: return false
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val token = ByteArray(TOKEN_BYTES).also { SecureRandom().nextBytes(it) }
            val ciphertext = cipher.doFinal(token)
            val iv = cipher.iv
            DataOutputStream(File(context.filesDir, TOKEN_FILE).outputStream()).use { out ->
                out.writeInt(iv.size)
                out.write(iv)
                out.writeInt(ciphertext.size)
                out.write(ciphertext)
            }
            true
        } catch (e: Exception) {
            delete(context)
            false
        }
    }

    /** Reads the stored IV and ciphertext. Returns null when the token file is missing or corrupt. */
    fun readToken(context: Context): Pair<ByteArray, ByteArray>? {
        val file = File(context.filesDir, TOKEN_FILE)
        if (!file.exists()) return null
        return try {
            DataInputStream(file.inputStream()).use { input ->
                val ivLen = input.readInt()
                val iv = ByteArray(ivLen).also { input.readFully(it) }
                val ctLen = input.readInt()
                val ct = ByteArray(ctLen).also { input.readFully(it) }
                iv to ct
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Attempts to decrypt the stored token with the given cipher. Returns true only when the
     * authentication tag verifies, which requires the Keystore key to be usable.
     */
    fun decryptWith(cipher: Cipher, context: Context): Boolean {
        val (iv, ct) = readToken(context) ?: return false
        return try {
            // The cipher was initialised by the caller with this key and IV.
            cipher.doFinal(ct) != null
        } catch (e: Exception) {
            false
        }
    }

    /** Removes the key and the stored token. */
    fun delete(context: Context) {
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (e: Exception) {
            // Best effort: a leftover key is harmless without its token.
        }
        File(context.filesDir, TOKEN_FILE).delete()
    }
}
