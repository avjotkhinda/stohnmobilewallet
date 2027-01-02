package org.stohncoin.wallet.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Back up first opens the backup flow for the chosen wallet, switching to it when needed. */
class WalletDeleteBackupTest {
    @Test
    fun theActiveWalletOpensTheBackupFlowWithoutSwitching() {
        val steps = mutableListOf<String>()

        runBlocking {
            openBackupForWallet(
                walletName = "savings",
                activeWallet = "savings",
                switchWallet = { steps += "switch:$it" },
                onSwitchFailed = { steps += "failed" },
                openBackup = { steps += "backup" }
            )
        }

        assertEquals(listOf("backup"), steps)
    }

    @Test
    fun anInactiveWalletIsSwitchedToBeforeTheBackupFlowOpens() {
        val steps = mutableListOf<String>()

        runBlocking {
            openBackupForWallet(
                walletName = "savings",
                activeWallet = "stohn-wallet",
                switchWallet = { steps += "switch:$it" },
                onSwitchFailed = { steps += "failed" },
                openBackup = { steps += "backup" }
            )
        }

        assertEquals(listOf("switch:savings", "backup"), steps)
    }

    @Test
    fun aFailedSwitchShowsAnErrorAndKeepsTheBackupFlowClosed() {
        var shownError: String? = null
        var backupOpened = false

        runBlocking {
            openBackupForWallet(
                walletName = "savings",
                activeWallet = "stohn-wallet",
                switchWallet = { error("wallet could not be opened") },
                onSwitchFailed = { failure -> shownError = walletBackupSwitchError(failure) },
                openBackup = { backupOpened = true }
            )
        }

        assertEquals("Could not open wallet for backup: wallet could not be opened", shownError)
        assertFalse("the backup flow must stay closed after a failed switch", backupOpened)
    }
}
