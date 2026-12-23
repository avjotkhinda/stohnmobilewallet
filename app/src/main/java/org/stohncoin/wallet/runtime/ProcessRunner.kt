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
                environment().putAll(environment)
            }
            .start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val stdoutDrain = Thread { drain(process.inputStream, stdout) }
        val stderrDrain = Thread { drain(process.errorStream, stderr) }
        stdoutDrain.start()
        stderrDrain.start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            // Terminate the whole process tree, not only the parent: a timed-out tool may have
            // spawned descendants that keep holding wallet files or pipes after the parent dies.
            // Android's java.lang.Process has no pid()/toHandle(), so read the pid by reflection and
            // terminate the descendant processes through the system. A failure here only means the
            // descendants are left to the OS; the parent is still destroyed below.
            val pid = runCatching {
                val field = process.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                (field.get(process) as? Number)?.toLong()
            }.getOrNull()
            if (pid != null) {
                runCatching {
                    // Kill the whole process group: the tool's descendants share the group when
                    // they do not call setpgid, and a negative pid targets that group.
                    Runtime.getRuntime().exec(arrayOf("kill", "-KILL", "-$pid"))
                }
                runCatching { Runtime.getRuntime().exec(arrayOf("kill", "-KILL", pid.toString())) }
            }
            process.destroyForcibly()
            stdoutDrain.join(2_000)
            stderrDrain.join(2_000)
            onTimeout()
            error("$label timed out")
        }
        stdoutDrain.join(2_000)
        stderrDrain.join(2_000)
        return RuntimeBackend.ToolResult(process.exitValue(), stdout.toString(), stderr.toString())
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
