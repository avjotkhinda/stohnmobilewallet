package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.SendGateway
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * The Transactions (Activity) screen as a user drives it, against a scripted [SendGateway].
 *
 * The send screen already lets the user clear a damaged pending record, but that user has just been
 * told to check Transactions. This screen has to carry the same card and the same clear, so the
 * check and the repair happen where the warning points, and the wallet is still asked once more.
 */
@RunWith(RobolectricTestRunner::class)
class ActivityPageTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** A gateway whose pending store is damaged until the scripted wallet answers. */
    private class DamagedGateway(
        var corrupt: Boolean,
        var walletAnswers: Boolean
    ) : SendGateway {
        var clearCalls = 0

        override suspend fun estimateFee(
            address: String,
            amountSatoshis: Long,
            subtractFeeFromAmount: Boolean,
            confTarget: Int?,
            inputs: List<WalletRpc.Utxo>,
            feeRateSatPerKb: Long?
        ): WalletRpc.FeeEstimate = error("the activity screen never estimates a fee")

        override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
            error("the activity screen never sends")

        override fun isPendingSendsCorrupt(): Boolean = corrupt

        override suspend fun discardCorruptPendingSends(): Boolean {
            clearCalls++
            // A node that cannot answer keeps the block, exactly as the send screen does.
            if (!walletAnswers) return false
            corrupt = false
            return true
        }
    }

    @Test
    fun `the activity screen shows the damaged record and clears it only when the wallet answers`() {
        val gateway = DamagedGateway(corrupt = true, walletAnswers = false)
        var openedSend = false
        compose.setContent {
            ActivityPage(
                state = NodeController.State(status = NodeController.Status.STOPPED),
                txs = emptyList(),
                onTransaction = {},
                node = gateway,
                onSend = { openedSend = true }
            )
        }

        // The user checked Transactions and is told there why sending is blocked.
        compose.onNodeWithText("Payment record damaged").assertIsDisplayed()
        compose.onNodeWithText("This is the list to check", substring = true).assertIsDisplayed()

        // The card still offers the way back to the form it unblocks.
        compose.onNodeWithText("Open Send").performClick()
        assertTrue("the notice must open the send screen it unblocks", openedSend)

        // A clear the wallet cannot confirm leaves the record where it was.
        compose.onNodeWithText("Clear the damaged record").performClick()
        compose.onNodeWithText("Clear the damaged record?").assertIsDisplayed()
        compose.onNodeWithText("You are on Transactions, so check the payments below", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Clear the record").performClick()
        compose.waitUntil(5_000) { gateway.clearCalls == 1 }
        compose.onNodeWithText("Payment record damaged").assertIsDisplayed()

        // The wallet answers, the user confirms again, and the card is gone.
        gateway.walletAnswers = true
        compose.onNodeWithText("Clear the damaged record").performClick()
        compose.onNodeWithText("Clear the record").performClick()
        compose.waitUntil(5_000) { gateway.clearCalls == 2 }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Payment record damaged").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(2, gateway.clearCalls)
        compose.onAllNodesWithText("Payment record damaged").assertCountEquals(0)
    }
}
