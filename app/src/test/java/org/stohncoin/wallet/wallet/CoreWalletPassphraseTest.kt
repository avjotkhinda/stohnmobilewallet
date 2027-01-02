package org.stohncoin.wallet.wallet

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreWalletPassphraseTest {
    @Test
    fun theCorrectPassphraseMatchesTheMasterKeyRecord() {
        val value = CoreMasterKeyFixture.masterKeyValue("correct horse battery staple")

        assertTrue(CoreWalletPassphrase.matches(value, "correct horse battery staple".toCharArray()))
    }

    @Test
    fun aWrongPassphraseDoesNotMatchTheMasterKeyRecord() {
        val value = CoreMasterKeyFixture.masterKeyValue("correct horse battery staple")

        assertFalse(CoreWalletPassphrase.matches(value, "wrong passphrase".toCharArray()))
    }

    @Test
    fun anUnsupportedDerivationMethodIsRefused() {
        val value = CoreMasterKeyFixture.masterKeyValue("passphrase", method = 1)

        assertFalse(CoreWalletPassphrase.matches(value, "passphrase".toCharArray()))
    }

    @Test
    fun aWrongSaltLengthIsRefused() {
        val value = CoreMasterKeyFixture.masterKeyValue("passphrase", salt = byteArrayOf(1, 2, 3, 4))

        assertFalse(CoreWalletPassphrase.matches(value, "passphrase".toCharArray()))
    }

    @Test
    fun aTruncatedRecordIsRefused() {
        val value = CoreMasterKeyFixture.masterKeyValue("passphrase")

        assertFalse(CoreWalletPassphrase.matches(value.copyOf(value.size - 3), "passphrase".toCharArray()))
    }

    @Test
    fun theEncryptedMasterKeyIsFoundInAWalletDump() {
        val dump = File.createTempFile("core-wallet-dump", ".txt")
        try {
            dump.writeText("# header\n" + CoreMasterKeyFixture.dumpFor("passphrase") + "\nchecksum,00\n")
            val value = CoreWalletPassphrase.findMasterKeyValue(dump)
            assertNotNull("the mkey record must be read from the dump", value)
            assertTrue(CoreWalletPassphrase.matches(value!!, "passphrase".toCharArray()))
        } finally {
            dump.delete()
        }
    }

    @Test
    fun aDumpWithoutMasterKeyReturnsNull() {
        val dump = File.createTempFile("core-wallet-dump", ".txt")
        try {
            dump.writeText("046b657901000000,0102\n")
            assertNull(CoreWalletPassphrase.findMasterKeyValue(dump))
        } finally {
            dump.delete()
        }
    }

    @Test
    fun differentPassphrasesWithTheSameSaltDeriveDifferentKeys() {
        val first = CoreMasterKeyFixture.masterKeyValue("passphrase one")
        val second = CoreMasterKeyFixture.masterKeyValue("passphrase two")

        assertFalse(first.contentEquals(second))
        assertEquals(true, CoreWalletPassphrase.matches(first, "passphrase one".toCharArray()))
        assertFalse(CoreWalletPassphrase.matches(second, "passphrase one".toCharArray()))
    }
}
