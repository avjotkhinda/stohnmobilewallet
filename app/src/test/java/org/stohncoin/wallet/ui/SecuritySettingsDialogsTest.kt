package org.stohncoin.wallet.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
 * [SecurityPinDialog], [EnableBiometricDialog] and [DisableBiometricDialog] take the PIN check as
 * a callback, so these tests pin the rule the user sees: changing or disabling the PIN and turning
 * biometric unlock on or off must all reject a wrong current PIN and accept the right one.
 */
@RunWith(RobolectricTestRunner::class)
class SecuritySettingsDialogsTest {

    @get:Rule
    val compose = createComposeRule()

    private val currentPin = "123456"

    /** In-memory seams for [SecurityPage], so its success path runs without the Android keystore. */
    private class FakeSeams {
        var pin = ""
        var hasPin = false
        var appLock = false
        var biometric = false
        var grace = 30_000L
        val calls = mutableListOf<String>()
        val toasts = mutableListOf<Pair<String, Boolean>>()

        val seams = SecuritySettingsSeams(
            isAppLockEnabled = { hasPin && appLock },
            isBiometricEnabled = { hasPin && biometric },
            hasPin = { hasPin },
            lockGraceMillis = { grace },
            submitPin = { if (it == pin) AppAuthManager.PinVerdict.Success else AppAuthManager.PinVerdict.Incorrect },
            setPin = { calls += "setPin:$it"; pin = it; hasPin = true; appLock = true },
            clearPin = { calls += "clearPin"; pin = ""; hasPin = false; appLock = false; biometric = false },
            setBiometricEnabled = { enabled ->
                calls += "biometric:$enabled"
                if (enabled && !hasPin) false else { biometric = enabled; true }
            },
            setLockGraceMillis = { grace = it },
            deleteBiometricKey = { calls += "deleteBiometricKey" },
            toast = { message, long -> toasts.add(message to long) }
        )
    }

    private fun renderPage(fake: FakeSeams) {
        compose.setContent {
            SecurityPage(
                info = null,
                onBackup = {},
                onChangePasskey = {},
                onLock = {},
                seams = fake.seams
            )
        }
    }

    private fun verify(pin: String): AppAuthManager.PinVerdict =
        if (pin == currentPin) AppAuthManager.PinVerdict.Success else AppAuthManager.PinVerdict.Incorrect

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private fun enter(text: String, label: String) {
        field(label).performTextInput(text)
    }

    @Test
    fun `SecurityPage opens the PIN dialog directly when asked`() {
        val fake = FakeSeams().apply {
            pin = currentPin
            hasPin = true
            appLock = true
        }
        var consumed = false
        compose.setContent {
            SecurityPage(
                info = null,
                onBackup = {},
                onChangePasskey = {},
                onLock = {},
                seams = fake.seams,
                openPinDialogOnStart = true,
                onPinDialogOpened = { consumed = true }
            )
        }

        compose.onNodeWithText("Change App Lock PIN").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("Current PIN")).assertIsDisplayed()
        assertTrue("the one-shot open request must be consumed", consumed)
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
    fun `SecurityPage saves and changes the PIN and shows the success toast`() {
        val fake = FakeSeams()
        renderPage(fake)

        compose.onNodeWithText("App Lock (PIN)").performClick()
        enter("123456", "Enter PIN (6 digits)")
        enter("123456", "Confirm PIN")
        compose.onNodeWithText("Set PIN").performClick()

        assertTrue("the new PIN must be stored", fake.hasPin && fake.appLock && fake.pin == "123456")
        assertEquals(listOf("setPin:123456"), fake.calls)
        assertEquals(listOf("PIN set successfully" to false), fake.toasts)
        compose.onNodeWithText("Enabled · PIN ••••").assertIsDisplayed()

        compose.onNodeWithText("App Lock (PIN)").performClick()
        enter("123456", "Current PIN")
        enter("654321", "New PIN (6 digits)")
        enter("654321", "Confirm PIN")
        compose.onNodeWithText("Change PIN").performClick()

        assertEquals(listOf("setPin:123456", "setPin:654321"), fake.calls)
        assertEquals("PIN changed successfully" to false, fake.toasts.last())
        compose.onNodeWithText("Enabled · PIN ••••").assertIsDisplayed()
    }

    @Test
    fun `SecurityPage disables app lock and biometric unlock and shows the success toast`() {
        val fake = FakeSeams().apply {
            pin = currentPin
            hasPin = true
            appLock = true
            biometric = true
        }
        renderPage(fake)
        compose.onNodeWithText("Enabled · PIN ••••").assertIsDisplayed()
        compose.onNodeWithText("Enabled").assertIsDisplayed()

        compose.onNodeWithText("App Lock (PIN)").performClick()
        enter(currentPin, "Current PIN")
        compose.onNodeWithText("Disable").performClick()

        assertFalse("app lock must be off after disabling", fake.hasPin || fake.appLock)
        assertFalse("biometric unlock must be off after disabling app lock", fake.biometric)
        assertFalse(fake.seams.hasPin() || fake.seams.isAppLockEnabled() || fake.seams.isBiometricEnabled())
        assertEquals(listOf("clearPin", "deleteBiometricKey"), fake.calls)
        assertEquals(listOf("App lock disabled" to false), fake.toasts)
        compose.onAllNodesWithText("Disabled").assertCountEquals(2)
        compose.onNodeWithText("Enabled · PIN ••••").assertDoesNotExist()
    }

    @Test
    fun `enabling biometric unlock fails on a wrong current PIN`() {
        var enabled = false
        compose.setContent {
            EnableBiometricDialog(
                onDismiss = {},
                verifyCurrentPin = ::verify,
                onEnabled = { enabled = true }
            )
        }

        enter("000000", "Current PIN")
        compose.onNodeWithText("Enable").performClick()

        assertFalse("a wrong current PIN must not enable biometric unlock", enabled)
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test
    fun `enabling biometric unlock succeeds on the right current PIN`() {
        var enabled = false
        var dismissed = false
        compose.setContent {
            EnableBiometricDialog(
                onDismiss = { dismissed = true },
                verifyCurrentPin = ::verify,
                onEnabled = { enabled = true }
            )
        }

        enter(currentPin, "Current PIN")
        compose.onNodeWithText("Enable").performClick()

        assertTrue("the right current PIN must enable biometric unlock", enabled)
        assertTrue("the dialog must close after biometric unlock is turned on", dismissed)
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
