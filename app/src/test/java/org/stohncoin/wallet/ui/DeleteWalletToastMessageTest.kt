package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Covers the toast shown after a wallet delete, including partial cleanup failures. */
class DeleteWalletToastMessageTest {
    @Test
    fun bothCleanupFailuresWarnTogether() {
        assertEquals(
            "Wallet savings was deleted, but its app data could not be cleared and the active wallet could not be changed",
            deleteWalletToastMessage(
                walletName = "savings",
                appDataCleared = false,
                activeWalletSwitched = false
            )
        )
    }

    @Test
    fun appDataFailureWarnsAlone() {
        assertEquals(
            "Wallet savings was deleted, but its app data could not be cleared",
            deleteWalletToastMessage("savings", false, true)
        )
    }

    @Test
    fun activeWalletFailureWarnsAlone() {
        assertEquals(
            "Wallet savings was deleted, but the active wallet could not be changed",
            deleteWalletToastMessage("savings", true, false)
        )
    }

    @Test
    fun successToastWhenEverythingClears() {
        assertEquals(
            "Deleted wallet savings",
            deleteWalletToastMessage("savings", true, true)
        )
    }
}
