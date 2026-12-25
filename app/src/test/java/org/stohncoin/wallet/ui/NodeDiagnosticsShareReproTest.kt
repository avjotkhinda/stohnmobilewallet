package org.stohncoin.wallet.ui

import android.content.Context
import android.util.AndroidRuntimeException
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NodeDiagnosticsShareReproTest {

    @Test
    fun sharingNodeDiagnosticsWhileNodeStoppedAbsorbsAndroidRuntimeException() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // The unguarded path throws this exact exception on an application context, which is
        // the failure the runCatching wrapper in shareTextFile absorbs.
        var raw: Throwable? = null
        try {
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_SEND))
        } catch (t: Throwable) {
            raw = t
        }
        assertTrue("expected AndroidRuntimeException but got $raw", raw is AndroidRuntimeException)

        // The wrapped call must not propagate it.
        shareNodeDiagnostics(context, "Stohn Wallet node diagnostics")
    }
}
