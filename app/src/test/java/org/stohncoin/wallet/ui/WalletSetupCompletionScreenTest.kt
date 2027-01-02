@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WalletSetupCompletionScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(backupSaved: Boolean, backupVerified: Boolean) {
        compose.setContent {
            MaterialTheme(colorScheme = DarkScheme) {
                Column {
                    SetupCompletionScreen(
                        backupSaved = backupSaved,
                        backupVerified = backupVerified,
                        walletHasPasskey = true,
                        appLockSet = true,
                        createdName = "Test wallet",
                        onFinished = {}
                    )
                }
            }
        }
    }

    @Test
    fun `a verified backup shows saved and verified`() {
        render(backupSaved = true, backupVerified = true)

        compose.onNodeWithText("Saved and verified").assertIsDisplayed()
        compose.onNodeWithText("Saved, not verified").assertDoesNotExist()
        compose.onNodeWithText("Skipped").assertDoesNotExist()
    }

    @Test
    fun `a saved backup without verification shows saved not verified`() {
        render(backupSaved = true, backupVerified = false)

        compose.onNodeWithText("Saved, not verified").assertIsDisplayed()
        compose.onNodeWithText("Saved and verified").assertDoesNotExist()
    }

    @Test
    fun `a skipped backup shows skipped`() {
        render(backupSaved = false, backupVerified = false)

        compose.onNodeWithText("Skipped").assertIsDisplayed()
        compose.onNodeWithText("Saved, not verified").assertDoesNotExist()
        compose.onNodeWithText("Saved and verified").assertDoesNotExist()
    }
}
