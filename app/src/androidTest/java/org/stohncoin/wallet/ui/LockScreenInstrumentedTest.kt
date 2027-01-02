package org.stohncoin.wallet.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.stohncoin.wallet.security.AppAuthManager
import org.stohncoin.wallet.security.PinThrottle

/**
 * Drives the real [LockScreen] with the Android Keystore-backed app-lock store.
 *
 * The JVM tests render [LockScreenContent] with supplied state. This test proves the store and the
 * screen agree on a device: a correct PIN unlocks, a wrong one reports a failure, and the failure
 * after the free attempts blocks both the PIN field and the Unlock button.
 */
@RunWith(AndroidJUnit4::class)
class LockScreenInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        AppAuthManager.clearPin(context)
        assertTrue("the app-lock store must be available on the test device", AppAuthManager.isStoreAvailable(context))
        AppAuthManager.setPin(context, CORRECT_PIN)
    }

    @After
    fun tearDown() {
        AppAuthManager.clearPin(context)
    }

    private fun renderLockScreen() {
        compose.setContent {
            var unlocked by remember { mutableStateOf(false) }
            if (unlocked) {
                Text("Wallet unlocked")
            } else {
                LockScreen(onUnlocked = { unlocked = true })
            }
        }
    }

    private fun enterPin(pin: String) {
        compose.onNode(hasSetTextAction()).performTextInput(pin)
        compose.waitForIdle()
    }

    private fun pressUnlock() {
        compose.onNodeWithText("Unlock").performClick()
        compose.waitForIdle()
    }

    private fun waitForText(text: String, timeoutMillis: Long = 15_000L) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun correctPinUnlocksTheWallet() {
        renderLockScreen()
        compose.onNodeWithText("Stohn Wallet Locked").assertIsDisplayed()

        enterPin(CORRECT_PIN)
        compose.onNodeWithText("Unlock").assertIsEnabled()
        pressUnlock()

        waitForText("Wallet unlocked")
        compose.onNodeWithText("Wallet unlocked").assertIsDisplayed()
    }

    @Test
    fun wrongPinShowsIncorrectPinAndDoesNotUnlock() {
        renderLockScreen()

        enterPin("000000")
        pressUnlock()

        waitForText("Incorrect PIN")
        compose.onNodeWithText("Incorrect PIN").assertIsDisplayed()
        compose.onNodeWithText("Wallet unlocked").assertDoesNotExist()
        compose.onNodeWithText("Stohn Wallet Locked").assertIsDisplayed()
    }

    @Test
    fun wrongPinAfterTheFreeAttemptsBlocksTheLockScreen() {
        renderLockScreen()

        repeat(PinThrottle.FREE_ATTEMPTS) {
            enterPin("999999")
            pressUnlock()
            waitForText("Incorrect PIN")
        }

        enterPin("999999")
        pressUnlock()

        waitForText("Too many attempts")
        compose.onNodeWithText("Too many attempts").assertIsDisplayed()
        compose.onNodeWithText("Try again in", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Enter PIN").assertIsNotEnabled()
        compose.onNodeWithText("Unlock").assertIsNotEnabled()
        compose.onNodeWithText("Wallet unlocked").assertDoesNotExist()
        assertEquals(false, AppAuthManager.submitPin(context, CORRECT_PIN) is AppAuthManager.PinVerdict.Success)
    }

    private companion object {
        const val CORRECT_PIN = "123456"
    }
}
