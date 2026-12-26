package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.CoreLog
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.StaleCore

/**
 * The one start failure the node can clear by itself: Core says another Core still holds the data
 * directory lock. The stale Core is stopped and the start repeated once; a lock that cannot be
 * cleared, and every other failure, are reported exactly as before.
 */
@RunWith(RobolectricTestRunner::class)
class NodeStartLockRecoveryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        coreFile().delete()
        coreRotatedFile().delete()
        // The controller is process-wide and keeps the application context it was built with, while
        // Robolectric hands each test method its own files directory. Rebuild it for this test so
        // the failure it reads is the one written here.
        NodeController::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    @After
    fun tearDown() {
        coreFile().delete()
        coreRotatedFile().delete()
    }

    private fun coreFile() = File(context.filesDir, CoreLog.FILE_NAME)
    private fun coreRotatedFile() = File(context.filesDir, CoreLog.ROTATED_FILE_NAME)

    /**
     * A Core whose RPC never answers before [readyFromStart], so a retried start can be made to
     * succeed where the first attempt failed.
     */
    private inner class FakeBackend(private val readyFromStart: Int = Int.MAX_VALUE) : RuntimeBackend {
        var starts = 0
            private set

        override val dataDir: File = File(context.filesDir, "fullmode/stohn-data")
        override val rpcPort: Int = 0

        override fun corePath(file: File): String = file.absolutePath

        override suspend fun start() {
            starts++
        }

        override suspend fun stop() = Unit

        override suspend fun status(): RuntimeBackend.NodeInfo =
            if (starts >= readyFromStart) RuntimeBackend.NodeInfo(blocks = 0, headers = 0, peers = 0, ibd = true)
            else error("Core RPC is not up")

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
    }

    private fun recordCoreOutput(vararg lines: String) {
        CoreLog.beginRun(context)
        lines.forEach { CoreLog.append(context, it) }
    }

    private fun controller() = NodeController.get(context)

    @Test
    fun aLockFailureStopsTheStaleCoreAndRetriesOnce() {
        recordCoreOutput(
            "Error: Cannot obtain a lock on data directory /home/stohn/.stohn. Stohn Core is probably already running."
        )
        val backend = FakeBackend(readyFromStart = 2)
        var stoppedStale = 0
        var passedDirectories: Set<String>? = null

        runBlocking {
            backend.start()
            controller().waitForRpcWithLockRecovery(backend) { directories ->
                stoppedStale++
                passedDirectories = directories
                StaleCore.Outcome(pids = listOf(41, 57))
            }
        }

        assertEquals("the start is repeated exactly once", 2, backend.starts)
        assertEquals("the stale Core is stopped once", 1, stoppedStale)
        assertEquals(
            "only this backend's data directory is accepted",
            setOf(backend.dataDir.absolutePath),
            passedDirectories
        )
        val diagnostics = File(context.filesDir, "node_diagnostics.log").readText()
        assertTrue(
            "the recovery says what it did: $diagnostics",
            diagnostics.contains("data directory lock recovery: SIGTERM to pids 41, 57; all exited, so the lock is free")
        )
    }

    @Test
    fun aLockThatCannotBeClearedIsReportedAsItWas() {
        recordCoreOutput(
            "Error: Cannot obtain a lock on data directory /home/stohn/.stohn. Stohn Core is probably already running."
        )
        val backend = FakeBackend(readyFromStart = 2)
        var stoppedStale = 0
        var message: String? = null

        runBlocking {
            backend.start()
            try {
                controller().waitForRpcWithLockRecovery(backend) {
                    stoppedStale++
                    StaleCore.Outcome(pids = listOf(41), survivors = listOf(41))
                }
            } catch (failure: IllegalStateException) {
                message = failure.message
            }
        }

        assertEquals("nothing was stopped, so the start is not repeated", 1, backend.starts)
        assertEquals(1, stoppedStale)
        assertTrue(
            "the lock Core reported is still the message",
            message.orEmpty().contains("Cannot obtain a lock on data directory")
        )
    }

    @Test
    fun theDiagnosticsNameWhatNeededSigkillAndWhatSurvived() {
        val message = NodeController.staleCoreRecoveryMessage(
            StaleCore.Outcome(pids = listOf(41, 57), forced = listOf(41), survivors = listOf(41))
        )

        assertTrue(message, message.contains("SIGTERM to pids 41, 57"))
        assertTrue(message, message.contains("SIGKILL to pids 41"))
        assertTrue(message, message.contains("still alive: 41"))
    }

    @Test
    fun theDiagnosticsSayWhenNoStaleCoreWasFound() {
        val message = NodeController.staleCoreRecoveryMessage(StaleCore.Outcome())

        assertTrue(message, message.contains("no stale Core process was found"))
    }

    @Test
    fun anyOtherStartFailureIsNotRetried() {
        recordCoreOutput("Error: Config setting for -rpcbind only applied on test network when in [test] section.")
        val backend = FakeBackend(readyFromStart = 2)
        var stoppedStale = 0
        var failed = false

        runBlocking {
            backend.start()
            try {
                controller().waitForRpcWithLockRecovery(backend) {
                    stoppedStale++
                    StaleCore.Outcome(pids = listOf(41))
                }
            } catch (_: IllegalStateException) {
                failed = true
            }
        }

        assertTrue(failed)
        assertEquals(1, backend.starts)
        assertEquals("no Core is stopped for a failure that is not a lock", 0, stoppedStale)
    }
}
