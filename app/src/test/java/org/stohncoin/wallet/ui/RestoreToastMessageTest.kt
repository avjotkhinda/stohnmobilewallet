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
    fun addressesFailed() {
        assertEquals(
            "Wallet restored. Your saved receive address list could not be restored.",
            restoreToastMessage(walletLoaded = true, labelsRestored = true, addressesRestored = false)
        )
    }

    @Test
    fun bothPartsFailed() {
        assertEquals(
            "Wallet restored. Your saved address labels and receive address list could not be restored.",
            restoreToastMessage(walletLoaded = true, labelsRestored = false, addressesRestored = false)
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
