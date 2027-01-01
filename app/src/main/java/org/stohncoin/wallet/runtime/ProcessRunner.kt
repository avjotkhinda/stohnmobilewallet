package org.stohncoin.wallet.runtime

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs a short-lived Core tool as a child process: drain both pipes so a full buffer can never
 * stall it, kill it on timeout, and hand the result back as plain text.
 *
 * Shared by both backends so the wallet tool gets one timeout policy and one output-capture path
 * instead of two copies that can drift.
 */
internal object ProcessRunner {
    private const val DEFAULT_TIMEOUT_SECONDS = 120L

    /**
     * Most text kept from one stream. A wallet-tool report is a few kilobytes; a runaway or
     * hostile tool can print without end, and the capture must not grow the heap with it. Both
     * pipes are still read to the end, because an unread pipe would block the child.
     */
    private const val MAX_CAPTURED_BYTES = 1024 * 1024

    /**
     * Environment variables that must not be inherited by a child process: they can redirect
     * dynamic linking or preload code into a process launched by the app.
     */
    private val DANGEROUS_ENV_KEYS = setOf(
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "LD_AUDIT",
        "LD_DEBUG",
        "LD_DEBUG_OUTPUT",
        "LD_PROFILE",
        "LD_PROFILE_OUTPUT",
        "LD_SHOW_AUXV",
        "DYLD_INSERT_LIBRARIES",
        "DYLD_LIBRARY_PATH",
        "DYLD_FRAMEWORK_PATH"
    )

    fun run(
        command: List<String>,
        directory: File? = null,
        environment: Map<String, String> = emptyMap(),
        label: String = "Core tool",
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        onTimeout: () -> Unit = {}
    ): RuntimeBackend.ToolResult {
        val process = ProcessBuilder(command)
            .apply {
                if (directory != null) directory(directory)
                // Apply caller overrides first, then strip the prohibited keys again so a caller
                // cannot reintroduce a linker/library override the denylist exists to block.
                environment().putAll(environment)
                DANGEROUS_ENV_KEYS.forEach { environment().remove(it) }
            }
            .start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val stdoutDrain = Thread { drain(process.inputStream, stdout) }
        val stderrDrain = Thread { drain(process.errorStream, stderr) }
        stdoutDrain.start()
        stderrDrain.start()
        val deadlineNanos = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        var timedOut = false
        var cancelled = false
        try {
            while (true) {
                if (process.waitFor(100, TimeUnit.MILLISECONDS)) break
                if (Thread.currentThread().isInterrupted) { cancelled = true; break }
                if (System.nanoTime() >= deadlineNanos) { timedOut = true; break }
            }
        } catch (e: InterruptedException) {
            cancelled = true
            Thread.currentThread().interrupt()
        }
        if (timedOut || cancelled) {
            // Terminate the whole process tree, not only the parent: a timed-out or cancelled tool
            // may have spawned descendants that keep holding wallet files or pipes after the
            // parent dies.
            val pid = pidOf(process)
            if (pid != null) {
                runCatching { killTree(pid) }
                runCatching {
                    Runtime.getRuntime().exec(arrayOf("kill", "-KILL", "-$pid"))
                }
                runCatching { Runtime.getRuntime().exec(arrayOf("kill", "-KILL", pid.toString())) }
            }
            process.destroyForcibly()
            stdoutDrain.join(2_000)
            stderrDrain.join(2_000)
            if (cancelled) {
                error("$label cancelled")
            }
            onTimeout()
            error("$label timed out")
        }
        stdoutDrain.join(2_000)
        stderrDrain.join(2_000)
        return RuntimeBackend.ToolResult(process.exitValue(), stdout.toString(), stderr.toString())
    }

    /**
     * The OS pid of [process], via the public API when it is available and reflection otherwise.
     * Returns null when neither works, in which case the caller falls back to destroying only the
     * parent process.
     */
    private fun pidOf(process: Process): Long? {
        // Prefer the public Java 9 API, resolved reflectively so the build does not depend on
        // the compile-time stub exposing it. Fall back to the private field for runtimes that
        // lack the method.
        runCatching {
            val method = process.javaClass.getMethod("pid")
            (method.invoke(process) as? Number)?.toLong()
        }.getOrNull()?.let { return it }
        return runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(process) as? Number)?.toLong()
        }.getOrNull()
    }

    /**
     * Sends SIGKILL to [root] and every process whose parent chain reaches it, discovered by
     * walking /proc. Best-effort: missing /proc entries or read failures are ignored, so a process
     * that exits between the listing and the kill does not abort the cleanup.
     */
    private fun killTree(root: Long) {
        val targets = mutableListOf<Long>()
        val visited = mutableSetOf<Long>()

        fun collect(parent: Long) {
            if (!visited.add(parent)) return
            targets += parent
            val entries = File("/proc").listFiles() ?: return
            for (entry in entries) {
                val pid = entry.name.toLongOrNull() ?: continue
                if (pid in visited) continue
                val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
                val afterComm = stat.substringAfterLast(')')
                val fields = afterComm.trim().split(Regex("\\s+"))
                val ppid = fields.getOrNull(1)?.toLongOrNull() ?: continue
                if (ppid == parent) collect(pid)
            }
        }

        collect(root)
        for (pid in targets) {
            runCatching {
                Runtime.getRuntime().exec(arrayOf("kill", "-KILL", pid.toString())).waitFor()
            }
        }
    }

    /**
     * Copies [input] into [sink] until [MAX_CAPTURED_BYTES], then keeps reading and discarding.
     * The read continues so the child never blocks on a full pipe, and the marker makes a short
     * report visibly short instead of looking complete.
     */
    private fun drain(input: java.io.InputStream, sink: StringBuilder) {
        var total = 0
        var truncated = false
        input.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (total >= MAX_CAPTURED_BYTES) {
                    truncated = true
                    continue
                }
                val room = MAX_CAPTURED_BYTES - total
                val kept = if (line.length <= room) line else line.substring(0, room)
                sink.append(kept).append('\n')
                total += kept.length + 1
                if (kept.length < line.length) truncated = true
            }
        }
        if (truncated) sink.append("[output truncated at $MAX_CAPTURED_BYTES bytes]\n")
    }
}
