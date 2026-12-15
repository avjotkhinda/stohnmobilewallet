package org.stohncoin.wallet.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The key lives in AndroidKeyStore, which the JVM does not have, so only the no-Keystore
 * refusals are pinned here. The prompt round trip and enrollment invalidation need a device;
 * see `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`.
 */
class BiometricKeyTest {

    @Test
    fun `createCipher returns null without a Keystore`() {
        assertNull(BiometricKey.createCipher())
    }

    @Test
    fun `complete is false without a cipher from the prompt`() {
        assertFalse(BiometricKey.complete(null))
    }

    @Test
    fun `delete does not throw without a Keystore`() {
        BiometricKey.delete()
    }
}
