package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SendSettingsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(SendSettings.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun rbfDefaultsToEnabled() {
        assertTrue("replaceable transactions default to on", SendSettings.isRbfEnabled(context))
    }

    @Test
    fun rbfCanBeTurnedOffAndOn() {
        SendSettings.setRbfEnabled(context, false)
        assertFalse(SendSettings.isRbfEnabled(context))

        SendSettings.setRbfEnabled(context, true)
        assertTrue(SendSettings.isRbfEnabled(context))
    }
}
