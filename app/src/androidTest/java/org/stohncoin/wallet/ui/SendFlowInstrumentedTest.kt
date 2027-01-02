package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.stohncoin.wallet.core.PendingSend
import org.stohncoin.wallet.core.SendGateway
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * Drives the real [SendPage] against a scripted [SendGateway], which stands in for the node RPC.
 *
 * The test enters a recipient and amount, asks for a fee quote, reviews it, and confirms. It then
 * checks that the exact funded PSBT shown in the dialog is what the fake RPC received.
 */
@RunWith(AndroidJUnit4::class)
class SendFlowInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val recipient = "SRecipientAddressForTests0000000000000000"
    private var estimatedFor: Triple<String, Long, Boolean>? = null
    private var submittedEstimate: WalletRpc.FeeEstimate? = null
    private var submittedPassphrase: String? = null
    private var sendCalls = 0

    private val fakeRpc = object : SendGateway {
        override suspend fun estimateFee(
            address: String,
            amountSatoshis: Long,
            subtractFeeFromAmount: Boolean,
            confTarget: Int?,
            inputs: List<WalletRpc.Utxo>,
            feeRateSatPerKb: Long?
        ): WalletRpc.FeeEstimate {
            estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
            return WalletRpc.FeeEstimate(
                feeSatoshis = 1_000L,
                totalSatoshis = amountSatoshis + 1_000L,
                recipientSatoshis = amountSatoshis,
                fundedPsbt = "psbt-from-fake-rpc",
                address = address
            )
        }

        override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String {
            sendCalls++
            submittedEstimate = estimate
            submittedPassphrase = passphrase?.concatToString()
            return "txid-from-fake-rpc"
        }

        override suspend fun pendingSends(): List<PendingSend> = emptyList()
    }

    private fun renderSendPage() {
        compose.setContent {
            MaterialTheme(colorScheme = DarkScheme) {
                SendPage(
                    node = fakeRpc,
                    info = WalletRpc.WalletInfoSnapshot(
                        balanceSatoshis = 100_000_000L,
                        unconfirmedSatoshis = 0L,
                        immatureSatoshis = 0L,
                        txCount = 0,
                        encrypted = true
                    ),
                    balance = 100_000_000L,
                    busy = false,
                    onAddressBook = {},
                    onBusy = {},
                    onComplete = {},
                    onSent = { receipt ->
                        submittedTxid = receipt.txid
                    }
                )
            }
        }
    }

    private var submittedTxid: String? = null

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private fun type(label: String, text: String) {
        scrollTo(label)
        field(label).performTextInput(text)
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    }

    @Test
    fun sendFlowUsesTheFakeRpcForEstimateAndBroadcast() {
        renderSendPage()
        type("To", recipient)
        type("Amount", "1.25")
        type("Wallet passkey", "correcthorse")

        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsEnabled().performClick()
        compose.waitUntil(15_000) { estimatedFor != null }
        assertEquals(Triple(recipient, 125_000_000L, false), estimatedFor)

        scrollTo("Estimated transaction fee")
        compose.onNodeWithText("Estimated transaction fee").assertIsDisplayed()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled().performClick()
        compose.onNodeWithText("Confirm transaction").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN").assertIsDisplayed()

        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(15_000) { submittedTxid != null }

        assertEquals("txid-from-fake-rpc", submittedTxid)
        assertEquals(1, sendCalls)
        assertEquals(recipient, submittedEstimate?.address)
        assertEquals(125_000_000L, submittedEstimate?.recipientSatoshis)
        assertEquals("psbt-from-fake-rpc", submittedEstimate?.fundedPsbt)
        assertEquals("correcthorse", submittedPassphrase)
        assertTrue("the fake RPC must have been called", sendCalls == 1)
    }

    @Test
    fun reviewStaysDisabledUntilTheFormIsComplete() {
        renderSendPage()

        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
    }
}
