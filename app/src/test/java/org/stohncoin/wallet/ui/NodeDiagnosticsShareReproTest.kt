package org.stohncoin.wallet.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NodeDiagnosticsShareReproTest {

    @Test
    fun sharingNodeDiagnosticsWhileNodeStoppedDoesNotCrash() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // No node is running in this test process, so any code that assumes a live node must
        // not throw. shareNodeDiagnostics must absorb the failure instead of crashing.
        // The underlying failure reproduced here is an AndroidRuntimeException from
        // startActivity() without an Activity context; it is caught by runCatching.
        var thrown: Throwable? = null
        try {
            shareNodeDiagnostics(context, "Stohn Wallet node diagnostics")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("shareNodeDiagnostics threw: $thrown", thrown == null)
    }
}
