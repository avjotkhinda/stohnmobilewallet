package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Covers the toast chosen for each restore outcome. */
class RestoreToastMessageTest {

    @Test
    fun loadFailed() {
        assertEquals(
            "Wallet restored, but the app could not open it. Restart the app to use it.",
            restoreToastMessage(walletLoaded = false, labelsRestored = true)
        )
        // Labels do not matter once the wallet failed to open.
        assertEquals(
            "Wallet restored, but the app could not open it. Restart the app to use it.",
            restoreToastMessage(walletLoaded = false, labelsRestored = false)
        )
    }

    @Test
    fun labelsFailed() {
        assertEquals(
            "Wallet restored. Your saved address labels could not be restored.",
            restoreToastMessage(walletLoaded = true, labelsRestored = false)
        )
    }

    @Test
    fun bothFine() {
        assertEquals(
            "Wallet restored successfully",
            restoreToastMessage(walletLoaded = true, labelsRestored = true)
        )
    }
}
