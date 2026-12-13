package org.stohncoin.wallet.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Provides the AES key used to encrypt the address book at rest, held in the Android Keystore so it
 * cannot be extracted. Fail-closed: returns null when the keystore is unavailable, and a write with
 * no key is refused rather than falling back to plaintext. Existing encrypted data is preserved and
 * the UI reports the save failure.
 */
object AddressBookKey {
    private const val ALIAS = "stohn_addressbook_key"
    private const val TAG = "AddressBookKey"

    fun get(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(ALIAS, null) as? SecretKey) ?: generate()
        } catch (e: Exception) {
            // The write path refuses plaintext when this key is null, so the log must not claim a
            // fallback that never happens: it would send a reader looking for a plaintext book.
            runCatching { Log.e(TAG, "address-book key unavailable; encrypted writes are refused", e) }
            null
        }
    }

    private fun generate(): SecretKey? {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
