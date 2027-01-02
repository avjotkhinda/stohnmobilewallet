@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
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
import org.robolectric.shadows.ShadowToast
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

    private fun render(overrideContext: Context? = null) {
        val content: @androidx.compose.runtime.Composable () -> Unit = {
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
        compose.setContent {
            if (overrideContext == null) {
                content()
            } else {
                val resultOwner = requireNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(
                    LocalContext provides overrideContext,
                    LocalActivityResultRegistryOwner provides resultOwner
                ) { content() }
            }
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
    fun failedPaymentNotificationSaveKeepsTheOldValueAndShowsTheError() {
        val prefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PaymentNotifier.KEY_ENABLED, true).commit()
        render(FailingCommitContext(context))

        compose.onNodeWithText("Payment notifications").performScrollTo().performClick()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()

        compose.onNodeWithText("On · Sent and received payments").performScrollTo().assertIsDisplayed()
        assertTrue("a failed save must not turn notifications off", PaymentNotifier.isEnabled(context))
        val message = ShadowToast.getTextOfLatestToast()
        assertTrue("the failure must be reported: $message", message.contains("Could not save payment notification state"))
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

    private class FailingCommitContext(base: Context) : ContextWrapper(base) {
        private val failing = FailingPrefs(base.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE))

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == PaymentNotifier.PREFS) failing else super.getSharedPreferences(name, mode)
    }

    private class FailingPrefs(private val delegate: SharedPreferences) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            delegate.getStringSet(key, defValues)
        override fun getInt(key: String?, defValue: Int): Int = delegate.getInt(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = delegate.getLong(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
        override fun contains(key: String?): Boolean = delegate.contains(key)
        override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit())
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor { real.putString(key, value); return this }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { real.putStringSet(key, values); return this }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { real.putInt(key, value); return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { real.putLong(key, value); return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { real.putFloat(key, value); return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { real.putBoolean(key, value); return this }
            override fun remove(key: String?): SharedPreferences.Editor { real.remove(key); return this }
            override fun clear(): SharedPreferences.Editor { real.clear(); return this }
            override fun commit(): Boolean = false
            override fun apply() = Unit
        }
    }
}
