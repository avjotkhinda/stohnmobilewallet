package org.stohncoin.wallet.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BiometricKeyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Start each test with no token file.
        File(context.filesDir, "biometric_token.bin").delete()
    }

    @Test
    fun `readToken returns null when no token file exists`() {
        assertNull(BiometricKey.readToken(context))
    }

    @Test
    fun `readToken parses a written iv and ciphertext`() {
        val iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val ct = byteArrayOf(10, 20, 30)
        DataOutputStream(File(context.filesDir, "biometric_token.bin").outputStream()).use { out ->
            out.writeInt(iv.size)
            out.write(iv)
            out.writeInt(ct.size)
            out.write(ct)
        }

        val parsed = BiometricKey.readToken(context)
        assertNotNull(parsed)
        assertEquals(iv.toList(), parsed!!.first.toList())
        assertEquals(ct.toList(), parsed.second.toList())
    }

    @Test
    fun `readToken returns null on a truncated file`() {
        File(context.filesDir, "biometric_token.bin").writeBytes(byteArrayOf(0, 0, 0, 4))
        assertNull(BiometricKey.readToken(context))
    }

    @Test
    fun `delete removes the token file`() {
        File(context.filesDir, "biometric_token.bin").writeBytes(byteArrayOf(1, 2, 3))
        BiometricKey.delete(context)
        assertFalse(File(context.filesDir, "biometric_token.bin").exists())
    }

    @Test
    fun `isAvailable is false without a Keystore`() {
        // Robolectric has no AndroidKeyStore, so no key can be produced.
        assertFalse(BiometricKey.isAvailable(context))
    }

    @Test
    fun `createToken fails without a Keystore`() {
        assertFalse(BiometricKey.createToken(context))
        assertFalse(File(context.filesDir, "biometric_token.bin").exists())
    }
}
