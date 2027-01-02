package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController

/** The Delete button on a wallet card asks for confirmation before deleting it. */
@RunWith(RobolectricTestRunner::class)
class WalletManagerDeleteDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private fun render(onDelete: (String) -> Unit) {
        compose.setContent {
            WalletManagerPage(
                balance = 0L,
                info = null,
                wallets = listOf(
                    NodeController.WalletSummary(name = "savings", loaded = true, active = false)
                ),
                activeWalletName = "savings",
                nodeRunning = true,
                onImport = {},
                onSecurity = {},
                onCreate = {},
                onSwitch = {},
                onUnload = {},
                onDelete = onDelete
            )
        }
    }

    @Test
    fun tappingDeleteOpensTheDialogAndConfirmingCallsOnDelete() {
        val deleted = mutableListOf<String>()
        render { deleted += it }

        compose.onNodeWithText("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete wallet 'savings'?").assertIsDisplayed()

        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()

        assertEquals(listOf("savings"), deleted)
        compose.onNodeWithText("Delete wallet 'savings'?").assertDoesNotExist()
    }

    @Test
    fun cancelDoesNotCallOnDelete() {
        var deleted: String? = null
        render { deleted = it }

        compose.onNodeWithText("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete wallet 'savings'?").assertIsDisplayed()

        compose.onNodeWithText("Cancel").performClick()

        assertNull("Cancel must not delete the wallet", deleted)
        compose.onNodeWithText("Delete wallet 'savings'?").assertDoesNotExist()
    }
}
