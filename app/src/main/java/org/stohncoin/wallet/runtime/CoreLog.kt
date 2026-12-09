package org.stohncoin.wallet.runtime

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Bounded, rotating capture of Core's stdout/stderr. Core logs connection and DNS failures here,
 * which is the evidence needed when the node shows 0 peers.
 */
object CoreLog {
    const val FILE_NAME = "core_output.log"
    const val ROTATED_FILE_NAME = "core_output.log.1"
    const val MAX_BYTES = 256L * 1024L

    /** Marks where a run began in the shared log, so a failure can quote only that run. */
    private const val RUN_MARKER = "=== Stohn Core run started ==="

    private val lock = Any()

    /**
     * Marks the start of a Core run.
     *
     * Every run appends to one file, so a failed start that quoted the log's tail reported the
     * previous run's wallet loading instead of whatever stopped this one.
     */
    fun beginRun(context: Context) = append(context, RUN_MARKER)

    /**
     * The most recent [maxBytes] of Core's own output, including the rotated file.
     *
     * Core is the only process that knows why it did not open its RPC port, and it says so on
     * stdout/stderr rather than through RPC, so a failed start has to quote it: without this the
     * app could only report that the port never opened, never why.
     */
    fun tail(context: Context, maxBytes: Int = 4096): String {
        if (maxBytes <= 0) return ""
        return try {
            val dir = context.filesDir
            val fresh = readTail(File(dir, FILE_NAME), maxBytes.toLong())
            val older = if (fresh.size < maxBytes) {
                readTail(File(dir, ROTATED_FILE_NAME), (maxBytes - fresh.size).toLong())
            } else {
                ByteArray(0)
            }
            String(older + fresh, Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * The most recent [maxBytes] of the current run's output: what Core printed after the last
     * [beginRun] marker. A run that wrote more than [maxBytes] has already pushed its marker out of
     * the window, and then the whole tail belongs to this run, so it is returned as it is.
     */
    fun tailSinceRunStart(context: Context, maxBytes: Int = 4096): String {
        val tail = tail(context, maxBytes)
        val marker = tail.lastIndexOf(RUN_MARKER)
        if (marker < 0) return tail
        return tail.substring(marker + RUN_MARKER.length).trimStart('\r', '\n')
    }

    private fun readTail(file: File, maxBytes: Long): ByteArray {
        if (!file.isFile || maxBytes <= 0L) return ByteArray(0)
        val length = file.length()
        val start = (length - maxBytes).coerceAtLeast(0L)
        val size = (length - start).toInt()
        return RandomAccessFile(file, "r").use { reader ->
            reader.seek(start)
            ByteArray(size).also { reader.readFully(it) }
        }
    }

    fun append(context: Context, line: String) {
        try {
            val dir = context.filesDir
            val file = File(dir, FILE_NAME)
            synchronized(lock) {
                if (file.length() >= MAX_BYTES) {
                    val rotated = File(dir, ROTATED_FILE_NAME)
                    if (rotated.exists()) rotated.delete()
                    if (!file.renameTo(rotated)) file.writeText("")
                }
                file.appendText("${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())} $line\n")
            }
        } catch (_: Throwable) {
        }
    }
}
