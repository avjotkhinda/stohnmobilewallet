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
    fun theLauncherIsNotCoreItselfEvenThoughTheRuleAcceptsIt() {
        // The stop that has no RPC to ask must signal Core without touching the launcher, so the two
        // have to be told apart: argv[0] is the only difference /proc shows.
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
        val core = entry(pid = 104, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn")

        assertTrue(StaleCore.isOurCore(launcher, ownPid, embeddedDirectories))
        assertFalse(StaleCore.isCoreProcess(launcher, ownPid, embeddedDirectories))
        assertTrue(StaleCore.isCoreProcess(core, ownPid, embeddedDirectories))
    }

    @Test
    fun aNativeCoreIsCoreItselfButAnotherAppsIsNot() {
        val core = entry(
            pid = 105,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libstohncoind.so",
            "-datadir=$appNativeDataDir"
        )
        val other = entry(
            pid = 106,
            "/data/app/~~other/org.other.wallet-hash/lib/arm64/libstohncoind.so",
            "-datadir=/data/user/0/org.other.wallet/files/stohn-data"
        )

        assertTrue(StaleCore.isCoreProcess(core, ownPid, nativeDirectories))
        assertFalse(StaleCore.isCoreProcess(other, ownPid, nativeDirectories))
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

    @Test
    fun theDryRunSaysWhichRuleClaimedEachCandidate() {
        // The PRoot launcher and the Core it traces both name the binary, which is the case the
        // dry run exists to prove on a device: the lock recovery would stop both, but a stop that
        // has no RPC to ask signals only the Core and leaves the launcher to exit on its own. The
        // report has to say which of the two each pid is, or one look at it cannot settle that.
        val launcher = entry(
            pid = 301,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libproot.so",
            "-r", "/data/user/0/org.stohncoin.wallet/files/fullmode/runtime/rootfs",
            "-b", "$appNativeDataDir:/home/stohn/.stohn",
            "/opt/stohn/bin/stohncoind",
            "-conf=/home/stohn/.stohn/stohn.conf",
            "-datadir=/home/stohn/.stohn",
            "-rpcport=39461"
        )
        val core = entry(pid = 302, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn")

        val report = StaleCore.report(
            StaleCore.candidates(embeddedDirectories, ownPid, listOf(launcher, core)),
            embeddedDirectories
        )

        assertTrue(report.startsWith("stale Core dry run: nothing is signalled"))
        assertTrue("pid 301 launcher only (argv[0] libproot.so)" in report)
        assertTrue("pid 302 Core (argv[0] stohncoind)" in report)
        assertTrue("signal pass would stop 1 as Core, 1 launcher only, 0 no match" in report)
        // A Core of its own was found, so the report has no reason to warn.
        assertFalse("Nothing would be signalled as Core" in report)
    }

    @Test
    fun aListingOfLaunchersOnlySaysTheSignalPassWouldStopNothing() {
        // What a wrong argv[0] answer looks like on a device: every candidate is a launcher, so the
        // signal pass would stop nothing and destroy the launcher first — the orphaning the narrower
        // rule exists to avoid. One run has to be enough to notice that, so the report says it.
        val launcher = entry(
            pid = 305,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libproot.so",
            "-r", "/data/user/0/org.stohncoin.wallet/files/fullmode/runtime/rootfs",
            "-b", "$appNativeDataDir:/home/stohn/.stohn",
            "/opt/stohn/bin/stohncoind",
            "-datadir=/home/stohn/.stohn"
        )

        val report = StaleCore.report(
            StaleCore.candidates(embeddedDirectories, ownPid, listOf(launcher)),
            embeddedDirectories
        )

        assertTrue("pid 305 launcher only (argv[0] libproot.so)" in report)
        assertTrue("signal pass would stop 0 as Core, 1 launcher only, 0 no match" in report)
        assertTrue("Nothing would be signalled as Core" in report)
        assertTrue("the launcher would be destroyed first" in report)
    }

    @Test
    fun aProcessThatOnlyLooksLikeOursIsListedAsNoMatch() {
        val other = entry(pid = 303, "/opt/stohn/bin/stohncoind", "-datadir=/home/other/.stohn")

        val report = StaleCore.report(
            StaleCore.candidates(embeddedDirectories, ownPid, listOf(other)),
            embeddedDirectories
        )

        // Listed, because a rule that finds nothing has to be told apart from one that is blind.
        assertTrue("pid 303 no match" in report)
        assertTrue("signal pass would stop 0 as Core" in report)
    }

    @Test
    fun theDryRunNeverListsThisAppsOwnProcess() {
        val self = entry(ownPid, "/system/bin/app_process", "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn")

        assertTrue(StaleCore.candidates(embeddedDirectories, ownPid, listOf(self)).isEmpty())
    }

    @Test
    fun anEmptyProcListingSaysSo() {
        val report = StaleCore.report(
            StaleCore.candidates(embeddedDirectories, ownPid, emptyList()),
            embeddedDirectories
        )

        assertTrue("Candidates: 0; signal pass would stop 0 as Core, 0 launcher only, 0 no match" in report)
        assertTrue("No process /proc shows mentions Core's binary" in report)
    }

    @Test
    fun aGracefulCrashStopSignalsCoreOnlyAndNeverTheLauncher() {
        val launcher = entry(
            pid = 401,
            "/data/app/~~hash/org.stohncoin.wallet-hash/lib/arm64/libproot.so",
            "-r", "/data/user/0/org.stohncoin.wallet/files/fullmode/runtime/rootfs",
            "-b", "$appNativeDataDir:/home/stohn/.stohn",
            "/opt/stohn/bin/stohncoind",
            "-datadir=/home/stohn/.stohn"
        )
        val core = entry(pid = 402, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn")
        val other = entry(pid = 403, "/opt/stohn/bin/stohncoind", "-datadir=/home/other/.stohn")

        val pids = StaleCore.corePidsToStop(
            embeddedDirectories,
            ownPid,
            listOf(launcher, core, other)
        )

        assertTrue("only the Core process is signalled", pids == listOf(402))
    }

    @Test
    fun aLongCommandLineIsCutRatherThanFloodingTheLog() {
        val long = entry(pid = 304, "/opt/stohn/bin/stohncoind", "-datadir=/home/stohn/.stohn", "-extra=" + "a".repeat(900))

        val report = StaleCore.report(
            StaleCore.candidates(embeddedDirectories, ownPid, listOf(long)),
            embeddedDirectories
        )
        val line = report.lines().first { it.contains("pid 304") }

        assertTrue(line.length < 500)
        assertTrue(line.endsWith("…"))
    }
}
