package org.stohncoin.wallet.runtime

import android.content.Context
import android.util.Log
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The seam between the app and its local node.
 *
 * Two backends implement it: [EmbeddedLinuxRuntime] runs the glibc Stohn Core through the embedded
 * Debian rootfs under PRoot, and [NativeRuntime] runs a Stohn Core built for Android directly.
 * Everything else in the app — the node controller, wallet RPC, backups, migration — is written
 * against this interface only, so changing which runtime runs underneath never touches a call site.
 */
interface RuntimeBackend {
    /** Which chain this backend is running. Testnet uses Core's built-in test chain. */
    enum class Network(val label: String) {
        MAINNET("Mainnet"),
        TESTNET("Testnet");

        /** Core CLI flag selecting this network, or null for the default (mainnet). */
        fun cliFlag(): String? = if (this == TESTNET) "-testnet" else null
    }

    data class NodeInfo(val blocks: Long, val headers: Long, val peers: Int, val ibd: Boolean, val version: String = "unknown")
    data class ToolResult(val exitCode: Int, val stdout: String, val stderr: String)

    /** Chain, wallets, the config file and the RPC cookie all live under this directory. */
    val dataDir: File

    /** The loopback port Core was started on; 0 until [start] has chosen one. */
    val rpcPort: Int

    /** Which chain this backend is configured for. Defaults to mainnet for backends that do not track it. */
    fun network(): Network = Network.MAINNET

    /**
     * True while the Core process [start] launched is still running. A backend that never launched
     * one answers false, so a start that gives up can tell "Core is still initializing" apart from
     * "Core exited without opening RPC" instead of waiting out the same timeout for both.
     */
    val isAlive: Boolean get() = false

    /**
     * How Core sees [file]. The glibc runtime bind-mounts the data directory into its chroot, so a
     * path on this side of the boundary is not the same path on Core's side; a native runtime has
     * no boundary to cross and answers with the real path.
     */
    fun corePath(file: File): String

    /**
     * How Core spells [dataDir] on its side of the runtime, which is what its `-datadir` argument
     * carries. The glibc backend binds the directory into its chroot at a fixed path; a native
     * runtime has no boundary to cross and answers with the real path.
     */
    fun coreDataDir(): String = dataDir.absolutePath

    suspend fun start()
    suspend fun stop()

    suspend fun status(): NodeInfo = withContext(Dispatchers.IO) {
        val rpc = LocalRpc(dataDir, rpcPort)
        val chain = rpc.objectResult("getblockchaininfo")
        val peers = try {
            rpc.objectResult("getnetworkinfo").optInt("connections", 0)
        } catch (t: Throwable) {
            Log.w("RuntimeBackend", "getnetworkinfo failed, falling back to getconnectioncount", t)
            try { rpc.stringResult("getconnectioncount").toIntOrNull() ?: 0 } catch (_: Throwable) { 0 }
        }
        val info = NodeInfo(
            blocks = chain.optLong("blocks", 0),
            headers = chain.optLong("headers", 0),
            peers = peers,
            ibd = chain.optBoolean("initialblockdownload", true),
            version = "unknown"
        )
        Log.d("RuntimeBackend", "status raw: $chain")
        Log.d("RuntimeBackend", "status: blocks=${info.blocks} headers=${info.headers} peers=${info.peers} ibd=${info.ibd}")
        info
    }

    suspend fun rpcCall(
        method: String,
        params: org.json.JSONArray = org.json.JSONArray(),
        walletName: String? = null,
        // Per-call read timeout. Defaults to the five-second value used by every RPC. Callers that
        // know an RPC can take longer (loadwallet on a slow device or a large wallet database) pass
        // a larger value here instead of relying on a retry, which risked an "already loaded"
        // failure if Core finished between the timeout and the retry.
        readTimeoutMillis: Int = 5000
    ): org.json.JSONObject =
        withContext(Dispatchers.IO) {
            LocalRpc(dataDir, rpcPort, walletName, readTimeoutMillis).objectResult(method, params)
        }

    suspend fun rpcString(method: String, params: org.json.JSONArray = org.json.JSONArray(), walletName: String? = null): String =
        withContext(Dispatchers.IO) { LocalRpc(dataDir, rpcPort, walletName).stringResult(method, params) }

    suspend fun rpcArray(method: String, params: org.json.JSONArray = org.json.JSONArray(), walletName: String? = null): org.json.JSONArray =
        withContext(Dispatchers.IO) { LocalRpc(dataDir, rpcPort, walletName).arrayResult(method, params) }

    suspend fun rpcVoid(method: String, params: org.json.JSONArray = org.json.JSONArray(), walletName: String? = null) {
        withContext(Dispatchers.IO) { LocalRpc(dataDir, rpcPort, walletName).voidResult(method, params) }
    }

    /**
     * A wallet RPC that carries a passphrase. The passphrase is serialised straight from its
     * CharArray into the request bytes, so no immutable String copy is created.
     */
    suspend fun rpcPassphraseString(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList(),
        walletName: String? = null
    ): String = withContext(Dispatchers.IO) {
        LocalRpc(dataDir, rpcPort, walletName).stringResultWithPassphrases(method, passphrases, trailing)
    }

    /** A void wallet RPC that carries one or more passphrases without String copies. */
    suspend fun rpcPassphraseVoid(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList(),
        walletName: String? = null
    ) {
        withContext(Dispatchers.IO) {
            LocalRpc(dataDir, rpcPort, walletName).voidResultWithPassphrases(method, passphrases, trailing)
        }
    }

    /** A fresh workspace for the official wallet tool: one per migration, never the live wallet. */
    fun createWalletToolWorkspace(prefix: String): File {
        val dir = File(dataDir, "migration-$prefix-${UUID.randomUUID()}")
        check(dir.mkdirs()) { "Unable to create wallet migration workspace" }
        return dir
    }

    /**
     * Runs the official wallet tool in [workspace]. The plaintext key-export guard lives in
     * [WalletToolArgs], which every backend builds its arguments through, so no launcher can reach
     * Core with a command that would write keys to app storage.
     */
    fun runWalletTool(
        workspace: File,
        walletName: String,
        command: String,
        dumpFile: File? = null,
        walletFormat: String? = null,
        network: Network? = null
    ): ToolResult

    /** Asks Core to snapshot the wallet it has loaded, and returns where the snapshot landed. */
    suspend fun backupWalletSnapshot(snapshotName: String, walletName: String? = null): File =
        withContext(Dispatchers.IO) {
            require(snapshotName.matches(Regex("[A-Za-z0-9._-]{1,80}"))) { "Invalid backup snapshot name" }
            val snapshot = File(dataDir, "backup-$snapshotName.dat")
            if (snapshot.exists()) snapshot.delete()
            val rpc = LocalRpc(dataDir, rpcPort, walletName)
            rpc.voidResult("backupwallet", org.json.JSONArray().put(corePath(snapshot)))
            check(snapshot.isFile && snapshot.length() > 0L) { "Core did not create a backup snapshot" }
            snapshot
        }

    companion object {
        /** Read timeout for `loadwallet`, which can take longer than the default five seconds. */
        const val LOAD_WALLET_READ_TIMEOUT_MILLIS = 30000

        /** The node data directory, shared with the controller so both sides measure the same tree. */
        fun dataDirectory(context: Context): File = File(File(context.filesDir, "fullmode"), "stohn-data")

        /**
         * Where Core keeps wallet files for [network] under [dataDir]. Matches Core's own wallet
         * directory rule: use the `wallets` subdirectory when it exists, otherwise the network
         * data directory itself.
         */
        fun walletDirectory(dataDir: File, network: Network): File {
            val base = walletBaseDirectory(dataDir, network)
            val wallets = File(base, "wallets")
            return if (wallets.isDirectory) wallets else base
        }

        /** The network data directory that can hold the legacy wallet layout. */
        fun walletBaseDirectory(dataDir: File, network: Network): File =
            if (network == Network.TESTNET) File(dataDir, "testnet3") else dataDir

        /** Where Core keeps wallet files for [network] under the app's node data directory. */
        fun walletDirectory(context: Context, network: Network): File =
            walletDirectory(dataDirectory(context), network)

        /** Every spelling Core's `-datadir` can carry: the real path and the PRoot chroot path. */
        fun coreDataDirectories(context: Context): Set<String> =
            setOf(dataDirectory(context).absolutePath, "/home/stohn/.stohn")

        /**
         * The two verified mainnet peers, dialled as `-addnode` on every start.
         *
         * Both are fixed on purpose and neither replaces the other. Core opens one connection per
         * `-addnode` at the same time and retries each peer on its own, so when one host fails the
         * other keeps the node connected, and when both answer Core syncs from both at once. No
         * user action is needed to switch between them.
         */
        val FIXED_MAINNET_PEERS: List<String> = listOf(
            "64.23.178.66",
            "146.190.125.233",
        )

        /** The fixed mainnet peers for [network], or none on a network that bundles none. */
        fun fixedPeers(network: Network): List<String> =
            if (network == Network.MAINNET) FIXED_MAINNET_PEERS else emptyList()

        /** Mainnet's DNS seeder hostname; Core resolves it again on each connection attempt. */
        const val MAINNET_DNS_SEED = "seed.stohnpool.com"

        /**
         * Extra mainnet bootstrap seeds bundled into this build beyond the fixed peers.
         *
         * Stohn Core's chain parameters name no DNS seeds, so [MAINNET_DNS_SEED] is passed as
         * `-addnode` like every other bootstrap peer, and Core resolves the hostname again each time
         * it dials. The older `chainparamsseeds.h` addresses no longer connect. The connection
         * self-test probes this same list.
         */
        val BUNDLED_MAINNET_SEEDS: List<String> = listOf(
            MAINNET_DNS_SEED,
            "vps.stohnpool.com",
        )

        /**
         * Network selection plus every peer Core is told to dial: the compiled-in fixed peers, the
         * saved one, and whatever the signed manifest pins for this network.
         *
         * All of them are offered on every start and none replaces another. Core dials every
         * `-addnode` at the same time and retries each one on its own, so both fixed peers work
         * together when both answer and one carries the node when the other fails, without user
         * action. On mainnet that means both fixed peers, every bundled seed, the saved peer and
         * the manifest entries, which is what lets block download run from several hosts instead
         * of one. The manifest entries are the only ones a release can add without an APK, and they
         * are verified with the same signature as the runtime pins.
         */
        fun networkArguments(
            network: Network,
            peer: String? = null,
            pinnedPeers: List<String> = emptyList()
        ): List<String> = buildList {
            network.cliFlag()?.let(::add)
            val dialled = LinkedHashSet<String>()
            fixedPeers(network).forEach(dialled::add)
            if (network == Network.MAINNET) BUNDLED_MAINNET_SEEDS.forEach(dialled::add)
            // The saved field takes a comma-separated list, so every entry is dialled: one host
            // would pin the sync behind it exactly like a single fixed peer did.
            TestnetPeer.peersOrEmpty(peer).forEach(dialled::add)
            // A manifest entry that no longer validates is skipped, never fatal: the rest of the
            // list still starts the node, exactly like a saved peer from older rules.
            pinnedPeers.mapNotNull(TestnetPeer::normalizedOrNull).forEach(dialled::add)
            dialled.forEach { add("-addnode=$it") }
        }

        /**
         * What a launcher should report when [networkArguments] had to drop a saved peer. An
         * upgrade can tighten validation, and a stored value that no longer passes must not stop
         * the node from starting, so it is skipped and named instead of thrown.
         */
        fun peerArgumentWarning(network: Network, peer: String?): String? {
            if (peer == null || peer.isBlank()) return null
            // The field takes a list, so only the entries that fail are named: the rest are still
            // dialled, and a warning that quoted the whole field would hide which one to fix.
            val invalid = TestnetPeer.entries(peer).filter { TestnetPeer.normalizedOrNull(it) == null }
            if (invalid.isEmpty()) return null
            return "Skipping saved ${network.label} peer that is no longer valid: ${invalid.joinToString(", ")}"
        }

        /**
         * Core's configuration: loopback-only RPC, single instance, no daemon fork.
         *
         * `rpcbind` is one of Core's network-only options. Left at the top level it applies to
         * mainnet alone, and Core refuses to start on `-testnet` with "Config setting for
         * -rpcbind only applied on test network when in [test] section." — which is what broke
         * every testnet start. Each network's section carries the bind instead, so RPC stays
         * loopback-only on both chains.
         */
        fun coreConfig(inboundListen: Boolean = false) = """
            server=1
            daemon=0
            listen=${if (inboundListen) 1 else 0}
            # No dnsseed: Stohn mainnet's chain parameters name no DNS seeds and testnet ships
            # none at all, so the option has nothing to resolve. Dynamic discovery uses the DNS
            # seeder hostname passed as -addnode, which Core resolves on each connection attempt.
            discover=1
            rpcallowip=127.0.0.1
            # No txindex: the wallet never calls getrawtransaction, indexing every transaction
            # slows the first sync, and Core refuses to start a pruned node with txindex enabled.
            # RPC port is chosen randomly per start and passed with -rpcport on the CLI.
            # rpcbind is network-only, so it belongs under each network, never at the top.

            [main]
            rpcbind=127.0.0.1
            # Stohn Core v3.2 pins height 185000 as a mainnet checkpoint. Skipping old script
            # checks up to that built-in checkpoint speeds the first sync without new trust:
            # Core already enforces this exact block hash on mainnet.
            assumevalid=94b261ebd60ca8b6120a33fc3cc6921e45a8cf70b15df3342f1929fe5b09ac12

            [test]
            rpcbind=127.0.0.1
        """.trimIndent()

        /**
         * Binds loopback port 0 so the kernel picks a free private port, then releases it for Core.
         *
         * The socket is bound with SO_REUSEADDR so a port in TIME_WAIT can be rebound, and the
         * reservation is retried a few times so a port an attacker (or another process) claims in
         * the gap between the close and Core's bind does not silently win: each candidate is
         * re-checked after release, and a candidate that can no longer be bound is discarded.
         */
        fun reserveRpcPort(attempts: Int = 8): Int {
            repeat(attempts) {
                val socket = java.net.ServerSocket()
                socket.reuseAddress = true
                try {
                    socket.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0))
                    val port = socket.localPort
                    require(port in 1024..65535) { "Core RPC port selection failed" }
                    socket.close()
                    // Re-check: if someone claimed the port in the gap, the rebind fails and we
                    // retry with a fresh candidate instead of handing Core a taken port.
                    val check = java.net.ServerSocket()
                    check.reuseAddress = true
                    try {
                        check.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), port))
                        check.close()
                        return port
                    } catch (_: java.io.IOException) {
                        runCatching { check.close() }
                        // Port taken in the gap; try again.
                    }
                } catch (_: java.io.IOException) {
                    runCatching { socket.close() }
                }
            }
            error("Unable to reserve a free loopback RPC port")
        }
    }
}

/**
 * SHA-256 of the bundled native libraries, computed once per file version.
 *
 * The installer verifies the four PRoot artifacts before it downloads anything, and the launcher
 * verifies the same four again on every start. Each one is tens of megabytes, so a start used to
 * read every byte of them twice. Both checks run in this process, so the digest is kept here and
 * the second check reuses it.
 *
 * Reuse is keyed on path, size and modification time, so a replaced or rewritten file is read
 * again rather than trusted. The pins are still compared on every call: only the reading of the
 * bytes is skipped, never the comparison.
 */
object RuntimeArtifactDigests {
    private data class Entry(val size: Long, val modifiedAt: Long, val digest: String)

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun sha256(file: File): String {
        val key = file.absolutePath
        val size = file.length()
        val modifiedAt = file.lastModified()
        entries[key]?.let { entry ->
            if (entry.size == size && entry.modifiedAt == modifiedAt) return entry.digest
        }
        val digest = artifactSha256(file)
        entries[key] = Entry(size, modifiedAt, digest)
        return digest
    }

    /** Forgets every digest. A test starts from an empty cache; nothing in the app needs this. */
    internal fun clear() {
        entries.clear()
    }
}

/** SHA-256 of a runtime artifact as lowercase hex — one implementation behind every pin check. */
fun artifactSha256(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Chooses the backend for this APK.
 *
 * The native backend only ever wins on a verified pair of binaries: a malformed pin, a missing
 * binary or a hash mismatch throws instead of quietly starting the other runtime, because a swap
 * nobody notices is exactly what the pins exist to prevent.
 */
object RuntimeBackendFactory {
    fun create(
        context: Context,
        pruneMiB: Int = 0,
        network: RuntimeBackend.Network = RuntimeBackend.Network.MAINNET,
        testnetPeer: String? = null,
        pinnedPeers: List<String>? = null,
        allowInboundPeers: Boolean = false
    ): RuntimeBackend {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val pins = SignedRuntimeManifest.effective(context)
        // The caller may have resolved and recorded the peers already; reuse that exact list so
        // the backend dials what the screen reports. A null list keeps the old behaviour.
        val peers = pinnedPeers ?: pins.peersFor(network)
        val decision = NativeLaunch.decide(
            core = File(nativeDir, NativeLaunch.CORE_LIB),
            walletTool = File(nativeDir, NativeLaunch.WALLET_TOOL_LIB),
            corePin = pins.nativeCoreSha256,
            walletToolPin = pins.nativeWalletToolSha256
        )
        return when (decision) {
            is NativeLaunch.Ready -> NativeRuntime(context, pruneMiB, pins, network, testnetPeer, peers, allowInboundPeers)
            NativeLaunch.NoNativeBuild ->
                EmbeddedLinuxRuntime(context, pruneMiB, network, testnetPeer, peers, allowInboundPeers)
            else -> error(decision.refusal)
        }
    }
}
