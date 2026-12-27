package org.stohncoin.wallet.wallet

import org.junit.Assert.assertEquals
import org.junit.Test

class WalletInfoCoverageTest {
    @Test
    fun dataClassCoversGeneratedMembers() {
        val a = WalletInfo("bdb", true, true, true)
        val b = WalletInfo("bdb", true, true, true)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals("sqlite", a.copy(format = "sqlite").format)
    }
}
