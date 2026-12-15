package org.stohncoin.wallet.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Keystore key that gates biometric unlock.
 *
 * The biometric prompt carries a [Cipher] built from this key. The app opens only when the cipher
 * the prompt returns completes an operation, which the Keystore allows only after a strong
 * biometric authenticated that key. A bypassed callback has no usable cipher.
 *
 * The key lives in AndroidKeyStore and cannot exist off-device, so the prompt round trip is
 * exercised on a device or an emulator with a keystore; see `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`.
 */
object BiometricKey {
    private const val KEY_ALIAS = "stohn_biometric_unlock"
    private val BLOCK = ByteArray(16)

    /**
     * A fresh encrypt cipher over the key, creating the key if it is missing or was invalidated
     * by a biometric enrollment change. Returns null when the Keystore cannot provide one.
     */
    fun createCipher(): Cipher? {
        val key = getOrCreateKey() ?: return null
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Completes the operation on the cipher from the prompt result. Returns true only when the
     * Keystore authorized this cipher; an unauthenticated or missing cipher throws or is null.
     */
    fun complete(cipher: Cipher?): Boolean = try {
        cipher?.doFinal(BLOCK) != null
    } catch (e: Exception) {
        false
    }

    /** Removes the key, so the next unlock creates and authenticates a new one. */
    fun delete() {
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (e: Exception) {
            // Best effort: a leftover key still needs a biometric prompt to be used.
        }
    }

    private fun getOrCreateKey(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null && isUsable(existing)) {
            existing
        } else {
            // A key invalidated by a biometric enrollment change must be replaced, not reused:
            // init() throws KeyPermanentlyInvalidatedException in that case.
            if (existing != null) ks.deleteEntry(KEY_ALIAS)
            generateKey()
        }
    } catch (e: Exception) {
        null
    }

    private fun isUsable(key: SecretKey): Boolean = try {
        Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key)
        true
    } catch (e: Exception) {
        false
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
}
