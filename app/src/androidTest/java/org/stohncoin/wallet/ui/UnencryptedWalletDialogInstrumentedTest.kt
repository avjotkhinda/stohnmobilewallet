package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The unencrypted-wallet dialog cannot be dismissed; only setting a passkey leaves it. */
@RunWith(AndroidJUnit4::class)
class UnencryptedWalletDialogInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unencryptedWalletDialogBlocksDismissalAndOpensPasskeySetup() {
        var openedPasskeySetup = false
        compose.setContent {
            UnencryptedWalletDialog(onSetPasskey = { openedPasskeySetup = true })
        }

        compose.onNodeWithText("Wallet is not encrypted").assertIsDisplayed()
        compose.onNodeWithText("Set wallet passkey").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
        compose.onNodeWithText("Not now").assertDoesNotExist()
        compose.onNodeWithText("Later").assertDoesNotExist()

        // Back is a dismissal request in AlertDialog; the no-op handler must keep the gate open.
        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText("Wallet is not encrypted").assertIsDisplayed()
        compose.onNodeWithText("Set wallet passkey").assertIsDisplayed()

        compose.onNodeWithText("Set wallet passkey").performClick()
        assertTrue("the only button must open passkey setup", openedPasskeySetup)
    }
}
