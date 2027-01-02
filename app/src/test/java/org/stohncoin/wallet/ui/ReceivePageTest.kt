@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController

@RunWith(RobolectricTestRunner::class)
class ReceivePageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `receive page shows the current address, regenerate action and address aggregation`() {
        val current = "SaddrCurrentReceiveAddressForTests"
        val old = "SaddrOldReceiveAddressForTests"
        var regenerated = 0
        compose.setContent {
            ReceivePage(
                addresses = listOf(
                    NodeController.ReceiveAddressSummary(old, 100_000_000L, current = false),
                    NodeController.ReceiveAddressSummary(current, 250_000_000L, current = true)
                ),
                balanceSatoshis = 400_000_000L,
                busy = false,
                onCopy = {},
                onRegenerate = { regenerated++ }
            )
        }

        compose.onAllNodesWithText(current).assertCountEquals(2)
        compose.onNodeWithText("Regenerate New Address").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Wallet Address Aggregation").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Combined wallet balance: 4.00000000 STOHN")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Current").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Received 2.50000000 STOHN").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(old).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Received 1.00000000 STOHN").performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("Regenerate New Address").performScrollTo().performClick()
        assertEquals("tapping Regenerate must request a new address", 1, regenerated)
    }
}
