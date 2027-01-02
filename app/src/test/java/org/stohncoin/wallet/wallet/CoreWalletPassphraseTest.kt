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

    @Test
    fun nonCanonicalCompactSizeLengthsAreRefused() {
        val value = CoreMasterKeyFixture.masterKeyValue("passphrase")
        val crypted = value.copyOfRange(1, 49)
        val rest = value.copyOfRange(49, value.size)
        val withTwoBytes = byteArrayOf(0xfd.toByte(), 48, 0) + crypted + rest
        val withFourBytes = byteArrayOf(0xfe.toByte(), 48, 0, 0, 0) + crypted + rest

        assertFalse(CoreWalletPassphrase.matches(withTwoBytes, "passphrase".toCharArray()))
        assertFalse(CoreWalletPassphrase.matches(withFourBytes, "passphrase".toCharArray()))
    }

    @Test
    fun malformedCompactSizeAndRecordBoundsAreRefused() {
        val value = CoreMasterKeyFixture.masterKeyValue("passphrase")
        val rest = value.copyOfRange(49, value.size)
        val badRecords = listOf(
            byteArrayOf(),
            byteArrayOf(48),
            value.copyOfRange(0, 49),
            value.copyOfRange(0, 50),
            value.copyOfRange(0, 58),
            value.copyOfRange(0, 62),
            value.copyOfRange(0, 66),
            value.copyOfRange(0, 66) + byteArrayOf(1),
            value + byteArrayOf(0),
            byteArrayOf(0xfd.toByte(), 48),
            byteArrayOf(0xfe.toByte(), 48),
            byteArrayOf(0xff.toByte()),
            byteArrayOf(1, 0) + rest,
            CoreMasterKeyFixture.masterKeyValue("passphrase", iterations = 0),
            CoreMasterKeyFixture.masterKeyValue("passphrase", iterations = 10_000_001)
        )

        badRecords.forEach { record ->
            assertFalse("record must be refused", CoreWalletPassphrase.matches(record, "passphrase".toCharArray()))
        }
    }

    @Test
    fun invalidDumpLinesAreSkippedAndUppercaseHexIsRead() {
        val bad = File.createTempFile("core-wallet-dump", ".txt")
        val uppercase = File.createTempFile("core-wallet-dump", ".txt")
        try {
            bad.writeText(
                listOf(
                    "1,00",
                    "zz,00",
                    "0g,00",
                    "0361626364,00",
                    "046d6b6578,00"
                ).joinToString("\n")
            )
            assertNull(CoreWalletPassphrase.findMasterKeyValue(bad))

            bad.writeText("046d6b6579,zz\n")
            assertNull(CoreWalletPassphrase.findMasterKeyValue(bad))

            uppercase.writeText(CoreMasterKeyFixture.dumpFor("passphrase").uppercase() + "\n")
            val value = CoreWalletPassphrase.findMasterKeyValue(uppercase)
            assertNotNull(value)
            assertTrue(CoreWalletPassphrase.matches(value!!, "passphrase".toCharArray()))
        } finally {
            bad.delete()
            uppercase.delete()
        }
    }
}
