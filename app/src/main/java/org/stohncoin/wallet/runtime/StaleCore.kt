package org.stohncoin.wallet.runtime

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Finds and stops a Core left running by an earlier run.
 *
 * A cancelled start can orphan Core: PRoot traces it as a child, so tearing the launcher down does
 * not take Core with it. The orphan keeps the data directory lock, and every later start then dies
 * with "Cannot obtain a lock on data directory /home/stohn/.stohn. Stohn Core is probably already
 * running." The [Process] that launched it is gone by then, so /proc is the only place it is
 * visible.
 *
 * The matching rule is pure Kotlin over what /proc reports, which keeps it unit-testable on the
 * JVM; only the signals need Android.
 */
object StaleCore {
    /** One live process, as its /proc entry describes it. */
    data class ProcessEntry(val pid: Int, val commandLine: List<String>)

    /** The names Core runs under: a plain binary on the glibc build, a packaged library natively. */
    private val CORE_BINARIES = setOf("stohncoind", "libstohncoind.so")

    private const val POLL_MILLIS = 100L
    private const val GRACEFUL_WAIT_MILLIS = 5_000L
    private const val KILL_WAIT_MILLIS = 2_000L

    /**
     * True when [entry] is a Core this app launched for one of [dataDirectories].
     *
     * Naming Core's binary is not enough: another instance with some other data directory must be
     * left alone, so the `-datadir=` argument has to be one of the spellings this app's runtime
     * starts Core with — the real path natively, the chroot path under PRoot. Core's wallet tool is
     * deliberately a different binary: it is never handed the live data directory, so it must never
     * be stopped here.
     */
    fun isOurCore(entry: ProcessEntry, ownPid: Int, dataDirectories: Set<String>): Boolean {
        if (entry.pid == ownPid) return false
        if (entry.commandLine.none { File(it).name in CORE_BINARIES }) return false
        return entry.commandLine.any { token ->
            token.startsWith("-datadir=") && normalized(token.removePrefix("-datadir=")) in dataDirectories
        }
    }

    /** A directory as Core spells it, minus the trailing separator it may be started with. */
    private fun normalized(path: String): String = path.trimEnd('/').ifEmpty { "/" }

    /** Every process /proc will show this app; a pid whose command line cannot be read is skipped. */
    fun readProcesses(): List<ProcessEntry> = File("/proc").listFiles().orEmpty().mapNotNull { dir ->
        val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
        val commandLine = try {
            File(dir, "cmdline").readBytes().toString(Charsets.UTF_8)
                .split('\u0000')
                .filter { it.isNotEmpty() }
        } catch (_: Throwable) {
            return@mapNotNull null
        }
        ProcessEntry(pid, commandLine)
    }

    /**
     * What one recovery attempt did, so the node diagnostics can say it when the path fires.
     *
     * [survivors] is the part that decides the retry: a Core still alive still holds the lock.
     */
    data class Outcome(
        /** The stale Core processes found and signalled, in /proc order. */
        val pids: List<Int> = emptyList(),
        /** The ones that outlived SIGTERM and were sent SIGKILL. */
        val forced: List<Int> = emptyList(),
        /** The ones still alive when the attempt ended. */
        val survivors: List<Int> = emptyList()
    ) {
        val found: Boolean get() = pids.isNotEmpty()

        /** True only when a stale Core was found and none of it is left. */
        val exited: Boolean get() = found && survivors.isEmpty()
    }

    /**
     * Stops the Cores [isOurCore] accepts, asking first and killing only what will not leave.
     *
     * The outcome names every pid it signalled and what became of them, because a live Core keeps
     * the lock: the caller may retry the start only when no survivor is left. Nothing found leaves
     * [Outcome.pids] empty, so a lock held by something else is reported as it was instead of
     * being retried against.
     */
    suspend fun stopStaleCores(dataDirectories: Set<String>): Outcome = withContext(Dispatchers.IO) {
        val accepted = dataDirectories.map(::normalized).toSet()
        val ownPid = android.os.Process.myPid()
        val stale = readProcesses().filter { isOurCore(it, ownPid, accepted) }.map { it.pid }
        if (stale.isEmpty()) return@withContext Outcome()
        signal(stale, android.system.OsConstants.SIGTERM)
        val afterTerm = survivors(stale, GRACEFUL_WAIT_MILLIS)
        if (afterTerm.isEmpty()) return@withContext Outcome(pids = stale)
        signal(afterTerm, android.system.OsConstants.SIGKILL)
        Outcome(pids = stale, forced = afterTerm, survivors = survivors(afterTerm, KILL_WAIT_MILLIS))
    }

    private fun signal(pids: List<Int>, signal: Int) {
        pids.forEach { pid -> runCatching { android.system.Os.kill(pid, signal) } }
    }

    /** The pids that still have a /proc entry after [waitMillis]; empty means they all exited. */
    private suspend fun survivors(pids: List<Int>, waitMillis: Long): List<Int> {
        val deadline = System.currentTimeMillis() + waitMillis
        while (true) {
            val alive = pids.filter { File("/proc/$it").exists() }
            if (alive.isEmpty() || System.currentTimeMillis() >= deadline) return alive
            delay(POLL_MILLIS)
        }
    }
}
