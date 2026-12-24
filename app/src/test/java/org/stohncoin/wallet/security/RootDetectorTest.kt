package org.stohncoin.wallet.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RootDetectorTest {

    @Test
    fun nonRootedEnvironmentReportsNotRooted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse("a clean Robolectric device must not be reported as rooted", RootDetector.isRooted(context))
    }

    @Test
    fun testKeysTagIsRooted() {
        assertTrue(RootDetector.isTestKeys("dev-keys test-keys"))
        assertFalse(RootDetector.isTestKeys("release-keys"))
        assertFalse(RootDetector.isTestKeys(null))
    }

    @Test
    fun suBinaryPresenceIsRooted() {
        assertTrue(RootDetector.hasSuBinary { path -> path == "/system/bin/su" })
        assertFalse(RootDetector.hasSuBinary { false })
    }

    @Test
    fun rootFilesPresenceIsRooted() {
        assertTrue(RootDetector.hasRootFiles { path -> path == "/sbin/.magisk" })
        assertFalse(RootDetector.hasRootFiles { false })
    }

    @Test
    fun rootPackagePresenceIsRooted() {
        assertTrue(RootDetector.hasRootPackage { pkg -> pkg == "com.topjohnwu.magisk" })
        assertFalse(RootDetector.hasRootPackage { false })
    }

    @Test
    fun suExecutionPresenceIsRooted() {
        assertTrue(RootDetector.canExecuteSu { true })
        assertFalse(RootDetector.canExecuteSu { false })
    }
}
