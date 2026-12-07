package org.stohncoin.wallet.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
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
    private val pinnedPeers: List<String> = emptyList()
) : RuntimeBackend {
    private val root = File(context.filesDir, "fullmode")
    private val runtime = File(root, "runtime")
    private val rootfs = File(runtime, "rootfs")
    private val coreBin = File(runtime, "bin/stohncoind")
    private val walletTool = File(runtime, "bin/stohncoin-wallet")
    override val dataDir: File = RuntimeBackend.dataDirectory(context)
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

    /** The data directory is bound into the chroot at a fixed path, so that is the path Core sees. */
    override fun corePath(file: File): String = "$CHROOT_DATA_DIR/${file.name}"

    override fun coreDataDir(): String = CHROOT_DATA_DIR

    override suspend fun start() = withContext(Dispatchers.IO) {
        root.mkdirs(); runtime.mkdirs(); dataDir.mkdirs()
        check(rootfs.isDirectory) { "Embedded Debian rootfs is missing" }
        check(coreBin.isFile) { "Stohn Core binary is missing" }
        coreBin.setExecutable(true)
        // The config is app-managed, so rewrite it each start to pick up network fixes.
        conf.writeText(RuntimeBackend.coreConfig())
        writeDnsConfig()
        check(proot.isFile) { "Embedded Android PRoot is missing from nativeLibraryDir" }
        check(loader.isFile) { "Embedded PRoot loader is missing from nativeLibraryDir" }
        check(libTalloc.isFile) { "Embedded libtalloc is missing from nativeLibraryDir" }
        check(libShmem.isFile) { "Embedded libandroid-shmem is missing from nativeLibraryDir" }
        check(RuntimeManifest.PROOT_SHA256.matches(Regex("[0-9a-f]{64}"))) { "PRoot SHA-256 is not pinned" }
        check(RuntimeManifest.PROOT_LOADER_SHA256.matches(Regex("[0-9a-f]{64}"))) { "PRoot loader SHA-256 is not pinned" }
        check(RuntimeManifest.LIBTALLOC_SHA256.matches(Regex("[0-9a-f]{64}"))) { "libtalloc SHA-256 is not pinned" }
        check(RuntimeManifest.LIBANDROID_SHMEM_SHA256.matches(Regex("[0-9a-f]{64}"))) { "libandroid-shmem SHA-256 is not pinned" }
        check(artifactSha256(proot) == RuntimeManifest.PROOT_SHA256) { "Bundled PRoot integrity check failed" }
        check(artifactSha256(loader) == RuntimeManifest.PROOT_LOADER_SHA256) { "Bundled PRoot loader integrity check failed" }
        check(artifactSha256(libTalloc) == RuntimeManifest.LIBTALLOC_SHA256) { "Bundled libtalloc integrity check failed" }
        check(artifactSha256(libShmem) == RuntimeManifest.LIBANDROID_SHMEM_SHA256) { "Bundled libandroid-shmem integrity check failed" }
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
     * orphaned. That signal pass stops Core's own process only — the rule below matches the
     * launcher too, and signalling it would kill the thing that is still tracing Core — leaving
     * the launcher to the wait-and-destroy sequence here, which is the only way it ever goes.
     * One sweep runs after both, so nothing is signalled twice and nothing is left holding the
     * lock.
     */
    override suspend fun stop() = withContext(Dispatchers.IO) {
        val p = process
        process = null
        if (p != null) {
            val asked = CoreShutdown.requestStop(
                stillRunning = { p.isAlive },
                requestStop = { LocalRpc(dataDir, rpcPort).voidResult("stop") }
            )
            // No RPC to ask: stop Core itself, by signal. Only Core is matched here, because the
            // launcher's command line names Core's binary too and killing it is what orphans the
            // process this pass is trying to stop.
            if (!asked) stopCoreProcess()
            // The launcher is waited for and, only if it will not go, destroyed: signals never
            // reach it, so the one process that still traces Core is stopped here or not at all.
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroy()
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(2, TimeUnit.SECONDS)
                }
            }
            // The one sweep, after the launcher is gone: whatever either step above left behind
            // is stopped here, and nothing before this point signals a process twice.
            stopLaunchedCores()
        }
        // Core's last lines are written by the drain thread. Waiting for it here keeps them with
        // this run: a line appended after the next run's marker would be quoted as that run's.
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
     * The stop's single sweep, run once the launcher is gone: every process the lock-recovery rule
     * accepts for this app's data directory, launcher included, so nothing outlives the stop to
     * hold the data directory lock.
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
        walletFormat: String?
    ): RuntimeBackend.ToolResult {
        check(walletTool.isFile) { "Official stohncoin-wallet tool is not installed in the runtime" }
        check(workspace.isDirectory) { "Wallet migration workspace is missing" }
        val linuxWorkspace = "/workspace"
        val args = mutableListOf(
            proot.absolutePath,
            "-r", rootfs.absolutePath,
            "-b", workspace.absolutePath + ":" + linuxWorkspace,
            "-b", runtime.absolutePath + ":/opt/stohn",
            "/opt/stohn/bin/stohncoin-wallet"
        )
        // The key-export guard lives in WalletToolArgs, so both backends refuse the same commands.
                args += WalletToolArgs.build(
            dataDir = linuxWorkspace,
            walletName = walletName,
            command = command,
            dumpFile = dumpFile?.let { "$linuxWorkspace/${it.name}" },
            walletFormat = walletFormat,
            network = network
        )
        // The wallet tool runs through the same PRoot launcher, so it shares the scoped temp dir.
        val tmp = RuntimeTemp.prepare(context.cacheDir)
        return ProcessRunner.run(
            command = args,
            directory = workspace,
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

/** How long a stop waits for the drain thread to write Core's last lines. */
private const val READER_JOIN_MILLIS = 1_000L

/** Where the glibc runtime binds this app's data directory inside PRoot's chroot. */
private const val CHROOT_DATA_DIR = "/home/stohn/.stohn"
