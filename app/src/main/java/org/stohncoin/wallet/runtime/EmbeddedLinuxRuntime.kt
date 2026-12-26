package org.stohncoin.wallet.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs the glibc Stohn Core through an embedded Linux userspace. Nothing is installed as a
 * separate Termux/Debian app. The runtime lives entirely inside this application's private files.
 *
 * This is the runtime every APK ships today. [NativeRuntime] takes over from it the moment a
 * pinned bionic build is published; the interface is identical, so the app cannot tell the two
 * apart — only [RuntimeBackendFactory] decides which one starts.
 */
class EmbeddedLinuxRuntime(
    private val context: Context,
    private val pruneMiB: Int = 0,
    private val network: RuntimeBackend.Network = RuntimeBackend.Network.MAINNET,
    private val testnetPeer: String? = null,
    private val pinnedPeers: List<String> = emptyList(),
    private val allowInboundPeers: Boolean = false
) : RuntimeBackend {
    private val root = File(context.filesDir, "fullmode")
    private val runtime = File(root, "runtime")
    private val rootfs = File(runtime, "rootfs")
    private val coreBin = File(runtime, "bin/stohncoind")
    private val walletTool = File(runtime, "bin/stohncoin-wallet")
    override val dataDir: File = RuntimeBackend.dataDirectory(context)
    override fun network(): RuntimeBackend.Network = network
    private val conf = File(dataDir, "stohn.conf")
    private var process: Process? = null
    private var reader: Thread? = null
    override val isAlive: Boolean get() = process?.isAlive == true
    // RPC listens on a fresh random loopback port for every start so another app on the
    // device cannot pre-bind a fixed, publicly known port. A caller (or attacker) that wins
    // the bind race simply prevents Core from starting; the readiness check then fails.
    @Volatile
    override var rpcPort: Int = 0
        private set
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    private val proot = File(nativeDir, "libproot.so")
    private val loader = File(nativeDir, "libproot-loader.so")
    private val libTalloc = File(nativeDir, "libtalloc.so")
    private val libShmem = File(nativeDir, "libandroid-shmem.so")
    private val dnsConfig = File(dataDir, "resolv.conf")
    // How long this device's Core takes to leave after it accepts a stop, so the wait is set from
    // measurement instead of a constant. Its own file, apart from the wallet's settings.
    private val shutdownPrefs = context.getSharedPreferences("core_shutdown", Context.MODE_PRIVATE)

    /** The data directory is bound into the chroot at a fixed path, so that is the path Core sees. */
    override fun corePath(file: File): String = "$CHROOT_DATA_DIR/${file.name}"

    override fun coreDataDir(): String = CHROOT_DATA_DIR

    override suspend fun start() = withContext(Dispatchers.IO) {
        root.mkdirs(); runtime.mkdirs(); dataDir.mkdirs()
        check(rootfs.isDirectory) { "Embedded Debian rootfs is missing" }
        check(coreBin.isFile) { "Stohn Core binary is missing" }
        coreBin.setExecutable(true)
        // The config is app-managed, so rewrite it each start to pick up network fixes.
        conf.writeText(RuntimeBackend.coreConfig(allowInboundPeers))
        writeDnsConfig()
        check(proot.isFile) { "Embedded Android PRoot is missing from nativeLibraryDir" }
        check(loader.isFile) { "Embedded PRoot loader is missing from nativeLibraryDir" }
        check(libTalloc.isFile) { "Embedded libtalloc is missing from nativeLibraryDir" }
        check(libShmem.isFile) { "Embedded libandroid-shmem is missing from nativeLibraryDir" }
        check(RuntimeManifest.PROOT_SHA256.matches(Regex("[0-9a-f]{64}"))) { "PRoot SHA-256 is not pinned" }
        check(RuntimeManifest.PROOT_LOADER_SHA256.matches(Regex("[0-9a-f]{64}"))) { "PRoot loader SHA-256 is not pinned" }
        check(RuntimeManifest.LIBTALLOC_SHA256.matches(Regex("[0-9a-f]{64}"))) { "libtalloc SHA-256 is not pinned" }
        check(RuntimeManifest.LIBANDROID_SHMEM_SHA256.matches(Regex("[0-9a-f]{64}"))) { "libandroid-shmem SHA-256 is not pinned" }
        // The installer has already read these four in this process, so the digest is reused here
        // instead of hashing tens of megabytes again on every start. The pin is still compared
        // every time; only the reading is skipped.
        check(RuntimeArtifactDigests.sha256(proot) == RuntimeManifest.PROOT_SHA256) { "Bundled PRoot integrity check failed" }
        check(RuntimeArtifactDigests.sha256(loader) == RuntimeManifest.PROOT_LOADER_SHA256) { "Bundled PRoot loader integrity check failed" }
        check(RuntimeArtifactDigests.sha256(libTalloc) == RuntimeManifest.LIBTALLOC_SHA256) { "Bundled libtalloc integrity check failed" }
        check(RuntimeArtifactDigests.sha256(libShmem) == RuntimeManifest.LIBANDROID_SHMEM_SHA256) { "Bundled libandroid-shmem integrity check failed" }
        rpcPort = RuntimeBackend.reserveRpcPort()
        // PRoot unpacks its loader into PROOT_TMP_DIR on every run, so it gets a directory of its
        // own and leftover copies can be deleted without touching other cache entries.
        val tmp = RuntimeTemp.prepare(context.cacheDir)
        // Only this run's output may be quoted if RPC never opens, so the shared log is marked.
        CoreLog.beginRun(context)
        val launched = try {
            ProcessBuilder(
                listOf(
                    proot.absolutePath,
                    "-r", rootfs.absolutePath,
                    "-b", dataDir.absolutePath + ":/home/stohn/.stohn",
                    "-b", runtime.absolutePath + ":/opt/stohn",
                    "-b", dnsConfig.absolutePath + ":/etc/resolv.conf",
                    "/opt/stohn/bin/stohncoind",
                    "-conf=/home/stohn/.stohn/stohn.conf",
                    "-datadir=/home/stohn/.stohn",
                    "-rpcport=$rpcPort",
                    "-daemon=0",
                    // Prune depth is fixed for the life of a chain database; NodeStorage clears the chain
                    // when the mode changes, because Core refuses to reuse one built under another mode.
                    "-prune=$pruneMiB"
                ) + RuntimeBackend.networkArguments(network, testnetPeer, pinnedPeers)
            ).apply {
                environment()["PROOT_LOADER"] = loader.absolutePath
                environment()["PROOT_TMP_DIR"] = tmp.absolutePath
                environment()["TMPDIR"] = tmp.absolutePath
            }.redirectErrorStream(true).start()
        } catch (failure: Throwable) {
            // A refused exec leaves PRoot's unpacked loader behind and nothing else collects it.
            RuntimeTemp.purge(context.cacheDir)
            throw failure
        }
        process = launched
        // Drain Core output so a full pipe can never stall the node. The stream is taken from the
        // process this start launched rather than from [process], so a stop that clears the field
        // cannot leave the pipe undrained. Closing the process interrupts this read, which must
        // not surface as an uncaught exception.
        reader = Thread {
            try {
                launched.inputStream.bufferedReader().use { lines ->
                    lines.forEachLine { CoreLog.append(context, it) }
                }
            } catch (_: Throwable) {
            }
        }.apply { start() }
    }

    /**
     * Stops the Core this backend launched.
     *
     * PRoot runs Core as a traced child, and killing the launcher does not take Core with it: an
     * orphan keeps the data directory lock, so the next start dies with "Cannot obtain a lock on
     * data directory /home/stohn/.stohn. Stohn Core is probably already running." — which is what
     * a network switch used to leave behind.
     *
     * The launcher is therefore only destroyed once Core has taken a shutdown request over RPC.
     * A stop or a network switch during STARTING arrives before that port is open, so the request
     * is retried for a bounded time; when it is never answered, Core is stopped by signal while
     * the launcher still runs, because tearing the launcher down first is exactly how Core is
     * orphaned. That path belongs to a stop which was never accepted: a Core that took the
     * request is flushing its chainstate and is only waited for, because a signal would cut the
     * flush off mid-write and destroying its launcher abandons the Core it traces.
     *
     * A stop that was never accepted stops Core's own process only — the rule below matches the
     * launcher too, and signalling it would kill the thing that is still tracing Core — leaving
     * the launcher to the wait-and-destroy sequence here, which is the only way it ever goes. One
     * sweep follows that path alone, so nothing is signalled twice and nothing is left holding the
     * lock.
     *
     * Only the RPC retry ends with its caller. It is a coroutine delay, so a stop that a
     * network switch or a closed screen cancels returns at once instead of sitting out the
     * bound, and the teardown that stop still owes runs un-cancelled before the cancellation
     * continues. The accepted wait is different: it is a blocking Process.waitFor that ignores
     * cancellation, so a stop that is cancelled after Core has already accepted the request
     * still blocks for up to thirty seconds while Core flushes its chainstate; the cancellation
     * only takes effect once that wait returns.
     */
    override suspend fun stop() = withContext(Dispatchers.IO) {
        val p = process
        process = null
        if (p != null) {
            val stopStart = System.nanoTime()
            val asked = try {
                CoreShutdown.requestStop(
                    stillRunning = { p.isAlive },
                    requestStop = { LocalRpc(dataDir, rpcPort).voidResult("stop") }
                )
            } catch (cancelled: CancellationException) {
                // The RPC retry ends with the caller, and a caller that is gone is usually a network
                // switch or a screen the user left. Core is still running and has to go now rather
                // than when the next run begins, so the signal teardown runs where cancellation
                // cannot reach it, and the cancellation then continues on its way.
                withContext(NonCancellable) {
                    stopCoreBySignal(p)
                    joinReader()
                }
                Log.i(
                    "EmbeddedLinuxRuntime",
                    "Stop (signalled, cancelled): total " +
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart) + " ms"
                )
                throw cancelled
            }
            if (asked) {
                // Core took the request, so it is shutting down and flushing its chainstate by
                // itself. Nothing may be destroyed or signalled while that runs: destroying the
                // launcher abandons the Core it traces, and a sweep would SIGTERM — then SIGKILL —
                // a Core that is mid-write. The launcher exits when Core does, so this waits for
                // that and nothing more; a wait that runs out leaves Core to finish rather than
                // cutting its flush short.
                //
                // How long that wait is comes from this device's own stops: every exit is timed
                // and logged, and the next wait is derived from the longest one (see
                // CoreShutdown.acceptedStopWaitMillis). A stop that outlives the wait is recorded
                // as evidence that the wait was too short, never as a reason to signal Core.
                val evidence = acceptedStopEvidence()
                val waitMillis = CoreShutdown.acceptedStopWaitMillis(evidence)
                val acceptedAt = System.nanoTime()
                if (p.waitFor(waitMillis, TimeUnit.MILLISECONDS)) {
                    val exitedInMillis =
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acceptedAt)
                    Log.i(
                        "EmbeddedLinuxRuntime",
                        "Stop (accepted): total " +
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart) +
                            " ms; Core exited $exitedInMillis ms after accepting; " +
                            "wait was $waitMillis ms"
                    )
                    recordAcceptedStop(evidence.withExit(exitedInMillis))
                } else {
                    Log.w(
                        "EmbeddedLinuxRuntime",
                        "Stop (accepted): total " +
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart) +
                            " ms; Core still exiting after $waitMillis ms; left to finish"
                    )
                    recordAcceptedStop(evidence.withOverrun())
                }
            } else {
                stopCoreBySignal(p)
                Log.i(
                    "EmbeddedLinuxRuntime",
                    "Stop (signalled): total " +
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart) + " ms"
                )
            }
        }
        joinReader()
    }

    /**
     * Stops a Core that never accepted the shutdown request.
     *
     * Core's own process is signalled first — only Core, because the launcher's command line names
     * Core's binary too and killing it is what orphans the process this pass is trying to stop. The
     * launcher is then waited for and, only if it will not go, destroyed: signals never reach it,
     * so the one process that still traces Core is stopped there or not at all. One sweep follows,
     * for whatever the signal pass left behind, and nothing before this point signals a process
     * twice.
     */
    private suspend fun stopCoreBySignal(p: Process) {
        stopCoreProcess()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroy()
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                p.waitFor(2, TimeUnit.SECONDS)
            }
        }
        stopLaunchedCores()
    }

    /**
     * What this app has measured of earlier accepted stops. A record that cannot be read is no
     * evidence, which is the same starting point as a fresh install.
     */
    private fun acceptedStopEvidence(): CoreShutdown.AcceptedStopEvidence = runCatching {
        CoreShutdown.AcceptedStopEvidence.decode(
            shutdownPrefs.getString(KEY_ACCEPTED_STOP_EVIDENCE, null)
        )
    }.getOrDefault(CoreShutdown.AcceptedStopEvidence())

    /**
     * Keeps a stop's measurement so the next wait comes from it. A write that fails only means
     * the next stop starts from the evidence it already had.
     */
    private fun recordAcceptedStop(evidence: CoreShutdown.AcceptedStopEvidence) {
        runCatching {
            shutdownPrefs.edit()
                .putString(KEY_ACCEPTED_STOP_EVIDENCE, evidence.encode())
                .apply()
        }
    }

    /**
     * Waits for Core's last lines to be written, keeping them with this run: a line appended after
     * the next run's marker would otherwise be quoted as that run's.
     */
    private fun joinReader() {
        reader?.let { thread -> runCatching { thread.join(READER_JOIN_MILLIS) } }
        reader = null
    }

    /**
     * Stops Core's own process for this app's data directory, leaving the PRoot launcher running.
     *
     * Used when there is no RPC to ask. The launcher is deliberately not a target: it is the only
     * process that knows Core is alive, and [stop] waits for or destroys it itself.
     */
    private suspend fun stopCoreProcess() {
        val outcome = StaleCore.stopCoreOnly(setOf(dataDir.absolutePath, coreDataDir()))
        if (outcome.survivors.isNotEmpty()) {
            Log.w("EmbeddedLinuxRuntime", "Core survived the stop: pids " + outcome.survivors.joinToString(", "))
        }
    }

    /**
     * The sweep a stop that was never accepted runs once the launcher is gone: every process the
     * lock-recovery rule accepts for this app's data directory, launcher included, so nothing
     * outlives that stop to hold the data directory lock. An accepted stop never reaches here.
     */
    private suspend fun stopLaunchedCores() {
        val outcome = StaleCore.stopStaleCores(setOf(dataDir.absolutePath, coreDataDir()))
        if (outcome.survivors.isNotEmpty()) {
            Log.w("EmbeddedLinuxRuntime", "Core survived the stop: pids " + outcome.survivors.joinToString(", "))
        }
    }

    override fun runWalletTool(
        workspace: File,
        walletName: String,
        command: String,
        dumpFile: File?,
        walletFormat: String?,
        network: RuntimeBackend.Network?
    ): RuntimeBackend.ToolResult {
        check(walletTool.isFile) { "Official stohncoin-wallet tool is not installed in the runtime" }
        check(workspace.isDirectory) { "Wallet migration workspace is missing" }
        val linuxWorkspace = "/workspace"
        val args = mutableListOf(
            proot.absolutePath,
            "-r", rootfs.absolutePath,
            "-b", workspace.absolutePath + ":" + linuxWorkspace,
            "-b", runtime.absolutePath + ":/opt/stohn",
            "-w", linuxWorkspace,
            "/opt/stohn/bin/stohncoin-wallet"
        )
        // The key-export guard lives in WalletToolArgs, so both backends refuse the same commands.
                args += WalletToolArgs.build(
            dataDir = linuxWorkspace,
            walletName = walletName,
            command = command,
            dumpFile = dumpFile?.let { "$linuxWorkspace/${it.name}" },
            walletFormat = walletFormat,
            network = network ?: this.network
        )
        // The wallet tool runs through the same PRoot launcher, so it shares the scoped temp dir.
        val tmp = RuntimeTemp.prepare(context.cacheDir)
        return ProcessRunner.run(
            command = args,
            directory = rootfs,
            environment = mapOf(
                "PROOT_LOADER" to loader.absolutePath,
                "PROOT_TMP_DIR" to tmp.absolutePath,
                "TMPDIR" to tmp.absolutePath
            ),
            label = "stohncoin-wallet",
            onTimeout = { RuntimeTemp.purge(context.cacheDir) }
        )
    }

    private fun writeDnsConfig() {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val dnsServers = connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it)?.dnsServers }
            ?.map { it.hostAddress }
            ?.filter { !it.isNullOrBlank() }
            .orEmpty()
        require(dnsServers.isNotEmpty()) {
            "No system DNS servers are available"
        }
        dnsConfig.parentFile?.mkdirs()
        dnsConfig.writeText(dnsServers.joinToString("\n") { "nameserver $it" } + "\n")
    }
}

/** Where this app keeps Core's measured exit time after an accepted stop. */
private const val KEY_ACCEPTED_STOP_EVIDENCE = "accepted_stop_evidence"

/** How long a stop waits for the drain thread to write Core's last lines. */
private const val READER_JOIN_MILLIS = 1_000L

/** Where the glibc runtime binds this app's data directory inside PRoot's chroot. */
private const val CHROOT_DATA_DIR = "/home/stohn/.stohn"
