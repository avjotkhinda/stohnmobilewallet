@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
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
import org.junit.Assert.assertTrue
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

    private fun render(
        onBackup: (String) -> Unit = {},
        nodeRunning: Boolean = true,
        onDelete: (String) -> Unit
    ) {
        compose.setContent {
            WalletManagerPage(
                balance = 0L,
                info = null,
                wallets = listOf(
                    NodeController.WalletSummary(name = "savings", loaded = true, active = false)
                ),
                activeWalletName = "savings",
                nodeRunning = nodeRunning,
                onImport = {},
                onSecurity = {},
                onCreate = {},
                onSwitch = {},
                onUnload = {},
                onDelete = onDelete,
                onBackup = onBackup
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
    fun deleteIsAvailableWhileTheNodeIsStopped() {
        val deleted = mutableListOf<String>()
        render(nodeRunning = false) { deleted += it }

        compose.onNodeWithText("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete wallet 'savings'?").assertIsDisplayed()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()

        assertEquals(listOf("savings"), deleted)
    }

    @Test
    fun backUpFirstIsHiddenWhileTheNodeIsStopped() {
        val backedUp = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        render(onBackup = { backedUp += it }, nodeRunning = false, onDelete = { deleted += it })

        compose.onNodeWithText("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete wallet 'savings'?").assertIsDisplayed()

        compose.onNodeWithText("Back up first").assertDoesNotExist()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue("Back up must not start while the node is stopped", backedUp.isEmpty())
        assertTrue("the dialog must not delete on its own", deleted.isEmpty())
    }

    @Test
    fun backUpFirstCallsOnBackupAndDoesNotDelete() {
        var deleted: String? = null
        val backedUp = mutableListOf<String>()
        render(onDelete = { deleted = it }, onBackup = { backedUp += it })

        compose.onNodeWithText("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete wallet 'savings'?").assertIsDisplayed()

        compose.onNodeWithText("Back up first").performClick()

        assertEquals(listOf("savings"), backedUp)
        assertNull("Back up first must not delete the wallet", deleted)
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
