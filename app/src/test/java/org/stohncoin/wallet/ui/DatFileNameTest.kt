package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wallet and backup file pickers accept only safe `.dat` files. */
class DatFileNameTest {

    @Test
    fun `a dat file name is accepted in any case`() {
        assertTrue(isDatFileName("wallet.dat"))
        assertTrue(isDatFileName("WALLET.DAT"))
        assertTrue(isDatFileName("stohn-wallet-backup.dat"))
    }

    @Test
    fun `other names and missing names are refused`() {
        assertFalse(isDatFileName(null))
        assertFalse(isDatFileName(""))
        assertFalse(isDatFileName("wallet.txt"))
        assertFalse(isDatFileName("wallet.dat.bak"))
        assertFalse(isDatFileName(".dat"))
        assertFalse(isDatFileName("wallet.dat "))
        assertFalse(isDatFileName("stohn-wallet-backup.stohnbackup"))
    }

    @Test
    fun `ordinary dat names have no problem`() {
        assertNull(datNameProblem("wallet.dat"))
        assertNull(datNameProblem("My Wallet 2.dat"))
        assertNull(datNameProblem("stohn-wallet-backup.dat"))
    }

    @Test
    fun `suspicious dat names are refused with a reason`() {
        assertNotNull(datNameProblem("wallet.txt"))
        assertNotNull(datNameProblem(".wallet.dat"))
        assertNotNull(datNameProblem("dir/wallet.dat"))
        assertNotNull(datNameProblem("dir\\wallet.dat"))
        assertNotNull(datNameProblem("wallet.dat "))
        assertNotNull(datNameProblem("wallet..dat"))
        assertNotNull(datNameProblem("wallet\u0000.dat"))
        assertNotNull(datNameProblem("wallet\u202Efdp.dat"))
        assertNotNull(datNameProblem("wallet?.dat"))
        assertNotNull(datNameProblem("CON.dat"))
        assertNotNull(datNameProblem("com1.DAT"))
        assertNotNull(datNameProblem("a".repeat(252) + ".dat"))
    }

    @Test
    fun `backup header must start with the Stohn backup magic`() {
        assertNull(datHeaderProblem("STOHN-BACKUP-3".toByteArray(Charsets.US_ASCII), DatFileKind.BACKUP))
        assertNull(datHeaderProblem("STOHN-BACKUP-1".toByteArray(Charsets.US_ASCII), DatFileKind.BACKUP))
        assertEquals(
            "That file is not a Stohn backup",
            datHeaderProblem("hello world".toByteArray(Charsets.US_ASCII), DatFileKind.BACKUP)
        )
    }

    @Test
    fun `a wallet import rejects a backup container and suspicious headers`() {
        assertEquals(
            "That is an encrypted backup, not a wallet.dat file",
            datHeaderProblem("STOHN-BACKUP-3".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        val binary = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        assertNull(datHeaderProblem(binary, DatFileKind.WALLET))

        assertEquals(
            "The file is empty",
            datHeaderProblem(ByteArray(0), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like an executable, not a wallet.dat file",
            datHeaderProblem(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like an executable, not a wallet.dat file",
            datHeaderProblem("MZ\u0090\u0000".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like an archive, not a wallet.dat file",
            datHeaderProblem(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("#!/bin/sh\nrm -rf".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("{\"suspicious\":true}".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        assertNotNull(datHeaderProblem("hello world".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET))
    }

    @Test
    fun `UTF-8 text is refused but high bytes in a binary header are accepted`() {
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("caf\u00E9 menu \u2014 two".toByteArray(Charsets.UTF_8), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("\u94B1\u5305\u5907\u4EFD\u6587\u4EF6\u4E00\u4E8C".toByteArray(Charsets.UTF_8), DatFileKind.WALLET)
        )

        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("hello".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("hi".toByteArray(Charsets.US_ASCII), DatFileKind.WALLET)
        )
        assertNull(datHeaderProblem(byteArrayOf(0, 1, 2), DatFileKind.WALLET))

        val binaryWithUtf8Bytes = byteArrayOf(
            0x62, 0x31, 0x05, 0x06, 0x00, 0xC3.toByte(), 0xA9.toByte(), 0x7F, 0x00, 0x00, 0x00, 0x00
        )
        assertNull(datHeaderProblem(binaryWithUtf8Bytes, DatFileKind.WALLET))

        val binaryWithStrayHighBytes = byteArrayOf(
            0x62, 0x31, 0x05, 0x06, 0xFF.toByte(), 0x80.toByte(), 0x7F, 0x00, 0x00, 0x00, 0x00, 0x00
        )
        assertNull(datHeaderProblem(binaryWithStrayHighBytes, DatFileKind.WALLET))

        val binaryWithoutControls = byteArrayOf(
            0x62, 0x31, 0x05, 0x06, 0xFF.toByte(), 0x80.toByte(), 0x62, 0x31, 0x05, 0x06, 0x62, 0x31
        )
        assertNull(datHeaderProblem(binaryWithoutControls, DatFileKind.WALLET))
    }

    @Test
    fun `UTF-16 text without a byte-order mark is refused as text`() {
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("secret seed phrase\n".toByteArray(Charsets.UTF_16LE), DatFileKind.WALLET)
        )
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("secret seed phrase\n".toByteArray(Charsets.UTF_16BE), DatFileKind.WALLET)
        )
    }

    @Test
    fun `UTF-8 text that starts with an emoji is refused as text`() {
        assertEquals(
            "That file looks like text, not a wallet database",
            datHeaderProblem("\uD83D\uDE00 hello".toByteArray(Charsets.UTF_8), DatFileKind.WALLET)
        )
    }

    @Test
    fun `real BDB and SQLite wallet files pass the wallet header check`() {
        val bdb = readHeader("wallets/wallet-bdb.dat")
        assertEquals(64, bdb.size)
        assertEquals(0x62.toByte(), bdb[12])
        assertEquals(0x31.toByte(), bdb[13])
        assertEquals(0x05.toByte(), bdb[14])
        assertEquals(0x00.toByte(), bdb[15])
        assertNull(datHeaderProblem(bdb, DatFileKind.WALLET))
        assertEquals("That file is not a Stohn backup", datHeaderProblem(bdb, DatFileKind.BACKUP))

        val sqlite = readHeader("wallets/wallet-sqlite.dat")
        assertTrue(sqlite.size >= 16)
        assertEquals("SQLite format 3\u0000", String(sqlite, 0, 16, Charsets.US_ASCII))
        assertNull(datHeaderProblem(sqlite, DatFileKind.WALLET))
        assertEquals("That file is not a Stohn backup", datHeaderProblem(sqlite, DatFileKind.BACKUP))
    }

    @Test
    fun `real full wallets with encrypted keys and an active keypool pass the wallet header check`() {
        val bdb = readHeader("wallets/wallet-bdb-encrypted.dat")
        assertEquals(64, bdb.size)
        assertEquals(0x62.toByte(), bdb[12])
        assertEquals(0x31.toByte(), bdb[13])
        assertEquals(0x05.toByte(), bdb[14])
        assertEquals(0x00.toByte(), bdb[15])
        assertNull(datHeaderProblem(bdb, DatFileKind.WALLET))
        assertEquals("That file is not a Stohn backup", datHeaderProblem(bdb, DatFileKind.BACKUP))

        val sqlite = readHeader("wallets/wallet-sqlite-encrypted.dat")
        assertTrue(sqlite.size >= 16)
        assertEquals("SQLite format 3\u0000", String(sqlite, 0, 16, Charsets.US_ASCII))
        assertNull(datHeaderProblem(sqlite, DatFileKind.WALLET))
        assertEquals("That file is not a Stohn backup", datHeaderProblem(sqlite, DatFileKind.BACKUP))
    }

    private fun readHeader(resource: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(resource)!!.use { input ->
            val buffer = ByteArray(64)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            buffer.copyOf(total)
        }
}
