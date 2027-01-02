package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The unencrypted-wallet offer recommends a passkey, and the user may decline it for now. */
@RunWith(AndroidJUnit4::class)
class UnencryptedWalletDialogInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unencryptedWalletDialogCanSetOrDeclineAPasskey() {
        var openedPasskeySetup = false
        var dismissed = false
        compose.setContent {
            UnencryptedWalletDialog(
                onSetPasskey = { openedPasskeySetup = true },
                onDismiss = { dismissed = true }
            )
        }

        compose.onNodeWithText("Wallet is not encrypted").assertIsDisplayed()
        compose.onNodeWithText("Set wallet passkey").assertIsDisplayed()

        // The offer can be declined with the Not now button as well as Back.
        compose.onNodeWithText("Not now").performClick()
        compose.waitForIdle()
        assertTrue("Not now must be able to decline the offer", dismissed)
    }

    @Test
    fun unencryptedWalletDialogOpensPasskeySetup() {
        var openedPasskeySetup = false
        compose.setContent {
            UnencryptedWalletDialog(onSetPasskey = { openedPasskeySetup = true })
        }

        compose.onNodeWithText("Wallet is not encrypted").assertIsDisplayed()
        compose.onNodeWithText("Set wallet passkey").performClick()
        assertTrue("the main button must open passkey setup", openedPasskeySetup)
    }
}
