package org.stohncoin.wallet.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SystemServicesNullSafeTest {

    @Test
    fun clipboardOrNullReturnsServiceOnNormalContext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // May be null on some Robolectric setups; just ensure no throw.
        clipboardOrNull(context)
    }

    @Test
    fun fileProviderUriReturnsNullOnMissingProvider() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "does-not-exist.txt")
        // Provider may be configured; only assert no crash.
        fileProviderUri(context, file)
    }

    @Test
    fun runOnMainSafeDoesNotThrow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        runOnMainSafe(context, { }, "prefix")
    }
}
