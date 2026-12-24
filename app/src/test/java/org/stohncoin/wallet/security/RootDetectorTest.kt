package org.stohncoin.wallet.security

import android.content.Context
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPackageManager

@RunWith(RobolectricTestRunner::class)
class RootDetectorTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun nonRootedEnvironmentReportsNotRooted() {
        assertFalse("a clean Robolectric device must not be reported as rooted", RootDetector.isRooted(context))
    }

    @Test
    fun rootedByTestKeysTag() {
        assertTrue(RootDetector.isRootedForTest(context, tags = "dev-keys test-keys"))
        assertFalse(RootDetector.isRootedForTest(context, tags = "release-keys"))
    }

    @Test
    fun rootedBySuBinary() {
        assertTrue(RootDetector.isRootedForTest(context, fileExists = { path -> path == "/system/bin/su" }))
        assertFalse(RootDetector.isRootedForTest(context, fileExists = { false }))
    }

    @Test
    fun rootedByRootFile() {
        assertTrue(RootDetector.isRootedForTest(context, fileExists = { path -> path == "/sbin/.magisk" }))
        assertFalse(RootDetector.isRootedForTest(context, fileExists = { false }))
    }

    @Test
    fun rootedByRootPackage() {
        assertTrue(RootDetector.isRootedForTest(context, packageInstalled = { pkg -> pkg == "com.topjohnwu.magisk" }))
        assertFalse(RootDetector.isRootedForTest(context, packageInstalled = { false }))
    }

    @Test
    fun rootedByInstalledRootPackageViaPackageManager() {
        val shadow = shadowOf(context.packageManager) as ShadowPackageManager
        val info = PackageInfo().apply { packageName = "com.topjohnwu.magisk" }
        shadow.installPackage(info)
        try {
            assertTrue("a known root package reported as installed must be detected", RootDetector.isRooted(context))
        } finally {
            shadow.removePackage("com.topjohnwu.magisk")
        }
    }

    @Test
    fun helperMethodsBehaveAsExpected() {
        assertTrue(RootDetector.isTestKeys("dev-keys test-keys"))
        assertFalse(RootDetector.isTestKeys("release-keys"))
        assertFalse(RootDetector.isTestKeys(null))
        assertTrue(RootDetector.hasSuBinary { path -> path == "/system/bin/su" })
        assertFalse(RootDetector.hasSuBinary { false })
        assertTrue(RootDetector.hasRootFiles { path -> path == "/sbin/.magisk" })
        assertFalse(RootDetector.hasRootFiles { false })
        assertTrue(RootDetector.hasRootPackage { pkg -> pkg == "com.topjohnwu.magisk" })
        assertFalse(RootDetector.hasRootPackage { false })
        assertTrue(RootDetector.canExecuteSu { true })
        assertFalse(RootDetector.canExecuteSu { false })
    }
}
