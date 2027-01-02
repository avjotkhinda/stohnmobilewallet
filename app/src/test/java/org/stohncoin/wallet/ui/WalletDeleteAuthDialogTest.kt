@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.security.AppAuthManager

/** The wallet delete authorization dialog accepts only the PIN or passkey, never a wrong value. */
@RunWith(RobolectricTestRunner::class)
class WalletDeleteAuthDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    @Test
    fun correctPinDeletesTheWallet() {
        var authorized = false
        var dismissed = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PIN),
                verifyPin = { AppAuthManager.PinVerdict.Success },
                verifyPasskey = { false },
                onDismiss = { dismissed = true },
                onAuthorized = { authorized = true }
            )
        }

        field("App-lock PIN").performTextInput("123456")
        compose.onNodeWithText("Delete").performClick()

        assertTrue("a correct PIN must allow the delete", authorized)
        assertFalse("an authorized delete must not dismiss as canceled", dismissed)
    }

    @Test
    fun wrongPinKeepsTheWallet() {
        var authorized = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PIN),
                verifyPin = { AppAuthManager.PinVerdict.Incorrect },
                verifyPasskey = { false },
                onDismiss = {},
                onAuthorized = { authorized = true }
            )
        }

        field("App-lock PIN").performTextInput("000000")
        compose.onNodeWithText("Delete").performClick()

        assertFalse("a wrong PIN must not delete the wallet", authorized)
        compose.onNodeWithText("Incorrect PIN").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
    }

    @Test
    fun lockedPinKeepsTheWallet() {
        var authorized = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PIN),
                verifyPin = { AppAuthManager.PinVerdict.Blocked(30_500L) },
                verifyPasskey = { false },
                onDismiss = {},
                onAuthorized = { authorized = true }
            )
        }

        field("App-lock PIN").performTextInput("000000")
        compose.onNodeWithText("Delete").performClick()

        assertFalse("a locked PIN must not delete the wallet", authorized)
        compose.onNodeWithText("Too many attempts. Try again in 30 s").assertIsDisplayed()
    }

    @Test
    fun correctPasskeyDeletesTheWallet() {
        var authorized = false
        var checked: Boolean? = null
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PASSKEY),
                verifyPin = { AppAuthManager.PinVerdict.Success },
                verifyPasskey = { checked = true; true },
                onDismiss = {},
                onAuthorized = { authorized = true }
            )
        }

        field("Wallet passkey").performTextInput("correct passkey")
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5_000) { authorized }

        assertEquals(true, checked)
        assertTrue("a correct passkey must allow the delete", authorized)
    }

    @Test
    fun wrongPasskeyKeepsTheWallet() {
        var authorized = false
        var checked = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PASSKEY),
                verifyPin = { AppAuthManager.PinVerdict.Success },
                verifyPasskey = { checked = true; false },
                onDismiss = {},
                onAuthorized = { authorized = true }
            )
        }

        field("Wallet passkey").performTextInput("wrong passkey")
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5_000) { checked }
        compose.waitForIdle()

        assertFalse("a wrong passkey must not delete the wallet", authorized)
        compose.onNodeWithText("Incorrect wallet passkey").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
    }

    @Test
    fun cancelKeepsTheWallet() {
        var authorized = false
        var dismissed = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PIN),
                verifyPin = { AppAuthManager.PinVerdict.Success },
                verifyPasskey = { false },
                onDismiss = { dismissed = true },
                onAuthorized = { authorized = true }
            )
        }

        compose.onNodeWithText("Cancel").performClick()

        assertTrue("cancel must close the dialog", dismissed)
        assertFalse("cancel must not delete the wallet", authorized)
    }

    @Test
    fun cancelPasskeyKeepsTheWallet() {
        var authorized = false
        var dismissed = false
        compose.setContent {
            WalletDeleteAuthDialog(
                request = WalletDeleteAuthRequest("savings", WalletDeleteAuthMode.PASSKEY),
                verifyPin = { AppAuthManager.PinVerdict.Success },
                verifyPasskey = { false },
                onDismiss = { dismissed = true },
                onAuthorized = { authorized = true }
            )
        }

        compose.onNodeWithText("Cancel").performClick()

        assertTrue("cancel must close the passkey prompt", dismissed)
        assertFalse("cancel must not delete the wallet", authorized)
    }
}
