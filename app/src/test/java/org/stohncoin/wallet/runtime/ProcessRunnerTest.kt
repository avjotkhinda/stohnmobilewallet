package org.stohncoin.wallet.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The child-process capture in [ProcessRunner]. A wallet-tool report is small, but the tool is
 * still an executable the app did not write: it can print without end, and the capture used to
 * grow two `StringBuilder`s with everything it printed.
 */
class ProcessRunnerTest {
    private fun sh(script: String): List<String> = listOf("/bin/sh", "-c", script)

    @Test
    fun `a short report is captured exactly`() {
        val result = ProcessRunner.run(sh("echo hello; echo oops >&2"), label = "probe")

        assertEquals(0, result.exitCode)
        assertEquals("hello\n", result.stdout)
        assertEquals("oops\n", result.stderr)
    }

    @Test
    fun `a flooding tool is drained but captured only up to the cap`() {
        // Three megabytes on stdout: past the cap, and far more than the heap should hold.
        val result = ProcessRunner.run(
            sh("head -c 3000000 /dev/zero | tr '\\0' 'a'"),
            label = "flood"
        )

        assertEquals(0, result.exitCode)
        assertTrue(
            "the capture did not say it was truncated",
            result.stdout.contains("[output truncated at")
        )
        assertTrue(
            "the capture kept ${result.stdout.length} chars",
            result.stdout.length < 1024 * 1024 + 100
        )
    }

    @Test
    fun `a tool that exits does not leave its readers behind`() {
        val result = ProcessRunner.run(sh("exit 7"), label = "probe")

        assertEquals(7, result.exitCode)
        assertEquals("", result.stdout)
    }
}
