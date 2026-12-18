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

    /** Part of Core's command line on both runtimes; `libstohncoind.so` contains it too. */
    private const val CORE_NAME = "stohncoind"

    /** How many candidate processes a dry run describes before it stops listing them. */
    private const val MAX_REPORTED_CANDIDATES = 12

    /** How much of one command line a dry run keeps, so one long argv cannot flood the log. */
    private const val MAX_ARGV_CHARS = 400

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

    /**
     * True when [entry] is Core itself, not something whose command line merely names it.
     *
     * Under PRoot the launcher's own command line carries Core's path as an argument, so
     * [isOurCore] deliberately accepts it as well — a launcher outliving the app is exactly what
     * keeps tracing Core. A stop that means "stop Core, keep its launcher running" has to tell the
     * two apart, and argv[0] is the only difference /proc shows: the launcher's own executable is
     * proot, Core's is Core.
     */
    fun isCoreProcess(entry: ProcessEntry, ownPid: Int, dataDirectories: Set<String>): Boolean =
        isOurCore(entry, ownPid, dataDirectories) && executableName(entry.commandLine) in CORE_BINARIES

    /**
     * The executable name /proc shows as argv[0]; empty when the entry has no readable one.
     *
     * This is the whole of the difference [isCoreProcess] reads, so it is one helper rather than a
     * predicate inlined at each site: a dry run has to report the same thing the rule decided on.
     */
    private fun executableName(commandLine: List<String>): String =
        commandLine.firstOrNull()?.let { File(it).name }.orEmpty()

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

    /** What a dry run expects a stop to do with one candidate, worded as the report prints it. */
    enum class Verdict(val label: String) {
        /** Core itself: the signal pass signals this pid. */
        CORE("Core"),

        /** Accepted by [isOurCore] but not by [isCoreProcess]: the launcher, which only the wait-and-destroy path stops. */
        LAUNCHER("launcher only"),

        /** Only resembles a Core of ours, so neither path matches it. */
        NO_MATCH("no match")
    }

    /** One process a dry run saw, and what a stop would do with it. */
    data class Candidate(val pid: Int, val commandLine: List<String>, val verdict: Verdict)

    /**
     * The processes that could matter to a recovery: matched by [isOurCore], or only close to it.
     *
     * A near miss is listed too, because that is what a wrong answer to "does the rule work on this
     * device" looks like. Only processes whose command line mentions Core's binary or one of this
     * app's data directories are considered, so an unrelated process is never numbered here.
     */
    fun candidates(
        dataDirectories: Set<String>,
        ownPid: Int,
        processes: List<ProcessEntry> = readProcesses()
    ): List<Candidate> {
        val accepted = dataDirectories.map(::normalized).toSet()
        return processes.mapNotNull { entry ->
            if (entry.pid == ownPid) return@mapNotNull null
            val mentionsCore = entry.commandLine.any { it.contains(CORE_NAME) }
            val mentionsDirectory = entry.commandLine.any { token -> accepted.any { token.contains(it) } }
            if (!mentionsCore && !mentionsDirectory) return@mapNotNull null
            val verdict = when {
                isCoreProcess(entry, ownPid, accepted) -> Verdict.CORE
                isOurCore(entry, ownPid, accepted) -> Verdict.LAUNCHER
                else -> Verdict.NO_MATCH
            }
            Candidate(entry.pid, entry.commandLine, verdict)
        }
    }

    /**
     * What a recovery would do, written for the node diagnostics, with nothing signalled.
     *
     * The match rule reads Core's command line, and under PRoot the launcher's own command line
     * names the binary as well, so the only proof that the rule recognises a real orphan is to read
     * /proc back from the device. This lists every candidate with its pids and argv and says what a
     * stop would do with it — signalled as Core, left to the launcher's own wait-and-destroy path, or
     * matched by neither — and never sends a signal, so it is safe to log before the recovery acts
     * and safe to read afterwards.
     *
     * The distinction between the first two is the stop's weakest assumption: only argv[0] naming
     * Core's binary separates a Core from the PRoot launcher tracing it, and only a device's /proc
     * shows what argv[0] really is under PRoot. So the report says, per candidate, which of the two
     * rules claimed it and what argv[0] it read, and one line at the end says whether the signal pass
     * would find a Core at all: a listing of launchers only is the case where the stop would signal
     * nothing and destroy the launcher first, which is the orphaning the narrowing exists to avoid.
     */
    fun dryRun(
        dataDirectories: Set<String>,
        ownPid: Int = android.os.Process.myPid(),
        processes: List<ProcessEntry> = readProcesses()
    ): String = report(candidates(dataDirectories, ownPid, processes), dataDirectories)

    /** [dryRun]'s text over an already-read /proc listing, so the report itself is a unit test. */
    fun report(candidates: List<Candidate>, dataDirectories: Set<String>): String = buildString {
        val cores = candidates.count { it.verdict == Verdict.CORE }
        val launchers = candidates.count { it.verdict == Verdict.LAUNCHER }
        appendLine("stale Core dry run: nothing is signalled")
        appendLine("Data directories: " + dataDirectories.joinToString(", "))
        appendLine(
            "Candidates: ${candidates.size}; signal pass would stop $cores as Core, " +
                "$launchers launcher only, ${candidates.size - cores - launchers} no match"
        )
        if (candidates.isEmpty()) {
            appendLine("No process /proc shows mentions Core's binary or this app's data directory.")
        } else {
            appendLine(
                "\"Core\" lines are signalled by the signal pass; \"launcher only\" lines are left " +
                    "to the wait-and-destroy path and never signalled."
            )
        }
        candidates.take(MAX_REPORTED_CANDIDATES).forEach { candidate ->
            append("  pid ")
            append(candidate.pid)
            append(' ')
            append(verdictText(candidate))
            append(' ')
            append(commandLineText(candidate.commandLine))
            appendLine()
        }
        if (candidates.size > MAX_REPORTED_CANDIDATES) {
            appendLine("  … ${candidates.size - MAX_REPORTED_CANDIDATES} more not shown")
        }
        if (candidates.isNotEmpty() && cores == 0) {
            appendLine(
                "Nothing would be signalled as Core: no candidate's argv[0] names Core's binary, so " +
                    "the signal pass would stop nothing and the launcher would be destroyed first."
            )
        }
    }.trimEnd()

    /** The verdict plus the argv[0] it was decided on, which is the part only a device can provide. */
    private fun verdictText(candidate: Candidate): String {
        if (candidate.verdict == Verdict.NO_MATCH) return candidate.verdict.label
        val argv0 = executableName(candidate.commandLine).ifEmpty { "none" }
        return "${candidate.verdict.label} (argv[0] $argv0)"
    }

    private fun commandLineText(commandLine: List<String>): String {
        val joined = commandLine.joinToString(" ")
        return if (joined.length <= MAX_ARGV_CHARS) joined else joined.take(MAX_ARGV_CHARS) + "…"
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
     * The Core pids a graceful stop should signal, without the PRoot launcher and without any
     * process that belongs to another data directory. Pure over a /proc listing so it is testable.
     */
    fun corePidsToStop(
        dataDirectories: Set<String>,
        ownPid: Int,
        processes: List<ProcessEntry>
    ): List<Int> {
        val accepted = dataDirectories.map(::normalized).toSet()
        return processes.filter { isCoreProcess(it, ownPid, accepted) }.map { it.pid }
    }

    /**
     * Asks this app's Core to shut down cleanly with SIGTERM, without waiting.
     *
     * Used when the app process is crashing: Core gets a chance to flush its chainstate and close
     * the wallet, and the PRoot launcher is left to exit on its own once Core does. If Core does
     * not exit, the next start's lock recovery still stops it.
     */
    fun requestGracefulStop(dataDirectories: Set<String>): List<Int> {
        val pids = corePidsToStop(dataDirectories, android.os.Process.myPid(), readProcesses())
        signal(pids, android.system.OsConstants.SIGTERM)
        return pids
    }

    /**
     * Stops the Cores [isOurCore] accepts, asking first and killing only what will not leave.
     *
     * The outcome names every pid it signalled and what became of them, because a live Core keeps
     * the lock: the caller may retry the start only when no survivor is left. Nothing found leaves
     * [Outcome.pids] empty, so a lock held by something else is reported as it was instead of
     * being retried against.
     */
    suspend fun stopStaleCores(dataDirectories: Set<String>): Outcome =
        stopMatching(dataDirectories, ::isOurCore)

    /**
     * Stops Core's own processes for [dataDirectories] and leaves the PRoot launcher alone.
     *
     * The launcher is signalling-visible to [stopStaleCores] because its command line names Core's
     * binary, and killing it while it still traces Core is the orphaning this path exists to avoid.
     * A stop that wants Core gone while the launcher keeps running matches on [isCoreProcess], so
     * the launcher is left to exit on its own once Core has.
     */
    suspend fun stopCoreOnly(dataDirectories: Set<String>): Outcome =
        stopMatching(dataDirectories, ::isCoreProcess)

    private suspend fun stopMatching(
        dataDirectories: Set<String>,
        matches: (ProcessEntry, Int, Set<String>) -> Boolean
    ): Outcome = withContext(Dispatchers.IO) {
        val accepted = dataDirectories.map(::normalized).toSet()
        val ownPid = android.os.Process.myPid()
        val stale = readProcesses().filter { matches(it, ownPid, accepted) }.map { it.pid }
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
