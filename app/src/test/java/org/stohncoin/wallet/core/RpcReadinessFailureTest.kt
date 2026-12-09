package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.CoreLog

/**
 * The failure a user sees when Core never opens its RPC port. It has to say whether Core exited or
 * was still starting, and quote Core's own output: that line is the only explanation that exists.
 */
@RunWith(RobolectricTestRunner::class)
class RpcReadinessFailureTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        coreFile().delete()
        coreRotatedFile().delete()
    }

    @After
    fun tearDown() {
        coreFile().delete()
        coreRotatedFile().delete()
    }

    private fun coreFile() = File(context.filesDir, CoreLog.FILE_NAME)
    private fun coreRotatedFile() = File(context.filesDir, CoreLog.ROTATED_FILE_NAME)

    @Test
    fun messageSaysCoreExitedAndQuotesItsOutput() {
        val message = NodeController.rpcNotReadyMessage(
            alive = false,
            output = "Error: Cannot obtain a lock on data directory /home/stohn/.stohn\n"
        )

        assertTrue(message.startsWith("Stohn Core RPC did not become ready; Core exited"))
        assertTrue(message.contains("Cannot obtain a lock on data directory"))
    }

    @Test
    fun messageSaysCoreWasStillStartingWhenNoOutputWasWritten() {
        val message = NodeController.rpcNotReadyMessage(alive = true, output = "  \n")

        assertEquals("Stohn Core RPC did not become ready while Core was still starting", message)
        assertFalse(message.contains("Core reported"))
    }

    @Test
    fun tailReturnsTheNewestCoreOutputAcrossTheRotatedFile() {
        coreRotatedFile().writeText("old: first start\n")
        coreFile().writeText("new: second start\n")

        val tail = CoreLog.tail(context, 4096)

        assertTrue(tail.contains("old: first start"))
        assertTrue(tail.contains("new: second start"))
        assertTrue("newest output comes last", tail.indexOf("new: second start") > tail.indexOf("old: first start"))
    }

    @Test
    fun tailHonoursItsByteLimitAndKeepsTheEnd() {
        coreFile().writeText("a".repeat(100) + "the end\n")

        val tail = CoreLog.tail(context, 16)

        assertEquals(16, tail.length)
        assertTrue("the limit keeps the newest bytes", tail.endsWith("the end\n"))
    }

    @Test
    fun currentRunTailQuotesOnlyTheRunThatStartedLast() {
        coreFile().writeText("2026-12-06 20:48:37 [stohn-wallet] Wallet completed loading in 1553ms\n")
        CoreLog.beginRun(context)
        CoreLog.append(context, "Error: Config setting for -rpcbind only applied on test network when in [test] section.")

        val tail = CoreLog.tailSinceRunStart(context, 4096)

        assertFalse("an earlier run's wallet loading stays out", tail.contains("Wallet completed loading"))
        assertTrue(tail.contains("Config setting for -rpcbind"))
    }

    @Test
    fun currentRunTailIsEmptyWhenTheRunPrintedNothing() {
        CoreLog.beginRun(context)

        assertEquals("", CoreLog.tailSinceRunStart(context, 4096))
    }

    @Test
    fun currentRunTailKeepsTheNewestBytesWhenTheMarkerScrolledAway() {
        CoreLog.beginRun(context)
        CoreLog.append(context, "b".repeat(100) + "the end")

        val tail = CoreLog.tailSinceRunStart(context, 16)

        assertEquals(16, tail.length)
        assertTrue(tail.contains("the end"))
    }

    @Test
    fun tailIsEmptyWhenCoreNeverRan() {
        assertEquals("", CoreLog.tail(context, 4096))
    }
}
