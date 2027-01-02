@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SentSuccessPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val recipient = "SRecipientAddressForTests0000000000000000"

    @Test
    fun `success screen shows the check, amount, recipient, and View Details`() {
        var details = false
        compose.setContent {
            SentSuccessPage(
                receipt = SentReceipt("txid", 5_000_000_000L, recipient),
                onViewDetails = { details = true },
                onDone = {}
            )
        }

        compose.onNodeWithContentDescription("Payment sent").assertIsDisplayed()
        compose.onNodeWithText("Sent!").assertIsDisplayed()
        compose.onNodeWithText("50 STOHN").assertIsDisplayed()
        compose.onNodeWithText("You have sent 50 STOHN to").assertIsDisplayed()
        compose.onNodeWithText(recipient).assertIsDisplayed()

        compose.onNodeWithText("View Details").performClick()
        assertTrue("View Details must open the transaction details", details)
    }
}
