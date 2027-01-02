package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The delete authorization choice depends only on the PIN, node, and wallet state. */
class WalletDeleteAuthDecisionTest {
    @Test
    fun aPinRequestsPinEvenWhenTheNodeIsStopped() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = true,
            nodeRunning = false,
            walletEncrypted = null
        )

        assertEquals(
            WalletDeleteAuthDecision.Authenticate(
                WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PIN)
            ),
            decision
        )
    }

    @Test
    fun noPinWithRunningNodeAndEncryptedWalletRequestsPasskey() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = false,
            nodeRunning = true,
            walletEncrypted = true
        )

        assertEquals(
            WalletDeleteAuthDecision.Authenticate(
                WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PASSKEY)
            ),
            decision
        )
    }

    @Test
    fun noPinWithRunningNodeAndUnencryptedWalletIsBlocked() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = false,
            nodeRunning = true,
            walletEncrypted = false
        )

        assertTrue(decision is WalletDeleteAuthDecision.Blocked)
        assertEquals(
            "Set an app-lock PIN before deleting an unencrypted wallet.",
            (decision as WalletDeleteAuthDecision.Blocked).message
        )
    }

    @Test
    fun noPinWithStoppedEncryptedWalletRequestsPasskey() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = false,
            nodeRunning = false,
            walletEncrypted = true
        )

        assertEquals(
            WalletDeleteAuthDecision.Authenticate(
                WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PASSKEY)
            ),
            decision
        )
    }

    @Test
    fun noPinWithStoppedUnknownWalletIsBlocked() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = false,
            nodeRunning = false,
            walletEncrypted = null
        )

        assertTrue(decision is WalletDeleteAuthDecision.Blocked)
        assertEquals(
            "Set an app-lock PIN before deleting a wallet whose protection cannot be checked while the node is stopped.",
            (decision as WalletDeleteAuthDecision.Blocked).message
        )
    }

    @Test
    fun noPinWithUnknownEncryptionIsBlocked() {
        val decision = decideWalletDeleteAuth(
            walletName = "savings",
            hasPin = false,
            nodeRunning = true,
            walletEncrypted = null
        )

        assertTrue(decision is WalletDeleteAuthDecision.Blocked)
        assertEquals(
            "Could not check the wallet protection. Set an app-lock PIN and try again.",
            (decision as WalletDeleteAuthDecision.Blocked).message
        )
    }
}
