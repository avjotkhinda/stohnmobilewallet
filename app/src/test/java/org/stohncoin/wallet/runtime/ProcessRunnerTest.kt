package org.stohncoin.wallet.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `a prohibited environment variable supplied by the caller is not passed to the child`() {
        val result = ProcessRunner.run(
            sh("echo \"LD_PRELOAD=\$LD_PRELOAD\"; echo \"SAFE_VAR=\$SAFE_VAR\""),
            environment = mapOf(
                "LD_PRELOAD" to "evil.so",
                "SAFE_VAR" to "ok"
            ),
            label = "probe"
        )

        assertEquals(0, result.exitCode)
        assertFalse("a prohibited variable reached the child", result.stdout.contains("evil.so"))
        assertTrue("a safe variable did not reach the child", result.stdout.contains("SAFE_VAR=ok"))
    }

    @Test
    fun `a tool that exits does not leave its readers behind`() {
        val result = ProcessRunner.run(sh("exit 7"), label = "probe")

        assertEquals(7, result.exitCode)
        assertEquals("", result.stdout)
    }

    private fun fakeTool(): File {
        val url = javaClass.getResource("/org/stohncoin/wallet/runtime/fake_descendant_tool.sh")
            ?: error("missing fake_descendant_tool.sh resource")
        val target = File.createTempFile("fake_descendant_tool", ".sh")
        target.deleteOnExit()
        url.openStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        target.setExecutable(true)
        return target
    }

    private fun alive(pid: Long): Boolean = File("/proc/$pid").exists()

    @Test
    fun `a timed out parent takes its descendant with it`() {
        val tool = fakeTool()
        val pidFile = File.createTempFile("descendant", ".pid")
        pidFile.deleteOnExit()

        var thrown = false
        try {
            ProcessRunner.run(listOf("/bin/sh", tool.absolutePath, pidFile.absolutePath), label = "probe", timeoutSeconds = 1)
        } catch (e: IllegalStateException) {
            thrown = true
            assertTrue("timeout must be reported", e.message?.contains("timed out") == true)
        }
        assertTrue("ProcessRunner must throw on timeout", thrown)

        val childPid = pidFile.readText().trim().toLong()
        // Give the OS a moment to reap the killed processes.
        var attempts = 0
        while (attempts < 20 && alive(childPid)) {
            Thread.sleep(50)
            attempts++
        }
        assertFalse("descendant $childPid survived the timeout", alive(childPid))
    }

    @Test
    fun `a cancelled run kills its descendant`() {
        val tool = fakeTool()
        val pidFile = File.createTempFile("descendant", ".pid")
        pidFile.deleteOnExit()

        val worker = Thread {
            try {
                ProcessRunner.run(listOf("/bin/sh", tool.absolutePath, pidFile.absolutePath), label = "probe", timeoutSeconds = 60)
            } catch (e: Throwable) {
                // expected: cancelled or interrupted
            }
        }
        worker.start()
        // Wait for the descendant to be spawned.
        var waited = 0
        while (waited < 50 && !pidFile.exists()) { Thread.sleep(20); waited++ }
        Thread.sleep(200)
        worker.interrupt()
        worker.join(5000)

        val childPid = pidFile.readText().trim().toLong()
        var attempts = 0
        while (attempts < 20 && alive(childPid)) {
            Thread.sleep(50)
            attempts++
        }
        assertFalse("descendant $childPid survived cancellation", alive(childPid))
    }

    @Test
    fun `a completed run leaves no descendant behind`() {
        val tool = fakeTool()
        val pidFile = File.createTempFile("descendant", ".pid")
        pidFile.deleteOnExit()
        // Make the descendant exit quickly by overriding the sleep with a short one: instead,
        // drive a tiny script that spawns a child that exits at once.
        val script = File.createTempFile("short_tool", ".sh")
        script.deleteOnExit()
        script.writeText("#!/bin/sh\nsleep 0 &\nchild=\$!\necho \$child > \"\$1\"\nwait \$child\n")
        script.setExecutable(true)

        val result = ProcessRunner.run(listOf("/bin/sh", script.absolutePath, pidFile.absolutePath), label = "probe", timeoutSeconds = 5)
        assertEquals(0, result.exitCode)

        val childPid = pidFile.readText().trim().toLong()
        var attempts = 0
        while (attempts < 20 && alive(childPid)) {
            Thread.sleep(50)
            attempts++
        }
        assertFalse("descendant $childPid survived a normal exit", alive(childPid))
    }
}
