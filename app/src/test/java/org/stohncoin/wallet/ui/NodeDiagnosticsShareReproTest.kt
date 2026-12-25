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
        // On an application context, startActivity() throws this exact exception; the wrapper
        // must absorb it instead of letting it propagate.
        val absorbed = shareNodeDiagnostics(context, "Stohn Wallet node diagnostics")
        assertTrue(
            "expected AndroidRuntimeException but got $absorbed",
            absorbed is AndroidRuntimeException
        )
    }
}
