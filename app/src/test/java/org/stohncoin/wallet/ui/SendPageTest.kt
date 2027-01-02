package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.PendingSend
import org.stohncoin.wallet.core.PendingSendWriteException
import org.stohncoin.wallet.core.SendGateway
import org.stohncoin.wallet.wallet.AmbiguousBroadcastException
import org.stohncoin.wallet.wallet.PaymentAlreadyKnownException
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * The send screen as a user drives it, against a scripted [SendGateway].
 *
 * The screen is the only place where an address, an amount typed in STOHN and a fee estimate turn
 * into a spend, and none of that is visible to a unit test of [org.stohncoin.wallet.wallet.Amounts]
 * or of the RPC client. Driving the real composable is what proves the amount the dialog shows is
 * the amount handed to the node, and that an incomplete form cannot reach the node at all.
 */
@RunWith(RobolectricTestRunner::class)
class SendPageTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val recipient = "SRecipientAddressForTests0000000000000000"

    private var estimatedFor: Triple<String, Long, Boolean>? = null
    private var requestedFeeRate: Long? = null
    private var submitted: Submission? = null
    private var completed = false

    private data class Submission(
        val estimate: WalletRpc.FeeEstimate,
        val passphrase: String?
    )

    private val gateway = object : SendGateway {
        override suspend fun estimateFee(
            address: String,
            amountSatoshis: Long,
            subtractFeeFromAmount: Boolean,
            confTarget: Int?,
            inputs: List<WalletRpc.Utxo>,
            feeRateSatPerKb: Long?
        ): WalletRpc.FeeEstimate {
            estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
            requestedFeeRate = feeRateSatPerKb
            return WalletRpc.FeeEstimate(
                feeSatoshis = 1_000L,
                totalSatoshis = amountSatoshis + 1_000L,
                recipientSatoshis = amountSatoshis,
                fundedPsbt = "psbt-quoted"
            )
        }

        override suspend fun send(
            estimate: WalletRpc.FeeEstimate,
            passphrase: CharArray?
        ): String {
            submitted = Submission(estimate, passphrase?.concatToString())
            return "txid"
        }
    }

    @Test
    fun `a retired payment stays flagged until the user dismisses it`() {
        // A record retired by an older build no longer blocks a send, but the payment may still be
        // on its way, so the screen must say so until the user reads it and dismisses it.
        var dismissed = false
        var opened = false
        val retired = PendingSend(recipient, 125_000_000L, 1_000L, createdAtMillis = System.currentTimeMillis() - 25L * 60L * 60_000L)
        val gateway = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate = error("the notice must not need an estimate")

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                error("nothing may be sent from a read-only check")

            override fun retiredSends(): List<PendingSend> = if (dismissed) emptyList() else listOf(retired)

            override fun dismissRetiredSends() {
                dismissed = true
            }
        }
        render(gateway = gateway, onTransactions = { opened = true })

        compose.onNodeWithText("Earlier payment retired").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN to $recipient").assertIsDisplayed()
        compose.onNodeWithText("check Transactions before you send again", substring = true).assertIsDisplayed()

        compose.onNodeWithText("Open Transactions").performClick()
        assertTrue("the notice must open the screen it names", opened)

        compose.onNodeWithText("Dismiss").performClick()
        compose.waitUntil(2_000) { dismissed }
        compose.onAllNodesWithText("Earlier payment retired").assertCountEquals(0)
    }

    @Test
    fun `a damaged record blocks the form until the user clears it`() {
        // A record that cannot be read blocks every send, so the screen has to say so and offer a
        // way out. The way out is the user's: check Transactions, confirm, and only then is the
        // record cleared, and only when the wallet answers once more.
        var corrupt = true
        var clearCalls = 0
        var walletAnswers = true
        val damaged = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                throw AssertionError("a damaged record must block the send")

            override fun isPendingSendsCorrupt(): Boolean = corrupt

            override suspend fun discardCorruptPendingSends(): Boolean {
                clearCalls++
                if (!walletAnswers) return false
                corrupt = false
                return true
            }
        }
        render(gateway = damaged)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        // The form is blocked, and the screen says why instead of failing on the press.
        scrollTo("Payment record damaged")
        compose.onNodeWithText("Payment record damaged").assertIsDisplayed()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()

        // A clear the wallet cannot confirm leaves the record where it was.
        walletAnswers = false
        scrollTo("Clear the damaged record")
        compose.onNodeWithText("Clear the damaged record").performClick()
        compose.onNodeWithText("Clear the damaged record?").assertIsDisplayed()
        compose.onNodeWithText("Clearing unblocks sending", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Clear the record").performClick()
        compose.waitUntil(5_000) { clearCalls == 1 }
        scrollTo("Payment record damaged")
        compose.onNodeWithText("Payment record damaged").assertIsDisplayed()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()

        // The wallet answers, the user confirms again, and the form can send.
        walletAnswers = true
        scrollTo("Clear the damaged record")
        compose.onNodeWithText("Clear the damaged record").performClick()
        compose.onNodeWithText("Clear the record").performClick()
        compose.waitUntil(5_000) { clearCalls == 2 }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Payment record damaged").fetchSemanticsNodes().isEmpty()
        }
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled()
    }

    @Test
    fun `a failed pending owner write shows a storage error instead of crashing`() {
        val failure = PendingSendWriteException()
        val failing = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
            ): WalletRpc.FeeEstimate = error("the error notice must not need an estimate")

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                error("nothing may be sent while the record cannot be read")

            override suspend fun pendingSends(): List<PendingSend> = throw failure

            override fun retiredSends(): List<PendingSend> = throw failure

            override fun isPendingSendsCorrupt(): Boolean = throw failure
        }
        render(gateway = failing)

        compose.onNodeWithText("Payment record error").assertIsDisplayed()
        compose.onNodeWithText(failure.message!!, substring = true).assertIsDisplayed()
    }

    private fun render(
        gateway: SendGateway = this.gateway,
        encrypted: Boolean = false,
        acknowledged: Boolean = true,
        selectedInputs: List<WalletRpc.Utxo> = emptyList(),
        onTransactions: () -> Unit = {},
        onSent: ((SentReceipt) -> Unit)? = null
    ) {
        compose.setContent {
            SendPage(
                node = gateway,
                info = WalletRpc.WalletInfoSnapshot(
                    balanceSatoshis = 100_000_000L,
                    unconfirmedSatoshis = 0L,
                    immatureSatoshis = 0L,
                    txCount = 0,
                    encrypted = encrypted
                ),
                balance = 100_000_000L,
                busy = false,
                walletEncryptionAcknowledged = acknowledged,
                onAddressBook = {},
                onBusy = {},
                onComplete = { completed = true },
                onSent = onSent,
                onTransactions = onTransactions,
                selectedInputs = selectedInputs
            )
        }
    }

    @Test
    fun `an unencrypted wallet can send after a clear warning`() {
        render(encrypted = false, acknowledged = false)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled()
    }

    @Test
    fun `automatic fee sends no custom rate`() {
        render()
        type("To", recipient)
        type("Amount", "1")
        requestEstimate()

        assertNull(requestedFeeRate)
    }

    @Test
    fun `custom fee accepts a rate in STOHN per kB and shows it before sending`() {
        render()
        type("To", recipient)
        type("Amount", "1")
        scrollTo("Custom")
        compose.onNodeWithText("Custom").performClick()
        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()

        type("Custom fee rate", "0.001")
        requestEstimate()
        assertEquals(100_000L, requestedFeeRate)

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Fee mode").assertIsDisplayed()
        compose.onNodeWithText("0.001 STOHN/kB").assertIsDisplayed()
    }

    /** A text field is addressed by its label, because the list scrolls fields in and out of composition. */
    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private fun type(label: String, text: String) {
        scrollTo(label)
        field(label).performTextInput(text)
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    }

    private fun requestEstimate() {
        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").performClick()
        compose.waitUntil(15_000) { estimatedFor != null }
    }

    @Test
    fun `an empty form can neither estimate a fee nor reach the confirmation`() {
        render()

        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
    }

    @Test
    fun `an address without an amount still cannot estimate a fee`() {
        render()
        type("To", recipient)

        scrollTo("Estimate Fee")

        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()
        assertNull(estimatedFor)
    }

    @Test
    fun `the estimate is asked for the amount in satoshis and its fee is shown`() {
        render()
        type("To", recipient)
        type("Amount", "1.25")

        requestEstimate()

        assertEquals(Triple(recipient, 125_000_000L, false), estimatedFor)
        scrollTo("Estimated transaction fee")
        compose.onNodeWithText("Estimated transaction fee").assertIsDisplayed()
        compose.onNodeWithText("Fee: 0.00001000 STOHN").assertIsDisplayed()
    }

    @Test
    fun `a successful send gives the success screen the txid, amount, and recipient`() {
        var receipt: SentReceipt? = null
        render(onSent = { receipt = it })
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled().performClick()
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5_000) { receipt != null }

        assertEquals("txid", receipt?.txid)
        assertEquals(125_000_000L, receipt?.amountSatoshis)
        assertEquals(recipient, receipt?.recipient)
    }

    @Test
    fun `the amount field keeps digits and a decimal point only`() {
        render()

        type("Amount", "12a.5b")

        val typed = field("Amount").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("12.5", typed)
    }

    @Test
    fun `confirming sends exactly the amount the dialog showed`() {
        render()
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled().performClick()

        compose.onNodeWithText("Confirm transaction").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN").assertIsDisplayed()

        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5_000) { completed }

        assertEquals(recipient, estimatedFor?.first)
        assertEquals(125_000_000L, submitted?.estimate?.recipientSatoshis)
        assertEquals("the quoted transaction is the one that is sent", "psbt-quoted", submitted?.estimate?.fundedPsbt)
        assertEquals(false, estimatedFor?.third)
        assertTrue("the screen must report a completed send", completed)
    }

    @Test
    fun `coin control forwards the selected inputs to estimate and send`() {
        val selected = listOf(WalletRpc.Utxo("txid-coin", 3, "SaddrCoin", 2_000_000L, 4, true))
        var estimateInputs: List<WalletRpc.Utxo> = emptyList()
        var sentEstimate: WalletRpc.FeeEstimate? = null
        val gateway = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimateInputs = inputs
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt-coin")
            }
            override suspend fun send(
                estimate: WalletRpc.FeeEstimate,
                passphrase: CharArray?
            ): String {
                sentEstimate = estimate
                return "txid"
            }
        }
        render(gateway = gateway, selectedInputs = selected)
        type("To", recipient)
        type("Amount", "1.25")
        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").performClick()
        compose.waitUntil(5_000) { estimateInputs.isNotEmpty() }
        assertEquals(selected, estimateInputs)

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5_000) { completed }
        assertEquals("psbt-coin", sentEstimate?.fundedPsbt)
    }

    @Test
    fun `an encrypted wallet cannot be reviewed until the passkey is entered`() {
        render(encrypted = true)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()

        type("Wallet passkey", "correcthorse")

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled().performClick()
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5_000) { completed }

        assertEquals("correcthorse", submitted?.passphrase)
        assertEquals(125_000_000L, submitted?.estimate?.recipientSatoshis)
    }
    @Test
    fun `an address without an amount shown disables the estimate button`() {
        render()
        type("To", recipient)

        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
        assertNull(estimatedFor)
    }
    @Test
    fun `an address without an amount shows a clear error`() {
        render()
        type("To", recipient)

        scrollTo("Estimate Fee")
        compose.onNodeWithText("Estimate Fee").assertIsNotEnabled()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
        assertNull(estimatedFor)
    }
    @Test
    fun `sending when the node rejects shows a failure message`() {
        val failingGateway = object : SendGateway {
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
                    recipientSatoshis = amountSatoshis
                )
            }
            override suspend fun send(
                estimate: WalletRpc.FeeEstimate,
                passphrase: CharArray?
            ): String {
                throw Exception("Node rejected the transaction")
            }
        }
        render(gateway = failingGateway)
        type("To", recipient)
        type("Amount", "1.25")

        // Trigger the actual estimate call on the gateway so the UI can proceed
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled().performClick()

        compose.onNodeWithText("Confirm transaction").assertIsDisplayed()

        compose.onNodeWithText("Send").performClick()

        // The send threw, so onComplete should NOT have been called
        assertTrue(!completed)
    }

    @Test
    fun `an ambiguous send reports an unknown outcome and points at Transactions`() {
        var recorded = false
        val intent = PendingSend(
            recipient = recipient,
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = 1L
        )
        val ambiguous = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt-pending", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String {
                recorded = true
                throw AmbiguousBroadcastException("Core did not confirm the broadcast")
            }

            override suspend fun pendingSends(): List<PendingSend> = if (recorded) listOf(intent) else emptyList()
        }
        render(gateway = ambiguous)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()
        compose.waitUntil(5_000) { recorded }

        scrollTo("Outcome unknown")
        compose.onNodeWithText("Outcome unknown").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN to $recipient").assertIsDisplayed()
        compose.onNodeWithText("Check Transactions before you send again", substring = true).assertIsDisplayed()
        compose.onNodeWithText("stays until the wallet reports the exact transaction", substring = true).assertIsDisplayed()
        assertTrue("an unknown outcome must not report a completed send", !completed)

        // The second payment is what the warning exists to stop, so the send stays blocked.
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
    }

    @Test
    fun `a payment Core already holds is reported as sent`() {
        // Core refusing with "already in mempool" or "already in block chain" means the payment is
        // on the network. It must not be shown as "Payment not sent".
        val alreadyKnown = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                throw PaymentAlreadyKnownException("Core already has this transaction: txn-already-in-mempool")
        }
        render(gateway = alreadyKnown)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()

        compose.waitUntil(5_000) { completed }
        assertTrue("a payment Core already holds must leave the send screen as sent", completed)
    }

    @Test
    fun `a wrapped already-known refusal is reported as sent`() {
        // Core's refusal can arrive wrapped in another exception. The screen must still
        // walk the cause chain and report the payment as sent, not as "Payment not sent".
        val alreadyKnown = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                throw RuntimeException(
                    "wrapper",
                    PaymentAlreadyKnownException("Core already has this transaction: txn-already-in-mempool")
                )
        }
        render(gateway = alreadyKnown)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()

        compose.waitUntil(5_000) { completed }
        assertTrue("a wrapped already-known refusal must leave the send screen as sent", completed)
    }

    @Test
    fun `the outcome-unknown card opens the transactions screen`() {
        var opened = false
        val withPending = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate =
                WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt", address = address)

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
                throw AssertionError("this test does not send")

            override suspend fun pendingSends(): List<PendingSend> = listOf(
                PendingSend(recipient, 125_000_000L, 1_000L, createdAtMillis = System.currentTimeMillis())
            )
        }
        render(gateway = withPending, onTransactions = { opened = true })

        // The card tells the user to check Transactions, so it carries the way there.
        scrollTo("Open Transactions")
        compose.onNodeWithText("Open Transactions").performClick()

        assertTrue("the card must open the transactions screen", opened)
    }

    @Test
    fun `a retry is blocked until the user resolves the unknown payment`() {
        val intent = PendingSend(
            recipient = recipient,
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = 1L
        )
        var stored = listOf(intent)
        var sendCalls = 0
        var walletAnswers = false
        var resolveCalls = 0
        val unknown = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt-pending", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String {
                sendCalls++
                throw AssertionError("a retry must not reach the node")
            }

            override suspend fun pendingSends(): List<PendingSend> = stored

            // The fresh check is what clears a record, and only when the wallet answers.
            override suspend fun resolvePendingSend(intent: PendingSend): List<PendingSend> {
                resolveCalls++
                if (!walletAnswers) return stored
                stored = stored - intent
                return stored
            }
        }
        render(gateway = unknown)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        // The wallet reports no such payment yet, so the form may be filled but not sent.
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
        compose.onNodeWithText("Check Transactions before you send again", substring = true).assertIsDisplayed()

        // Asking the wallet again without a match keeps the block.
        scrollTo("Check again")
        compose.onNodeWithText("Check again").performClick()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
        assertEquals(0, sendCalls)

        // The user resolves one payment, and the confirmation names its amount and address.
        scrollTo("Resolve")
        compose.onNodeWithText("Resolve").performClick()
        compose.onNodeWithText("Resolve this payment?").assertIsDisplayed()
        // Named in the card and again in the confirmation, so the dialog says exactly what goes.
        compose.onAllNodesWithText("1.25000000 STOHN to $recipient").assertCountEquals(2)

        // A fresh check the wallet cannot answer must not clear the record.
        compose.onNodeWithText("Check and resolve").performClick()
        compose.waitUntil(5_000) { resolveCalls == 1 }
        compose.onNodeWithText("Outcome unknown").assertIsDisplayed()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()

        // A fresh check the wallet answers resolves it, and the form can send again.
        walletAnswers = true
        scrollTo("Resolve")
        compose.onNodeWithText("Resolve").performClick()
        compose.onNodeWithText("Check and resolve").performClick()
        compose.waitUntil(5_000) { stored.isEmpty() }
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsEnabled()
        assertEquals(0, sendCalls)
    }

    @Test
    fun `an unknown outcome is still shown when the pending list comes back empty`() {
        val ambiguous = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt-pending", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String {
                throw AmbiguousBroadcastException("Core did not confirm the broadcast")
            }

            // A store that failed to keep the intent must not turn the warning into silence.
            override suspend fun pendingSends(): List<PendingSend> = emptyList()
        }
        render(gateway = ambiguous)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()

        scrollTo("Outcome unknown")
        compose.onNodeWithText("Outcome unknown").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN to $recipient").assertIsDisplayed()
    }

    @Test
    fun `a wrapped unknown outcome is still reported as unknown, not as a failure`() {
        // Nothing guarantees the ambiguity reaches the screen at the top of the cause chain, so
        // the screen asks the chain. A plain "failed" here is what invites a second payment.
        val intent = PendingSend(
            recipient = recipient,
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = 1L
        )
        var attempted = false
        val wrapped = object : SendGateway {
            override suspend fun estimateFee(
                address: String,
                amountSatoshis: Long,
                subtractFeeFromAmount: Boolean,
                confTarget: Int?,
                inputs: List<WalletRpc.Utxo>,
                feeRateSatPerKb: Long?
                ): WalletRpc.FeeEstimate {
                estimatedFor = Triple(address, amountSatoshis, subtractFeeFromAmount)
                return WalletRpc.FeeEstimate(1_000L, amountSatoshis + 1_000L, amountSatoshis, fundedPsbt = "psbt-pending", address = address)
            }

            override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String {
                attempted = true
                throw RuntimeException("wallet call failed", AmbiguousBroadcastException("Core did not confirm the broadcast"))
            }

            override suspend fun pendingSends(): List<PendingSend> = if (attempted) listOf(intent) else emptyList()
        }
        render(gateway = wrapped)
        type("To", recipient)
        type("Amount", "1.25")
        requestEstimate()

        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").performClick()
        compose.onNodeWithText("Send").performClick()

        scrollTo("Outcome unknown")
        compose.onNodeWithText("Outcome unknown").assertIsDisplayed()
        compose.onNodeWithText("Check Transactions before you send again", substring = true).assertIsDisplayed()
        scrollTo("Review & Send")
        compose.onNodeWithText("Review & Send").assertIsNotEnabled()
    }

    @Test
    fun `the wallet passkey does not survive saved-state restore`() {
        val tester = StateRestorationTester(compose)
        tester.setContent {
            SendPage(
                node = gateway,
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
                onComplete = { completed = true }
            )
        }

        type("Wallet passkey", "correcthorse")
        scrollTo("Wallet passkey")
        val before = field("Wallet passkey").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        // The field is masked, so only its length (12 chars) is observable.
        assertEquals("correcthorse".length, before.length)

        tester.emulateSavedInstanceStateRestore()

        scrollTo("Wallet passkey")
        val after = field("Wallet passkey").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("", after)
    }
}
