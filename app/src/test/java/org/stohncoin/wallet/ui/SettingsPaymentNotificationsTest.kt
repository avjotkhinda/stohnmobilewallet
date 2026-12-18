package org.stohncoin.wallet.ui

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.PaymentNotifier

@RunWith(RobolectricTestRunner::class)
class SettingsPaymentNotificationsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun render() {
        compose.setContent {
            SettingsPage(
                state = NodeController.State(status = NodeController.Status.STOPPED),
                info = null,
                onSecurity = {},
                onImport = {},
                onLock = {},
                onNode = {},
                onWallets = {},
                onAddressBook = {}
            )
        }
    }

    @Test
    fun paymentNotificationSettingTurnsOffAndOn() {
        render()

        compose.onNodeWithText("Payment notifications").performScrollTo().performClick()
        assertFalse(PaymentNotifier.isEnabled(context))
        compose.onNodeWithText("Off").performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("Payment notifications").performScrollTo().performClick()
        assertTrue(PaymentNotifier.isEnabled(context))
    }

    @Test
    fun androidNotificationPermissionOffShowsNoticeAndSettingsButton() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        render()

        compose.onNodeWithText("Android notifications are off").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open notification settings").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun androidNotificationPermissionOnHidesNotice() {
        render()

        compose.onNodeWithText("Android notifications are off").assertDoesNotExist()
    }
}
