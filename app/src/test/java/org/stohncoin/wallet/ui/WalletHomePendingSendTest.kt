@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.PendingSend
import org.stohncoin.wallet.wallet.BackupReminder

/**
 * The wallet home repeats the unknown-outcome warning. A user who leaves the send screen must not
 * stop seeing it, or the next send could pay twice.
 */
@RunWith(RobolectricTestRunner::class)
class WalletHomePendingSendTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var node: NodeController

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        node = NodeController.get(context)
    }

    private fun render(pendingSends: List<PendingSend>) {
        compose.setContent {
            WalletHome(
                node = node,
                state = NodeController.State(status = NodeController.Status.STOPPED),
                // A fresh backup keeps the backup card out of the way of this assertion.
                reminder = BackupReminder.State(lastBackupAt = System.currentTimeMillis()),
                balance = 0L,
                transactions = emptyList(),
                busy = false,
                onTransaction = {},
                onSend = {},
                onReceive = {},
                onActivity = {},
                onNode = {},
                onBackup = {},
                pendingSends = pendingSends
            )
        }
    }

    @Test
    fun `the home screen repeats the unknown-outcome warning`() {
        val intent = PendingSend(
            recipient = "SRecipientAddressForTests0000000000000000",
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = System.currentTimeMillis()
        )

        render(listOf(intent))

        compose.onNodeWithText("Outcome unknown").assertIsDisplayed()
        compose.onNodeWithText("1.25000000 STOHN to ${intent.recipient}").assertIsDisplayed()
        compose.onNodeWithText("Check Transactions before you send again", substring = true).assertIsDisplayed()
    }

    @Test
    fun `no warning is shown when every pending payment is resolved`() {
        render(emptyList())

        compose.onNodeWithText("Outcome unknown").assertDoesNotExist()
    }

    @Test
    fun `the resolve button opens the confirm dialog`() {
        val intent = PendingSend(
            recipient = "SRecipientAddressForTests0000000000000000",
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = System.currentTimeMillis()
        )

        render(listOf(intent))

        compose.onNodeWithText("Resolve").performClick()
        compose.onNodeWithText("Resolve this payment?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Resolve this payment?").assertDoesNotExist()
    }

    @Test
    fun `confirming resolve closes the dialog`() {
        val intent = PendingSend(
            recipient = "SRecipientAddressForTests0000000000000000",
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = System.currentTimeMillis()
        )

        render(listOf(intent))

        compose.onNodeWithText("Resolve").performClick()
        compose.onNodeWithText("Resolve this payment?").assertIsDisplayed()
        // The row and the dialog both say "Resolve"; the confirm button is the second one.
        compose.onAllNodesWithText("Resolve").get(1).performClick()
        compose.waitUntil(5_000) {
            try {
                compose.onAllNodesWithText("Resolve this payment?").fetchSemanticsNodes().isEmpty()
            } catch (t: Throwable) {
                true
            }
        }
        compose.onNodeWithText("Resolve this payment?").assertDoesNotExist()
    }
}
