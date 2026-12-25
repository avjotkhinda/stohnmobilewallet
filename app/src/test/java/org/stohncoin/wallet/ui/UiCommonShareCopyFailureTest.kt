package org.stohncoin.wallet.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.AndroidRuntimeException
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UiCommonShareCopyFailureTest {

    private fun throwingContext(): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        return object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.CLIPBOARD_SERVICE) error("clipboard unavailable")
                else super.getSystemService(name)
        }
    }

    @Test
    fun shareTextFileOnApplicationContextAbsorbsAndroidRuntimeException() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        var raw: Throwable? = null
        try {
            context.startActivity(Intent(Intent.ACTION_SEND))
        } catch (t: Throwable) {
            raw = t
        }
        assertTrue("expected AndroidRuntimeException but got $raw", raw is AndroidRuntimeException)

        // Must not propagate.
        shareTextFile(context, "diagnostics", "Share diagnostics")
    }

    @Test
    fun shareCrashLogOnApplicationContextAbsorbsAndroidRuntimeException() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Must not propagate even though the chooser cannot start on an application context.
        shareCrashLog(context, "Share crash log")
    }

    @Test
    fun copyWithFailingClipboardAbsorbsException() {
        val context = throwingContext()

        // Prove the raw clipboard lookup throws.
        var raw: Throwable? = null
        try {
            context.getSystemService(Context.CLIPBOARD_SERVICE)
        } catch (t: Throwable) {
            raw = t
        }
        assertTrue("expected IllegalStateException but got $raw", raw is IllegalStateException)

        // The wrapped call must not propagate it.
        copy(context, "stohn-address")
    }
}
