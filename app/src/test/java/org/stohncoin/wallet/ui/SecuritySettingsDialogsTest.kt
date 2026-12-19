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

/**
 * The Security settings dialogs, rendered without the Android keystore.
 *
 * [SecurityPinDialog] and [DisableBiometricDialog] take the PIN check as a callback, so these
 * tests pin the rule the user sees: changing or disabling the PIN and turning off biometric unlock
 * must all reject a wrong current PIN and accept the right one.
 */
@RunWith(RobolectricTestRunner::class)
class SecuritySettingsDialogsTest {

    @get:Rule
    val compose = createComposeRule()

    private val currentPin = "123456"

    private fun verify(pin: String): AppAuthManager.PinVerdict =
        if (pin == currentPin) AppAuthManager.PinVerdict.Success else AppAuthManager.PinVerdict.Incorrect

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private fun enter(text: String, label: String) {
        field(label).performTextInput(text)
    }

    @Test
    fun `changing the PIN fails on a wrong current PIN`() {
        val saved = mutableListOf<String>()
        compose.setContent {
            SecurityPinDialog(
                hasPin = true,
                onDismiss = {},
                verifyCurrentPin = ::verify,
                onPinSaved = { saved += it },
                onLockDisabled = {}
            )
        }

        enter("000000", "Current PIN")
        enter("654321", "New PIN (6 digits)")
        enter("654321", "Confirm PIN")
        compose.onNodeWithText("Change PIN").performClick()

        assertTrue("a wrong current PIN must not save a new PIN", saved.isEmpty())
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test
    fun `changing the PIN succeeds on the right current PIN`() {
        val saved = mutableListOf<String>()
        var dismissed = false
        compose.setContent {
            SecurityPinDialog(
                hasPin = true,
                onDismiss = { dismissed = true },
                verifyCurrentPin = ::verify,
                onPinSaved = { saved += it },
                onLockDisabled = {}
            )
        }

        enter(currentPin, "Current PIN")
        enter("654321", "New PIN (6 digits)")
        enter("654321", "Confirm PIN")
        compose.onNodeWithText("Change PIN").performClick()

        assertEquals(listOf("654321"), saved)
        assertTrue("the dialog must close after the PIN changes", dismissed)
    }

    @Test
    fun `disabling app lock fails on a wrong current PIN`() {
        var disabled = false
        compose.setContent {
            SecurityPinDialog(
                hasPin = true,
                onDismiss = {},
                verifyCurrentPin = ::verify,
                onPinSaved = {},
                onLockDisabled = { disabled = true }
            )
        }

        enter("000000", "Current PIN")
        compose.onNodeWithText("Disable").performClick()

        assertFalse("a wrong current PIN must not disable app lock", disabled)
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test
    fun `disabling app lock succeeds on the right current PIN`() {
        var disabled = false
        var dismissed = false
        compose.setContent {
            SecurityPinDialog(
                hasPin = true,
                onDismiss = { dismissed = true },
                verifyCurrentPin = ::verify,
                onPinSaved = {},
                onLockDisabled = { disabled = true }
            )
        }

        enter(currentPin, "Current PIN")
        compose.onNodeWithText("Disable").performClick()

        assertTrue("the right current PIN must disable app lock", disabled)
        assertTrue("the dialog must close after app lock is disabled", dismissed)
    }

    @Test
    fun `disabling biometric unlock fails on a wrong current PIN`() {
        var disabled = false
        compose.setContent {
            DisableBiometricDialog(
                onDismiss = {},
                verifyCurrentPin = ::verify,
                onDisabled = { disabled = true }
            )
        }

        enter("000000", "Current PIN")
        compose.onNodeWithText("Disable").performClick()

        assertFalse("a wrong current PIN must not disable biometric unlock", disabled)
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test
    fun `disabling biometric unlock succeeds on the right current PIN`() {
        var disabled = false
        var dismissed = false
        compose.setContent {
            DisableBiometricDialog(
                onDismiss = { dismissed = true },
                verifyCurrentPin = ::verify,
                onDisabled = { disabled = true }
            )
        }

        enter(currentPin, "Current PIN")
        compose.onNodeWithText("Disable").performClick()

        assertTrue("the right current PIN must disable biometric unlock", disabled)
        assertTrue("the dialog must close after biometric unlock is turned off", dismissed)
    }
}
