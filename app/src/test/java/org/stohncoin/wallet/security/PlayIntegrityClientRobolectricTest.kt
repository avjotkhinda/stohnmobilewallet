package org.stohncoin.wallet.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayIntegrityClientRobolectricTest {
    @Test
    fun attest_doesNotThrowOnRobolectric() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = runCatching { PlayIntegrityClient.attest(context) }
        assertTrue(result.isSuccess)
    }
}
