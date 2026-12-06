package org.stohncoin.wallet.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that tells a Core this app left behind apart from everything else in /proc. Stopping the
 * wrong process would either break something else or leave the lock in place, so the rule requires
 * Core to have been given this app's data directory, in the spelling the running runtime uses.
 */
class StaleCoreTest {
    private val ownPid = 4242
    private val appNativeDataDir = "/data/user/0/org.stohncoin.wallet/files/fullmode/stohn-data"
    private val nativeDirectories = setOf(appNativeDataDir)
    private val embeddedDirectories = setOf("/home/stohn/.stohn")

    private fun entry(pid: Int = 100, vararg commandLine: String) =
        StaleCore.ProcessEntry(pid, commandLine.toList())

    @Test
    fun aGlibcCoreRunningInTheChrootIsOurs() {
        val core = entry(
            pid = 100,
            "/opt/stohn/bin/stohncoind",
            "-conf=/home/stohn/.stohn/stohn.conf",
            "-datadir=/home/stohn/.stohn",
            "-rpcport=39461"
        )

        assertTrue(StaleCore.isOurCore(core, ownPid, embeddedDirectories))
    }

    @Test
    fun theProotLauncherThatNamesCoreIsOursToo() {
        val launcher = entry(
            pid = 101,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libproot.so",
            "-r",
            "/data/user/0/org.stohncoin.wallet/files/fullmode/runtime/rootfs",
            "-b",
            "$appNativeDataDir:/home/stohn/.stohn",
            "/opt/stohn/bin/stohncoind",
            "-datadir=/home/stohn/.stohn"
        )

        assertTrue(StaleCore.isOurCore(launcher, ownPid, embeddedDirectories))
    }

    @Test
    fun aNativeCoreIsOurs() {
        val core = entry(
            pid = 102,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libstohncoind.so",
            "-conf=$appNativeDataDir/stohn.conf",
            "-datadir=$appNativeDataDir"
        )

        assertTrue(StaleCore.isOurCore(core, ownPid, nativeDirectories))
    }

    @Test
    fun aCoreForAnotherDataDirectoryIsNeverStopped() {
        val otherNative = entry(
            pid = 106,
            "/opt/stohn/bin/stohncoind",
            "-datadir=/data/user/0/org.other.wallet/files/fullmode/stohn-data"
        )
        val otherChroot = entry(pid = 107, "/opt/stohn/bin/stohncoind", "-datadir=/home/other/.stohn")

        assertFalse(StaleCore.isOurCore(otherNative, ownPid, nativeDirectories))
        assertFalse(StaleCore.isOurCore(otherChroot, ownPid, embeddedDirectories))
    }

    @Test
    fun aCoreOnThisDevicesRealPathIsNotTheChrootCore() {
        // Same binary, but not a launch this app made: the glibc runtime only ever passes the chroot
        // path, so a Core naming the real path belongs to something else and keeps running.
        val core = entry(pid = 108, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn")

        assertFalse(StaleCore.isOurCore(core, ownPid, nativeDirectories))
    }

    @Test
    fun aDataDirectoryWithATrailingSeparatorStillMatches() {
        val core = entry(pid = 109, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn/")
        val native = entry(pid = 110, "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libstohncoind.so", "-datadir=$appNativeDataDir/")

        assertTrue(StaleCore.isOurCore(core, ownPid, embeddedDirectories))
        assertTrue(StaleCore.isOurCore(native, ownPid, nativeDirectories))
    }

    @Test
    fun theWalletToolIsNeverStopped() {
        val tool = entry(
            pid = 111,
            "/opt/stohn/bin/stohncoin-wallet",
            "-datadir=/workspace",
            "info"
        )

        assertFalse(StaleCore.isOurCore(tool, ownPid, embeddedDirectories))
    }

    @Test
    fun thisAppsOwnProcessIsNeverStopped() {
        val self = entry(
            pid = ownPid,
            "/system/bin/app_process",
            "/opt/stohn/bin/stohncoind",
            "-datadir=/home/stohn/.stohn"
        )

        assertFalse(StaleCore.isOurCore(self, ownPid, embeddedDirectories))
    }

    @Test
    fun aCoreInvocationWithoutTheDataDirectoryIsLeftAlone() {
        assertFalse(StaleCore.isOurCore(entry(pid = 112, "/opt/stohn/bin/stohncoind", "--version"), ownPid, embeddedDirectories))
        assertFalse(StaleCore.isOurCore(entry(pid = 113), ownPid, embeddedDirectories))
    }
}
