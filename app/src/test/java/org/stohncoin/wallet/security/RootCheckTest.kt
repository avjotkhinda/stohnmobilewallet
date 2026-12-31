package org.stohncoin.wallet.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootCheckTest {
    @Test
    fun cleanDeviceIsNotBlocked() {
        assertFalse(
            "a stock build with no root indicators must be allowed to run",
            RootCheck.isRooted(
                RootEvidence(
                    suPaths = emptyList(),
                    magiskPaths = emptyList(),
                    rootPackages = emptyList(),
                    buildTags = "release-keys"
                )
            )
        )
    }

    @Test
    fun suBinaryBlocks() {
        assertTrue(
            "a superuser binary must block the app",
            RootCheck.isRooted(RootEvidence(suPaths = listOf("/system/bin/su")))
        )
    }

    @Test
    fun magiskPathsBlock() {
        assertTrue(
            "Magisk directories must block the app",
            RootCheck.isRooted(RootEvidence(magiskPaths = listOf("/data/adb/magisk")))
        )
    }

    @Test
    fun rootManagerPackageBlocks() {
        assertTrue(
            "an installed root manager must block the app",
            RootCheck.isRooted(RootEvidence(rootPackages = listOf("com.topjohnwu.magisk")))
        )
    }

    @Test
    fun testKeysBuildBlocks() {
        assertTrue(
            "a build signed with test keys must block the app",
            RootCheck.isRooted(RootEvidence(buildTags = "test-keys"))
        )
    }

    @Test
    fun missingBuildTagsDoesNotBlock() {
        assertFalse(
            "unknown build tags alone must not block the app",
            RootCheck.isRooted(RootEvidence(buildTags = null))
        )
    }

    @Test
    fun reasonsNameEveryMatchedRootCheck() {
        val reasons = RootCheck.rootReasons(
            RootEvidence(
                suPaths = listOf("/system/bin/su"),
                magiskPaths = listOf("/data/adb/magisk"),
                rootPackages = listOf("com.topjohnwu.magisk"),
                buildTags = "test-keys"
            )
        )
        assertEquals(
            listOf(
                "su binary found: /system/bin/su",
                "Magisk path found: /data/adb/magisk",
                "root manager package installed: com.topjohnwu.magisk",
                "build signed with test keys (Build.TAGS=test-keys)"
            ),
            reasons
        )
    }

    @Test
    fun cleanDeviceHasNoReasons() {
        assertTrue(RootCheck.rootReasons(RootEvidence(buildTags = "release-keys")).isEmpty())
    }

    @Test
    fun pollPackageCacheReusesAScanUntilItsTtlExpires() {
        val cache = RootPackageCache(ttlNanos = 30_000_000_000L)
        var scans = 0

        val first = cache.rootPackages(1_000L) {
            scans++
            emptyList()
        }
        assertTrue(first.isEmpty())
        assertEquals(1, scans)

        val cached = cache.rootPackages(1_000L + 29_999_999_999L) {
            scans++
            listOf("com.topjohnwu.magisk")
        }
        assertTrue("a package scan inside the TTL must be reused", cached.isEmpty())
        assertEquals(1, scans)

        val refreshed = cache.rootPackages(1_000L + 30_000_000_000L) {
            scans++
            listOf("com.topjohnwu.magisk")
        }
        assertEquals(listOf("com.topjohnwu.magisk"), refreshed)
        assertEquals(2, scans)
    }

    @Test
    fun pollPackageCacheRescansWhenTheClockGoesBackwards() {
        val cache = RootPackageCache(ttlNanos = 30_000_000_000L)
        var scans = 0
        cache.rootPackages(1_000_000L) { scans++; emptyList() }
        val refreshed = cache.rootPackages(500_000L) {
            scans++
            listOf("com.topjohnwu.magisk")
        }
        assertEquals(listOf("com.topjohnwu.magisk"), refreshed)
        assertEquals(2, scans)
    }

    @Test
    fun knownRootPathsAreCovered() {
        assertTrue(
            "the su path list must include the common system locations",
            RootCheck.SU_PATHS.containsAll(listOf("/system/bin/su", "/system/xbin/su", "/sbin/su"))
        )
    }
}
