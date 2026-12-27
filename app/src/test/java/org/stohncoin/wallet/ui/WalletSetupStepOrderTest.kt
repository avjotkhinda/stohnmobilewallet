package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guided setup must run in a fixed order: the wallet must exist before it can be backed up or
 * given a passkey, and the app lock comes last.
 */
class WalletSetupStepOrderTest {

    @Test
    fun steps_are_in_fixed_order() {
        assertTrue(WalletSetupSteps.NAME < WalletSetupSteps.BACKUP)
        assertTrue(WalletSetupSteps.BACKUP < WalletSetupSteps.PASSKEY)
        assertTrue(WalletSetupSteps.PASSKEY < WalletSetupSteps.APP_LOCK)
        assertTrue(WalletSetupSteps.APP_LOCK < WalletSetupSteps.DONE)
    }

    @Test
    fun four_user_visible_steps() {
        assertEquals(4, WalletSetupSteps.COUNT)
        assertEquals("1 of 4 · Wallet name", WalletSetupSteps.label(WalletSetupSteps.NAME))
        assertEquals("4 of 4 · App security", WalletSetupSteps.label(WalletSetupSteps.APP_LOCK))
    }
}
