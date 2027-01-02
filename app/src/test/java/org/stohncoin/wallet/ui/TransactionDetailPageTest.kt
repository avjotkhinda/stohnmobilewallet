package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.FeeBumpGateway
import org.stohncoin.wallet.runtime.CoreRpcException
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
        var preparedFeeRate: Long? = null
        var preparedPassphrase: String? = null
        var prepareCalls = 0
        var requirePassphrase = false
        var sentQuote: WalletRpc.FeeBumpQuote? = null
        var sentPassphrase: String? = null
        var prepareFailure: Throwable? = null
        var sendFailure: Throwable? = null

        override suspend fun prepareFeeBump(
            txid: String,
            feeRateSatPerKb: Long?,
            passphrase: CharArray?
        ): WalletRpc.FeeBumpQuote {
            preparedTxid = txid
            preparedFeeRate = feeRateSatPerKb
            preparedPassphrase = passphrase?.concatToString()
            prepareCalls++
            if (requirePassphrase && (passphrase == null || passphrase.isEmpty())) {
                throw CoreRpcException("Please enter the wallet passphrase with walletpassphrase first.")
            }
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
        txid: String = "txid-stuck",
        confirmations: Int = 0,
        replaceable: Boolean? = true,
        abandoned: Boolean = false,
        feeSatoshis: Long = 1_000L,
        conflicts: List<String> = emptyList()
    ) = WalletRpc.WalletTransaction(
        txid = txid,
        category = "send",
        amountSatoshis = -125_000_000L,
        feeSatoshis = feeSatoshis,
        confirmations = confirmations,
        address = recipient,
        time = 1_790_000_000L,
        replaceable = replaceable,
        abandoned = abandoned,
        conflicts = conflicts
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
                onBumped = { _, newTxid -> bumpedTxid = newTxid }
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
    fun `after a bump the refreshed replacement shows its fee and the replaced transaction`() {
        val gateway = FakeBumpGateway()
        var refreshedTx by mutableStateOf(transaction())
        var notice by mutableStateOf<FeeBumpNotice?>(null)
        compose.setContent {
            TransactionDetailPage(
                tx = refreshedTx,
                bumpGateway = gateway,
                walletInfo = walletInfo(),
                feeBumpNotice = notice,
                onBumped = { quote, newTxid ->
                    notice = FeeBumpNotice(quote.txid, newTxid, quote.oldFeeSatoshis, quote.newFeeSatoshis)
                    refreshedTx = transaction(
                        txid = newTxid,
                        feeSatoshis = -quote.newFeeSatoshis,
                        conflicts = listOf(quote.txid)
                    )
                }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitUntil(5_000) { gateway.preparedTxid == "txid-stuck" }
        compose.onNodeWithText("Send higher fee").performClick()
        compose.waitUntil(5_000) { notice != null && refreshedTx.txid == "txid-new" }

        compose.onNodeWithText("Status").assertIsDisplayed()
        compose.onNodeWithText("Replacement transaction · Unconfirmed").assertIsDisplayed()
        compose.onNodeWithText("Fee increased").assertIsDisplayed()
        compose.onNodeWithText("Previous fee").assertIsDisplayed()
        compose.onNodeWithText("New fee").assertIsDisplayed()
        compose.onNodeWithText("0.00003000 STOHN").assertIsDisplayed()
        scrollTo("Replaced transaction")
        compose.onNodeWithText("Replaced transaction").assertIsDisplayed()
        compose.onNodeWithText("txid-stuck").assertIsDisplayed()
        compose.onNodeWithText("Stuck in pending?").assertDoesNotExist()
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    }

    @Test
    fun `custom replacement fee rate is sent to Core and shown before sending`() {
        val gateway = FakeBumpGateway()
        var bumpedTxid: String? = null
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(),
                bumpGateway = gateway,
                walletInfo = walletInfo(),
                onBumped = { _, newTxid -> bumpedTxid = newTxid }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitUntil(5_000) { gateway.prepareCalls == 1 }
        assertNull("automatic bump asks Core for its estimate", gateway.preparedFeeRate)
        compose.onNodeWithText("Send higher fee").assertIsDisplayed()

        compose.onNodeWithText("Custom").performClick()
        compose.onNodeWithText("Preview fee").assertIsNotEnabled()
        compose.onNodeWithText("Send higher fee").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("Custom fee rate")).performTextInput("0.002")
        compose.onNodeWithText("Preview fee").assertIsEnabled().performScrollTo().performClick()
        compose.waitForIdle()
        compose.waitUntil(5_000) { gateway.prepareCalls == 2 && gateway.preparedFeeRate == 200_000L }
        compose.onNodeWithText("Fee rate").assertExists()
        compose.onNodeWithText("0.002 STOHN/kB").assertExists()

        compose.onNodeWithText("Send higher fee").performClick()
        compose.waitUntil(5_000) { bumpedTxid == "txid-new" }
        assertEquals("psbt-replacement", gateway.sentQuote?.psbt)
    }

    @Test
    fun `the old transaction shows its replaced status after a bump`() {
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(confirmations = -1, conflicts = listOf("txid-new")),
                bumpGateway = FakeBumpGateway(),
                feeBumpNotice = FeeBumpNotice("txid-stuck", "txid-new", 1_000L, 3_000L)
            )
        }

        compose.onNodeWithText("Replaced by the higher-fee transaction").assertIsDisplayed()
        compose.onNodeWithText("Fee increased").assertIsDisplayed()
        scrollTo("Replacement transaction")
        compose.onNodeWithText("Replacement transaction").assertIsDisplayed()
        compose.onNodeWithText("txid-new").assertIsDisplayed()
        compose.onNodeWithText("Stuck in pending?").assertDoesNotExist()
        compose.onAllNodesWithText("Increase fee").assertCountEquals(0)
    }

    @Test
    fun `a locked encrypted wallet asks for the passkey before the bump quote`() {
        // Real Core refuses psbtbumpfee while an encrypted wallet is locked, so the screen must
        // not request the quote before the user enters the passkey.
        val gateway = FakeBumpGateway().apply { requirePassphrase = true }
        var bumpedTxid: String? = null
        compose.setContent {
            TransactionDetailPage(
                tx = transaction(),
                bumpGateway = gateway,
                walletInfo = walletInfo(encrypted = true),
                onBumped = { _, newTxid -> bumpedTxid = newTxid }
            )
        }

        compose.onNodeWithText("Increase fee").performClick()
        compose.waitForIdle()
        assertEquals("no quote may be requested before the passkey", 0, gateway.prepareCalls)
        compose.onNodeWithText("Send higher fee").assertDoesNotExist()
        compose.onNodeWithText("Preview fee").assertIsNotEnabled()

        compose.onNode(hasSetTextAction() and hasText("Wallet passkey")).performTextInput("hunter2")
        compose.onNodeWithText("Preview fee").assertIsEnabled().performScrollTo().performClick()
        compose.waitForIdle()
        compose.waitUntil(5_000) { gateway.prepareCalls == 1 }
        assertEquals("hunter2", gateway.preparedPassphrase)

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
                onBumped = { _, newTxid -> bumpedTxid = newTxid }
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
