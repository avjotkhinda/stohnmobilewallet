package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.FeeBumpGateway
import org.stohncoin.wallet.wallet.AmbiguousBroadcastException
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * The transaction details screen as a user drives it, against a scripted [FeeBumpGateway].
 *
 * A stuck outgoing payment must offer the PC wallet's Increase fee action only when Core can
 * replace it, show the new fee before sending, and never report an unknown broadcast as success.
 */
@RunWith(RobolectricTestRunner::class)
class TransactionDetailPageTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val recipient = "SRecipientAddressForTests0000000000000000"

    private class FakeBumpGateway : FeeBumpGateway {
        var preparedTxid: String? = null
        var sentQuote: WalletRpc.FeeBumpQuote? = null
        var sentPassphrase: String? = null
        var prepareFailure: Throwable? = null
        var sendFailure: Throwable? = null

        override suspend fun prepareFeeBump(txid: String): WalletRpc.FeeBumpQuote {
            preparedTxid = txid
            prepareFailure?.let { throw it }
            return WalletRpc.FeeBumpQuote(
                txid = txid,
                psbt = "psbt-replacement",
                oldFeeSatoshis = 1_000L,
                newFeeSatoshis = 3_000L
            )
        }

        override suspend fun sendFeeBump(quote: WalletRpc.FeeBumpQuote, passphrase: CharArray?): String {
            sentQuote = quote
            sentPassphrase = passphrase?.concatToString()
            sendFailure?.let { throw it }
            return "txid-new"
        }
    }

    private fun transaction(
        confirmations: Int = 0,
        replaceable: Boolean? = true,
        abandoned: Boolean = false
    ) = WalletRpc.WalletTransaction(
        txid = "txid-stuck",
        category = "send",
        amountSatoshis = -125_000_000L,
        feeSatoshis = 1_000L,
        confirmations = confirmations,
        address = recipient,
        time = 1_790_000_000L,
        replaceable = replaceable,
        abandoned = abandoned
    )

    private fun walletInfo(encrypted: Boolean = false) = WalletRpc.WalletInfoSnapshot(
        balanceSatoshis = 100_000_000L,
        unconfirmedSatoshis = 0L,
        immatureSatoshis = 0L,
        txCount = 1,
        encrypted = encrypted
    )

    @Test
    fun `a stuck replaceable payment shows the new fee and sends the replacement`() {
        val gateway = FakeBumpGateway()
        var bumpedTxid: String? = null
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(),
                bumpGateway = gateway,
                walletInfo = walletInfo(),
                onBumped = { bumpedTxid = it }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitUntil(5_000) { gateway.preparedTxid == "txid-stuck" }
        compose.onNodeWithText("Increase transaction fee").assertIsDisplayed()
        compose.onNodeWithText("0.00001000 STOHN").assertIsDisplayed()
        compose.onNodeWithText("0.00003000 STOHN").assertIsDisplayed()
        compose.onNodeWithText("0.00002000 STOHN").assertIsDisplayed()

        compose.onNodeWithText("Send higher fee").performClick()
        compose.waitUntil(5_000) { bumpedTxid == "txid-new" }
        assertEquals("psbt-replacement", gateway.sentQuote?.psbt)
        assertNull("an unencrypted wallet needs no passkey", gateway.sentPassphrase)
    }

    @Test
    fun `an encrypted wallet requires the passkey for the replacement`() {
        val gateway = FakeBumpGateway()
        var bumpedTxid: String? = null
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(),
                bumpGateway = gateway,
                walletInfo = walletInfo(encrypted = true),
                onBumped = { bumpedTxid = it }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitUntil(5_000) { gateway.preparedTxid == "txid-stuck" }
        compose.onNodeWithText("Send higher fee").assertIsNotEnabled()

        compose.onNode(hasSetTextAction() and hasText("Wallet passkey")).performTextInput("hunter2")
        compose.onNodeWithText("Send higher fee").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { bumpedTxid == "txid-new" }
        assertEquals("hunter2", gateway.sentPassphrase)
    }

    @Test
    fun `a confirmed transaction does not offer Increase fee`() {
        compose.setContent {
            TransactionDetailPage(tx = transaction(confirmations = 1), bumpGateway = FakeBumpGateway())
        }
        compose.onAllNodesWithText("Increase fee").assertCountEquals(0)
    }

    @Test
    fun `a non-replaceable pending payment explains why the fee cannot be raised`() {
        compose.setContent {
            TransactionDetailPage(tx = transaction(replaceable = false), bumpGateway = FakeBumpGateway())
        }
        compose.onNodeWithText("Stuck in pending?").assertIsDisplayed()
        compose.onAllNodesWithText("Increase fee").assertCountEquals(0)
        compose.onNodeWithText("not marked replaceable", substring = true).assertIsDisplayed()
    }

    @Test
    fun `an unknown broadcast outcome stays on screen and does not report success`() {
        val gateway = FakeBumpGateway().apply {
            sendFailure = AmbiguousBroadcastException("Core did not confirm the broadcast")
        }
        var bumpedTxid: String? = null
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(),
                bumpGateway = gateway,
                walletInfo = walletInfo(),
                onBumped = { bumpedTxid = it }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitUntil(5_000) { gateway.preparedTxid == "txid-stuck" }
        compose.onNodeWithText("Send higher fee").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Outcome unknown", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Increase transaction fee").assertIsDisplayed()
        assertNull("an unknown outcome must not count as bumped", bumpedTxid)
    }
}
