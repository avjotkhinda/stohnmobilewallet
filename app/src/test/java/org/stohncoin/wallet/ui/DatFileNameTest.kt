package org.stohncoin.wallet.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wallet and backup file pickers accept only `.dat` file names. */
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
}
