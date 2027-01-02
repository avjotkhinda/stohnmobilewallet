package org.stohncoin.wallet.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.content.SharedPreferences
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.stohncoin.wallet.BuildConfig
import android.content.Intent
import android.os.StatFs
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.runtime.CoreLog
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.RuntimeBackendFactory
import org.stohncoin.wallet.runtime.RuntimeInstaller
import org.stohncoin.wallet.runtime.RuntimeManifest
import org.stohncoin.wallet.runtime.RuntimePins
import org.stohncoin.wallet.runtime.SignedRuntimeManifest
import org.stohncoin.wallet.runtime.StaleCore
import org.stohncoin.wallet.runtime.TestnetPeer
import org.stohncoin.wallet.security.RootCheck
import org.stohncoin.wallet.wallet.AddressBook
import org.stohncoin.wallet.wallet.BackupManifest
import org.stohncoin.wallet.wallet.BackupStagingCleanup
import org.stohncoin.wallet.wallet.CoreWalletMigration
import org.stohncoin.wallet.wallet.WalletBackupManager
import org.stohncoin.wallet.wallet.WalletBackupVerifier
import org.stohncoin.wallet.wallet.BackupReminder
import org.stohncoin.wallet.wallet.BackupVerification
import org.stohncoin.wallet.wallet.ImportResult
import org.stohncoin.wallet.wallet.ReceiveAddressBook
import org.stohncoin.wallet.wallet.ReceiveAddressRecord
import org.stohncoin.wallet.wallet.StorageFailureException
import org.stohncoin.wallet.wallet.WalletInfo
import org.stohncoin.wallet.wallet.isAmbiguousBroadcast
import org.stohncoin.wallet.wallet.isPaymentAlreadyKnown
import org.stohncoin.wallet.wallet.reportsStorageFailure
import org.stohncoin.wallet.wallet.WalletRpc
import java.io.File

/** Process-wide owner for the single Full Mode node instance. */
class NodeController private constructor(context: Context) : SendGateway, FeeBumpGateway {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startMutex = Mutex()
    private val walletMutex = Mutex()
    // Held across the whole send: the pending check, the record, the broadcast and the settlement.
    // Without it two callers can both see an empty pending list and both broadcast a payment.
    private val sendMutex = Mutex()
    private val scopeLock = Any()
    @Volatile private var prefs = appContext.getSharedPreferences(WALLET_PREFS, Context.MODE_PRIVATE)
    private val dataDir = RuntimeBackend.dataDirectory(appContext)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    // Set when Core does not confirm that the wallet is locked after a secret was used. The UI
    // shows it once and clears it; the wallet stays protected by Core's unlock timeout either way.
    private val _lockWarning = MutableStateFlow<String?>(null)
    val lockWarning: StateFlow<String?> = _lockWarning
    fun clearLockWarning() { _lockWarning.value = null }

    @Volatile private var backend: RuntimeBackend? = null
    // The first storage failure of this run, kept so a later status poll cannot hide the ERROR
    // state or restart writes after a wallet or send-path write already failed.
    @Volatile private var storageFailure: StorageFailureException? = null
    @Volatile private var userStopped = false
    // The automatic battery-optimization prompt runs at most once per app session.
    @Volatile private var batteryOptPromptShown = false
    // Seams so a test can observe the prompt without launching a system screen.
    @Volatile internal var isBatteryOptimizationExempt: (Context) -> Boolean =
        { isIgnoringBatteryOptimizations(it) }
    @Volatile internal var requestBatteryOptimization: (Context) -> Unit =
        { requestBatteryOptimizationExemption(it) }
    // Set once root is detected while the app is running; no later start or wallet operation runs.
    @Volatile private var rootBlocked = false
    @Volatile private var activeNetwork: RuntimeBackend.Network =
        RuntimeBackend.Network.values().firstOrNull { it.name == prefs.getString(KEY_NETWORK, null) }
            ?: RuntimeBackend.Network.MAINNET
    @Volatile private var activeWalletName: String? = prefs.getString(walletNameKey(activeNetwork), null)
    private val _activeWallet = MutableStateFlow(activeWalletName)
    /** The wallet name the active wallet uses, or null before a wallet is chosen. */
    val activeWallet: StateFlow<String?> = _activeWallet
    private val _activeNetwork = MutableStateFlow(activeNetwork)
    /** The network the active wallet belongs to. */
    val networkState: StateFlow<RuntimeBackend.Network> = _activeNetwork
    /** One atomic read of the network and wallet, so no operation can mix two scopes. */
    private data class ActiveScope(val network: Network, val walletName: String?)
    private fun activeScope(): ActiveScope = synchronized(scopeLock) {
        ActiveScope(activeNetwork, activeWalletName)
    }
    private val backupReminderLock = Any()
    private val _backupReminder = MutableStateFlow(readBackupReminder())
    val backupReminder: StateFlow<BackupReminder.State> = _backupReminder
    // Pending sends are kept per network and wallet. Kept as a field so tests can inspect and
    // clear the store for the active wallet; operations that span a suspension use a snapshot.
    private val pendingSendStore = PendingSendStore(prefs, key = { activeScope().let { pendingSendKey(it.network, it.walletName) } })
    private var startJob: Job? = null
    // Wall-clock start of the current Core run, kept here so a reopened screen measures the run.
    @Volatile private var runningSinceMillis: Long? = null
    // When this run first reported zero peers, and whether it has explained that once already.
    @Volatile private var zeroPeerSinceMillis: Long? = null
    @Volatile private var peerProbeLogged = false
    // The automatic probe's answer for this run, kept beside the state so a poll cannot drop it.
    @Volatile private var zeroPeerProbe: String? = null
    // The peer the current Core run started without, recorded where Core's arguments are decided.
    @Volatile private var skippedInRun: SkippedPeer? = null
    // The manifest peers that same run was launched with, recorded at the same point.
    @Volatile private var manifestPeersInRun: ManifestPeers? = null
    // Cached document pins for the active network, so the Node Status screen does not re-verify
    // the signed manifest (and fsync its version file) on every recomposition/poll. Invalidated
    // on network change and refreshed when a run starts.
    @Volatile private var cachedPinnedPeers: Pair<Network, List<String>>? = null
    // Resolves the document's pins for [pinnedPeers]; a field so a test can count resolutions
    // instead of signing a document it would then have to make unreadable to prove the cache works.
    @Volatile internal var documentPins: (Context) -> RuntimePins = { SignedRuntimeManifest.effective(it) }
    // Restarts Core after a passkey change when the wallet lock cannot be confirmed or a new
    // passkey was set. A field so a test can observe the safe response without starting Core.
    @Volatile internal var restartForWalletChange: suspend (RuntimeBackend, String) -> Unit =
        { b, message -> restartCoreAfterWalletChange(b, message) }

    /** The peer one Core run was launched without, and the network that run belongs to. */
    private data class SkippedPeer(val network: Network, val peer: String)

    /** The manifest peers one Core run was launched with, and the network that run belongs to. */
    private data class ManifestPeers(val network: Network, val peers: List<String>)

    /** Core exited because another Core still holds the data directory lock. */
    private class DataDirectoryLocked(message: String) : IllegalStateException(message)

    data class State(
        val status: Status = Status.STOPPED,
        val blocks: Long = 0,
        val headers: Long = 0,
        val peers: Int = 0,
        val initialBlockDownload: Boolean = true,
        /** Whole percent of headers validated, or null before Core reports any headers. */
        val syncPercent: Int? = null,
        val message: String = "Node stopped",
        /**
         * What this run's own probe of the peers it was given found, once it had none for long
         * enough to be the answer. Null before that, after a peer connects, and for a run that has
         * not probed, so the screen only ever shows an answer about the run it is looking at.
         */
        val peerProbe: String? = null,
        /** Blocks per second between the last two polls, or null before two samples exist. */
        val blocksPerSecond: Double? = null
    ) {
        /** True while the node is up, which is when the user may ask it to stop. */
        val isRunning: Boolean
            get() = status == Status.STARTING || status == Status.SYNCING || status == Status.READY

        /** True while the node is down, which is when the user may ask it to start. */
        val canStart: Boolean
            get() = status == Status.STOPPED || status == Status.ERROR
    }

    enum class Status { STOPPED, STARTING, SYNCING, READY, STOPPING, ERROR }

    /** One issued receiving address and its total received amount from Core. */
    data class ReceiveAddressSummary(
        val address: String,
        val receivedSatoshis: Long,
        val current: Boolean
    )

    /** One wallet on the active network, with whether Core has it open now. */
    data class WalletSummary(
        val name: String,
        val loaded: Boolean,
        val active: Boolean
    )

    /** Outcome of deleting a wallet: the file is gone, and whether its app data was cleared too. */
    data class WalletDeleteResult(
        val walletName: String,
        val appDataCleared: Boolean,
        val activeWalletSwitched: Boolean = true,
        val deleted: Boolean = true,
        val warning: String? = null
    )

    fun start() {
        if (_state.value.isRunning || _state.value.status == Status.STOPPING || rootBlocked) return
        userStopped = false
        if (!batteryOptPromptShown && !isBatteryOptimizationExempt(appContext)) {
            batteryOptPromptShown = true
            runCatching { requestBatteryOptimization(appContext) }
        }
        val intent = Intent(appContext, NodeService::class.java)
        runCatching { ContextCompat.startForegroundService(appContext, intent) }
            .onFailure {
                runningSinceMillis = null
                _state.value = State(status = Status.ERROR, message = it.message ?: "Unable to start node service")
            }
    }

    internal fun startCoreFromService(
        install: suspend (Context) -> Unit = { RuntimeInstaller.installIfNeeded(it) },
        resolvePins: (Context) -> RuntimePins = { SignedRuntimeManifest.effective(it) },
        createBackend: (Context, Int, Network, String?, List<String>) -> RuntimeBackend =
            { context, pruneMiB, network, peer, peers ->
                RuntimeBackendFactory.create(context, pruneMiB, network, peer, peers, allowInboundPeers())
            }
    ) {
        logDiagnostic("startCoreFromService", "enter; startJobActive=${startJob?.isActive == true} backendPresent=${backend != null}")
        if (rootBlocked || RootCheck.isRooted(appContext)) {
            blockForRootedDevice()
            return
        }
        if (startJob?.isActive == true || backend != null) return
        startJob = scope.launch {
            startMutex.withLock {
                if (backend != null) return@withLock
                // Root can appear while this job waited for the start lock.
                if (rootBlocked || RootCheck.isRooted(appContext)) {
                    blockForRootedDevice()
                    return@withLock
                }
                var started: RuntimeBackend? = null
                try {
                    storageFailure = null
                    runningSinceMillis = System.currentTimeMillis()
                    zeroPeerSinceMillis = null
                    peerProbeLogged = false
                    zeroPeerProbe = null
                    _state.value = State(status = Status.STARTING, message = "Installing Full Mode runtime…")
                    install(appContext)
                    _state.value = State(status = Status.STARTING, message = "Starting Stohn Core…")
                    val storedPeer = peer()
                    // Recorded here, next to the arguments Core is launched with: the stored value
                    // can be replaced while this run keeps going, and the screen must not describe
                    // a skip this run never made.
                    recordRunPeer(activeNetwork, storedPeer)
                    // The bootstrap this run is given. Resolved once, recorded, and then handed to
                    // the backend unchanged, so a refresh that stages a new document while this run
                    // is up belongs to the next run and cannot rewrite what Core was told to dial.
                    val pinnedPeers = pinnedPeersFor(activeNetwork, resolvePins)
                    recordRunPinnedPeers(activeNetwork, pinnedPeers)
                    RuntimeBackend.peerArgumentWarning(activeNetwork, storedPeer)?.let { warning ->
                        // A saved peer from an older, looser rule set is skipped, never fatal.
                        Log.w("NodeController", warning)
                        logDiagnostic("startCoreFromService", warning)
                    }
                    // A killed backup or wallet migration can leave a plaintext snapshot or
                    // workspace in the node data directory. No backup or migration can be in
                    // flight while Core is starting, so remove them before Core opens the wallet.
                    BackupStagingCleanup.purgeCoreSnapshots(dataDir) { failed, error ->
                        Log.w("NodeController", "Core wallet snapshot cleanup failed for ${failed.name}", error)
                    }
                    BackupStagingCleanup.purgeMigrationWorkspaces(dataDir) { failed, error ->
                        Log.w("NodeController", "wallet migration workspace cleanup failed for ${failed.name}", error)
                    }
                    // A crash during a prune-mode reset can leave part of the chain removed. Finish
                    // that reset before Core starts, so Core never opens a half-cleared chain.
                    NodeStorage.cleanupStagedDeletes(dataDir, activeNetwork)
                    started = createBackend(appContext, pruneMode().pruneMiB, activeNetwork, storedPeer, pinnedPeers)
                    started.start()
                    backend = started
                    logDiagnostic("startCoreFromService", "backend created on ${activeNetwork.name}")
                    waitForRpcWithLockRecovery(started)
                    restoreWallet(started)
                    // Create the first receiving address once per wallet, before the screen asks,
                    // and record what the wallet already holds before the poll loop starts so a
                    // payment that arrives during sync is still reported as new once it is ready.
                    try {
                        receiveAddresses()
                        checkNewPayments(started)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        logDiagnostic("startCoreFromService", "wallet setup before sync failed", t)
                        reportStorageOrThrow(t, "Preparing the wallet for sync")
                    }
                    poll(started)
                } catch (c: CancellationException) {
                    // A network switch cancels this job on purpose; stop what it started and let
                    // the switch install the new backend instead of reporting an ERROR state.
                    logDiagnostic("startCoreFromService", "cancelled", c)
                    runningSinceMillis = null
                    // Core never got going, so this run skipped nothing and dialled no pins.
                    forgetRunPeers()
                    withContext(NonCancellable) { runCatching { started?.stop() } }
                    if (backend === started) backend = null
                    throw c
                } catch (t: Throwable) {
                    Log.e("NodeController", "startCoreFromService failed", t)
                    logDiagnostic("startCoreFromService", "failed", t)
                    runningSinceMillis = null
                    // A run that failed to start skipped nothing the screen should name.
                    forgetRunPeers()
                    val failure = if (t !is StorageFailureException && t.reportsStorageFailure()) {
                        reportStorageFailure(t, "Starting the wallet")
                    } else {
                        t
                    }
                    runCatching { started?.stop() }
                    if (backend === started) backend = null
                    _state.value = State(status = Status.ERROR, message = failure.message ?: "Unable to start Core")
                }
            }
        }
    }

    /**
     * Waits for Core's RPC to answer, then reports what stopped it when it never does.
     *
     * Core opens the port only after it has loaded its chain index, which takes longer on a cold
     * start and longer still on a slow device, so a fixed 30 seconds used to kill a node that was
     * still starting. The wait now follows the process instead of only the clock: a Core that exited
     * is reported at once, and a Core that is still running is given [RPC_READY_TIMEOUT_MILLIS].
     * The failure names what this run's Core printed, because "RPC did not become ready" alone
     * says nothing about why. Earlier runs share the same log file, and quoting its tail used to
     * bury the cause under a previous run's wallet loading, so only this run's lines are quoted.
     */
    private suspend fun waitForRpc(b: RuntimeBackend) {
        val deadline = System.currentTimeMillis() + RPC_READY_TIMEOUT_MILLIS
        while (true) {
            try {
                b.status()
                return
            } catch (_: Throwable) {
                // Not up yet: Core writes the cookie and the port when it is ready, not before.
            }
            if (!b.isAlive) break
            if (System.currentTimeMillis() >= deadline) break
            delay(RPC_READY_POLL_MILLIS)
        }
        val alive = b.isAlive
        val output = CoreLog.tailSinceRunStart(appContext, RPC_FAILURE_OUTPUT_BYTES)
        val message = rpcNotReadyMessage(alive, output)
        logDiagnostic("waitForRpc", message)
        if (isDataDirectoryLockFailure(alive, output)) throw DataDirectoryLocked(message)
        error(message)
    }

    /** The spellings of this app's data directory a Core of this runtime is started with. */
    private fun staleCoreDataDirectories(b: RuntimeBackend): Set<String> =
        setOf(b.dataDir.absolutePath, b.coreDataDir())

    /**
     * Waits for [b]'s RPC, clearing a data directory lock and retrying the start once.
     *
     * A lock failure means a Core from an earlier run is still alive: it owns the lock, no launcher
     * tracks it any more, and left alone it keeps the node in ERROR until the app is force-stopped.
     * The stale Core is stopped first, because retrying while it lives would only fail again.
     * Anything else about the failure is reported exactly as it was.
     */
    internal suspend fun waitForRpcWithLockRecovery(
        b: RuntimeBackend,
        stopStaleCores: suspend (Set<String>) -> StaleCore.Outcome = { StaleCore.stopStaleCores(it) }
    ) {
        try {
            waitForRpc(b)
        } catch (locked: DataDirectoryLocked) {
            logDiagnostic(
                "startCoreFromService",
                "core reports the data directory is locked; stopping the stale Core and retrying once"
            )
            val directories = staleCoreDataDirectories(b)
            // Written before anything is signalled: the pids and argv the match rule found are the
            // only proof a device can give that the rule still recognises Core under PRoot, where
            // the launcher's own command line names the binary too.
            logDiagnostic("staleCoreDryRun", StaleCore.dryRun(directories))
            val outcome = stopStaleCores(directories)
            logDiagnostic("startCoreFromService", staleCoreRecoveryMessage(outcome))
            if (!outcome.exited) throw locked
            b.start()
            waitForRpc(b)
        }
    }

    internal suspend fun restoreWallet(b: RuntimeBackend) {
        val scope = activeScope()
        val network = scope.network
        logDiagnostic("restoreWallet", "enter on ${network.name}")
        try {
        val node = b
        val loadedWallets = node.rpcArray("listwallets")
        val loadedNames = (0 until loadedWallets.length()).map { loadedWallets.optString(it) }
        val savedName = scope.walletName
        if (savedName != null) {
            if (savedName !in loadedNames) {
                // Never forget the saved wallet or replace it with another one because loading
                // failed: a transient Core lock or a busy wallet must not look like a fresh
                // install. Leave the saved name and every wallet file exactly where they are.
                try {
                    guardStorage("Opening the saved wallet '$savedName'") {
                        node.rpcCall(
                            "loadwallet",
                            org.json.JSONArray().put(savedName),
                            readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                        )
                    }
                } catch (t: Throwable) {
                    Log.e("NodeController", "Saved wallet could not be opened: $savedName", t)
                    logDiagnostic("restoreWallet", "saved wallet could not be opened: $savedName", t)
                    reportStorageOrThrow(t, "Opening the saved wallet '$savedName'")
                    throw IllegalStateException(
                        "Saved wallet '$savedName' could not be opened. Your wallet files were not changed; restart the node to try again.",
                        t
                    )
                }
            }
            clearFirstWalletName(network)
            return
        }

        chooseWalletName(loadedNames)?.let { name ->
            setActiveWalletName(name, network)
            clearFirstWalletName(network)
            return
        }

        // Reuse a wallet left on disk before creating a new one; never silently replace it.
        val walletDirectory = guardStorage("Listing wallet directories") {
            node.rpcCall("listwalletdir")
        }.optJSONArray("wallets")
        val directoryNames = buildList {
            if (walletDirectory != null) {
                for (i in 0 until walletDirectory.length()) {
                    val name = walletDirectory.optJSONObject(i)?.optString("name").orEmpty()
                    if (name.isNotBlank()) add(name)
                }
            }
        }
        chooseWalletName(directoryNames)?.let { name ->
            guardStorage("Opening the only wallet on disk") {
                node.rpcCall(
                    "loadwallet",
                    org.json.JSONArray().put(name),
                    readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                )
            }
            setActiveWalletName(name, network)
            clearFirstWalletName(network)
            return
        }

        // Only a truly empty wallet directory gets a new wallet. The setup screen may have asked
        // the user for the name first, so it is used here instead of the default one.
        val newWalletName = firstWalletName(network)
            ?.let { raw -> runCatching { validateWalletName(raw) }.getOrNull() }
            ?: DEFAULT_WALLET_NAME
        guardStorage("Creating a new wallet") {
            node.rpcCall("createwallet", org.json.JSONArray().put(newWalletName))
        }
        // The name is used once: a later empty start asks again instead of reusing a stale one.
        clearFirstWalletName(network)
        setActiveWalletName(newWalletName, network)
        } catch (t: Throwable) {
            Log.e("NodeController", "restoreWallet failed", t)
            logDiagnostic("restoreWallet", "failed", t)
            throw t
        }
    }

    /**
     * True before the first wallet on this network has a name and no wallet exists on disk, so the
     * setup screen asks for one before the node creates the wallet.
     */
    fun needsFirstWalletName(): Boolean {
        val scope = activeScope()
        return needsFirstWalletName(scope.network, scope.walletName)
    }

    private fun needsFirstWalletName(network: Network, walletName: String?): Boolean {
        val saved = prefs.getString(walletNameKey(network), null)?.trim().orEmpty()
        return saved.isEmpty() && walletName.isNullOrBlank() && !hasWalletOnDisk(network)
    }

    /**
     * True when [network] already has a wallet under the directory Core uses for wallets. A fresh
     * network has none, so setup asks for the first wallet name; an existing wallet is reused.
     */
    private fun hasWalletOnDisk(network: Network): Boolean {
        val base = RuntimeBackend.walletBaseDirectory(dataDir, network)
        val dedicated = File(base, "wallets").isDirectory
        val walletDir = if (dedicated) File(base, "wallets") else base
        val entries = runCatching { walletDir.listFiles() }.getOrNull() ?: return false
        return entries.any { entry ->
            when {
                entry.isDirectory ->
                    dedicated || (
                        !BackupStagingCleanup.isMigrationWorkspaceName(entry.name) &&
                            File(entry, "wallet.dat").isFile
                        )
                entry.isFile -> dedicated || isWalletFile(entry)
                else -> false
            }
        }
    }

    /** A top-level file that Core could list as a wallet in its data directory. */
    private fun isWalletFile(file: File): Boolean {
        val name = file.name
        if (name == "wallet.dat") return true
        if (name in NON_WALLET_DATA_FILES) return false
        if (name.startsWith("backup-") && name.endsWith(".dat")) return false
        if (name.endsWith(".dat")) return true
        return hasBdbWalletMagic(file)
    }

    /** Core's Berkeley DB B-tree magic at offset 12, used for legacy top-level wallet files. */
    private fun hasBdbWalletMagic(file: File): Boolean {
        if (file.length() < 4096L) return false
        val magic = ByteArray(4)
        return runCatching {
            val read = java.io.RandomAccessFile(file, "r").use { input ->
                input.seek(12L)
                input.read(magic) == magic.size
            }
            if (!read) return@runCatching false
            val data = (magic[0].toInt() and 0xFF) or
                ((magic[1].toInt() and 0xFF) shl 8) or
                ((magic[2].toInt() and 0xFF) shl 16) or
                ((magic[3].toInt() and 0xFF) shl 24)
            data == 0x00053162 || data == 0x62310500
        }.getOrDefault(false)
    }

    /** The stored setup name belongs to a new wallet only; an existing wallet must not keep it. */
    private fun clearFirstWalletName(network: Network) {
        runCatching {
            prefs.edit()
                .remove(firstWalletNameKey(network))
                .remove(KEY_FIRST_WALLET_NAME)
                .apply()
        }
    }

    /**
     * Stores the name for the wallet the next start creates in an empty wallet directory. The name
     * is scoped to the active network and checked here, so a bad one never reaches Core.
     */
    fun setFirstWalletName(name: String, network: Network = activeScope().network) {
        val walletName = validateWalletName(name)
        requirePrefsCommit(
            prefs.edit()
                .remove(KEY_FIRST_WALLET_NAME)
                .putString(firstWalletNameKey(network), walletName)
                .commit(),
            "Saving the wallet name"
        )
    }

    /** The name the setup screen chose for [network], or null when it did not ask. */
    private fun firstWalletName(network: Network): String? =
        prefs.getString(firstWalletNameKey(network), null)?.trim()?.takeIf { it.isNotEmpty() }

    /** Prefer the app's own wallet name when several wallet files exist; never pick an empty one. */
    internal fun chooseWalletName(names: List<String>): String? =
        names.firstOrNull { it == DEFAULT_WALLET_NAME } ?: names.firstOrNull { it.isNotBlank() }

    private fun setActiveWalletName(name: String, network: Network = activeScope().network) {
        requirePrefsCommit(
            prefs.edit().putString(walletNameKey(network), name).commit(),
            "Saving the active wallet"
        )
        // A successful active-wallet switch supersedes any legacy-owner override left by a
        // previous failed cleanup, so it cannot keep pointing at a stale wallet.
        runCatching { prefs.edit().remove(KEY_LEGACY_OWNER).commit() }
        if (applyActiveWalletName(name, network)) {
            // The active wallet is already saved and switched. A reminder read failure must not
            // look like a failed switch.
            runCatching { refreshBackupReminder() }
                .onFailure { Log.w("NodeController", "Could not refresh backup reminder after switching to '$name'", it) }
        }
    }

    /** Updates the in-memory active wallet after its saved name was committed. */
    private fun applyActiveWalletName(name: String, network: Network): Boolean =
        synchronized(scopeLock) {
            if (activeNetwork != network) {
                false
            } else {
                activeWalletName = name
                _activeWallet.value = name
                true
            }
        }

    private suspend fun poll(b: RuntimeBackend) {
        var failures = 0
        var lastPaymentCheckMillis = 0L
        // Keep the last few block samples so the displayed rate is an average instead of one
        // three-second jump, which is what made 5-10 blocks/s flip to 100 blocks/s.
        val speedSamples = mutableListOf<Pair<Long, Long>>()
        while (scope.coroutineContext.isActive && backend === b) {
            // A device rooted while the node runs must stop the node, not only hide the screen.
            // File paths are checked on every poll; the expensive package scan is throttled.
            if (rootBlocked || RootCheck.isRootedForPoll(appContext)) {
                blockForRootedDevice()
                return
            }
            // A wallet or send-path write already reported a storage failure: stop the poll before
            // a healthy status answer can overwrite the ERROR state or drive more writes.
            failOnRecordedStorageFailure()
            // A stop request wins: keep the last counters on screen but never flip the status back
            // to SYNCING or READY while the service is on its way out.
            if (_state.value.status == Status.STOPPING) {
                delay(500)
                continue
            }
            val info = try {
                b.status()
            } catch (t: Throwable) {
                Log.e("NodeController", "status RPC failed (attempt $failures)", t)
                logDiagnostic("poll", "status RPC failed (attempt $failures)", t)
                // A full disk or a failed database write is not a transient RPC hiccup: retrying
                // twenty times only delays the report and risks further damage. Surface it now.
                reportStorageOrThrow(t, "Synchronizing")
                failures++
                if (failures >= 20) throw t
                delay(1000)
                continue
            }
            failOnRecordedStorageFailure()
            failures = 0
            logDiagnostic("poll", "blocks=${info.blocks} headers=${info.headers} peers=${info.peers} ibd=${info.ibd}")
            val ready = info.headers > 0 && info.blocks >= info.headers && !info.ibd
            val sampleAtMillis = SystemClock.elapsedRealtime()
            speedSamples += info.blocks to sampleAtMillis
            while (speedSamples.size > 5) speedSamples.removeAt(0)
            val blocksPerSecond = if (ready) 0.0 else SyncSpeed.blocksPerSecond(speedSamples)
            if (BuildConfig.DEBUG) runCatching {
                Log.d("NodeController", "syncSpeed blocks/s=$blocksPerSecond blocks=${info.blocks} headers=${info.headers} peers=${info.peers}")
            }
            explainZeroPeersOnce(info)
            _state.value = State(
                status = if (ready) Status.READY else Status.SYNCING,
                blocks = info.blocks,
                headers = info.headers,
                peers = info.peers,
                initialBlockDownload = info.ibd,
                syncPercent = if (ready) 100 else SyncProgress.percent(info.blocks, info.headers),
                message = syncMessage(info, ready),
                // A probe answer belongs to the zero-peer stretch it was measured in.
                peerProbe = if (info.peers == 0) zeroPeerProbe else null,
                blocksPerSecond = blocksPerSecond
            )
            if (ready && System.currentTimeMillis() - lastPaymentCheckMillis >= PAYMENT_CHECK_INTERVAL_MILLIS) {
                lastPaymentCheckMillis = System.currentTimeMillis()
                checkNewPaymentsDuringSync(b)
            }
            delay(2000)
        }
    }

    private suspend fun checkNewPaymentsDuringSync(b: RuntimeBackend) {
        try {
            checkNewPayments(b)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("NodeController", "payment notification check failed", t)
            logDiagnostic("poll", "payment notification check failed", t)
            reportStorageOrThrow(t, "Checking for new payments")
        }
    }

    /** Scans the active wallet for newly received or sent payments while the node runs. */
    internal suspend fun checkNewPayments(b: RuntimeBackend) {
        val scope = activeScope()
        val network = scope.network
        val wallet = scope.walletName ?: return
        guardStorage("Checking for new payments") {
            val txs = WalletRpc(b, wallet).transactions(50)
            guardStorage("Saving payment notification state") {
                PaymentNotifier.observe(appContext, txs, notificationScope(network, wallet))
            }
        }
    }

    /** Notification scope: one network and one wallet, so notification state never mixes. */
    private fun notificationScope(network: Network, walletName: String?): String =
        "${network.name}:${walletName?.trim().orEmpty().ifEmpty { "default" }}"

    /**
     * The one saved peer the automatic zero-peer probe tests.
     *
     * The field takes a list, and this probe runs in the background without the user asking, so it
     * must not spend one connect timeout per entry: Node Status tests the whole list on demand. A
     * value that no longer validates is still returned as typed, so the report can say why it
     * fails instead of the probe having nothing to test.
     */
    internal fun firstPeerForProbe(raw: String?): String? =
        TestnetPeer.peersOrEmpty(raw).firstOrNull() ?: raw?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Probes the peers this run was given, once, when it has sat at zero peers long enough for that
     * to be the answer rather than a slow start. A node with no peer downloads nothing, and only a
     * probe can say whether that is DNS, a refused port, or an address that never answers — which
     * is the thing the user needs to know, whether or not they open Node Status.
     *
     * Only the first saved peer is tested here, so a list of eight cannot hold the background for
     * eight timeouts; the bundled seeds are probed at the same time, so this stays about one
     * connect timeout. The full list is what the button on Node Status tests.
     */
    private fun explainZeroPeersOnce(info: RuntimeBackend.NodeInfo) {
        if (info.peers > 0) {
            zeroPeerSinceMillis = null
            zeroPeerProbe = null
            return
        }
        val now = System.currentTimeMillis()
        val since = zeroPeerSinceMillis ?: now.also { zeroPeerSinceMillis = it }
        if (peerProbeLogged || now - since < NO_PEER_PROBE_DELAY_MILLIS) return
        peerProbeLogged = true
        scope.launch {
            val answer = runCatching { SeedConnectionSelfTest.probe(activeNetwork, firstPeerForProbe(peer())) }
            answer.onSuccess { result -> logDiagnostic("SeedSelfTest", SeedConnectionSelfTest.report(result)) }
                .onFailure { failure -> logDiagnostic("SeedSelfTest", "automatic peer probe failed", failure) }
            // Shown on Node Status without the user pressing anything, so it is written to the state
            // as well as the log. A run that started another one has already replaced the state.
            zeroPeerProbe = answer.fold(
                onSuccess = { SeedConnectionSelfTest.summary(it) },
                onFailure = { "Automatic connection test failed: ${it.message ?: "unknown error"}" }
            )
            _state.value = _state.value.copy(peerProbe = zeroPeerProbe)
        }
    }

    private fun node(): RuntimeBackend {
        requireNotRootBlocked()
        return backend ?: error("Full Mode node is not running")
    }

    /** Throws when root was detected, so no wallet operation can proceed. */
    private fun requireNotRootBlocked() {
        if (rootBlocked) error("Stohn Wallet does not run on a rooted device")
    }
    private fun walletRpc(): WalletRpc = WalletRpc(node(), activeScope().walletName)

    private fun storageDetail(t: Throwable): String {
        var detail: String? = null
        var current: Throwable? = t
        while (current != null) {
            current.message?.trim()?.takeIf { it.isNotEmpty() }?.let { detail = it }
            current = current.cause
        }
        return detail ?: t.javaClass.simpleName
    }

    /** Reports a storage failure and returns the error the caller must throw. */
    private fun reportStorageFailure(t: Throwable, action: String): StorageFailureException {
        if (t is StorageFailureException) {
            recordStorageFailure(t)
            return t
        }
        val failure = StorageFailureException(
            "$action failed because storage is full or the wallet database could not be written: ${storageDetail(t)}",
            t
        )
        recordStorageFailure(failure)
        return failure
    }

    private fun recordStorageFailure(failure: StorageFailureException) {
        storageFailure = failure
        runningSinceMillis = null
        logDiagnostic("storageFailure", failure.message.orEmpty(), failure.cause ?: failure)
        _state.value = State(status = Status.ERROR, message = failure.message.orEmpty())
    }

    /**
     * Debug hook: force the node into the storage-failure ERROR state even when Core keeps
     * answering status RPCs, so device validation can exercise the S11 recovery path and the
     * "status succeeds while chain writes fail" gap without a full disk. Debug builds only.
     */
    internal fun forceStorageFailureForDebug(message: String = "Debug: forced storage failure") {
        recordStorageFailure(StorageFailureException(message))
    }

    private fun failOnRecordedStorageFailure() {
        storageFailure?.let { throw it }
    }

    private fun requirePrefsCommit(saved: Boolean, action: String) {
        if (!saved) throw StorageFailureException("$action; storage may be full. Try again")
    }

    private fun reportStorageOrThrow(t: Throwable, action: String) {
        if (t.reportsStorageFailure()) throw reportStorageFailure(t, action)
    }

    private suspend fun <T> guardStorage(action: String, block: suspend () -> T): T =
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            reportStorageOrThrow(t, action)
            throw t
        }

    suspend fun walletInfo(): WalletRpc.WalletInfoSnapshot = walletMutex.withLock {
        guardStorage("Reading wallet information") { walletRpc().walletInfo() }
    }
    suspend fun newAddress(): String = walletMutex.withLock {
        guardStorage("Creating a receiving address") { walletRpc().newAddress() }
    }

    /**
     * The saved receiving address list for the active wallet, newest last.
     *
     * The first call creates one address. A later call returns the same list unless [regenerate]
     * is true, which creates a new address and keeps every earlier address in the list and wallet.
     */
    suspend fun receiveAddresses(regenerate: Boolean = false): List<ReceiveAddressSummary> =
        walletMutex.withLock {
            guardStorage("Loading receiving addresses") {
                val book = receiveAddressBook()
                val rpc = walletRpc()
                // Bring addresses made before this list existed into it, without change addresses.
                val existing = try {
                    rpc.receivingAddresses()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Loading receiving addresses")
                    emptyList()
                }
                val recordedBefore = book.all()
                val needsNewAddress = regenerate || (recordedBefore.isEmpty() && existing.isEmpty())
                // Create the wallet address before saving the app-side list, so a failed wallet
                // write leaves the saved receiving addresses unchanged.
                val newAddress = if (needsNewAddress) {
                    guardStorage("Creating a receiving address") { rpc.newAddress() }
                } else {
                    null
                }
                if (existing.isNotEmpty()) book.prepend(existing)
                if (newAddress != null) book.add(newAddress)
                val recorded = book.all()
                val received = try {
                    rpc.receivedByAddress()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Loading receiving addresses")
                    emptyMap()
                }
                recorded.mapIndexed { index, entry ->
                    ReceiveAddressSummary(
                        address = entry.address,
                        receivedSatoshis = received[entry.address] ?: 0L,
                        current = index == recorded.lastIndex
                    )
                }
            }
        }

    private fun receiveAddressBook(): ReceiveAddressBook {
        val scope = activeScope()
        return ReceiveAddressBook(
            prefs,
            ReceiveAddressBook.key(scope.network.name, scope.walletName ?: error("Wallet is still loading"))
        )
    }
    override suspend fun estimateFee(
        address: String,
        amountSatoshis: Long,
        subtractFeeFromAmount: Boolean,
        confTarget: Int?,
        inputs: List<WalletRpc.Utxo>,
        feeRateSatPerKb: Long?
    ): WalletRpc.FeeEstimate =
        walletMutex.withLock {
            guardStorage("Estimating the payment fee") {
                walletRpc().estimateFee(address, amountSatoshis, subtractFeeFromAmount, confTarget, inputs, feeRateSatPerKb)
            }
        }

    override suspend fun prepareFeeBump(
        txid: String,
        feeRateSatPerKb: Long?,
        passphrase: CharArray?
    ): WalletRpc.FeeBumpQuote {
        val secret = passphrase?.takeIf { it.isNotEmpty() }
        try {
            return walletMutex.withLock {
                val rpc = walletRpc()
                val wallet = guardStorage("Checking the wallet before increasing the fee") { rpc.walletInfo() }
                if (wallet.encrypted && secret == null) {
                    error("Wallet passkey is required to increase the fee")
                }
                // Core requires an unlocked wallet for psbtbumpfee on an encrypted wallet.
                val attemptSecret = if (wallet.encrypted) secret?.copyOf() else null
                try {
                    if (attemptSecret != null) {
                        guardStorage("Unlocking the wallet for the fee quote") { rpc.unlock(attemptSecret) }
                        attemptSecret.fill('\u0000')
                    }
                    guardStorage("Checking the higher fee") { rpc.prepareFeeBump(txid, feeRateSatPerKb) }
                } finally {
                    attemptSecret?.fill('\u0000')
                    if (attemptSecret != null) {
                        lockAfterSecretUse(rpc)
                    }
                }
            }
        } finally {
            secret?.fill('\u0000')
        }
    }

    /**
     * Signs and broadcasts a fee-bump replacement with the same pending-intent guarantee as an
     * ordinary send: the replacement record names both the original and replacement txids and is
     * committed before the broadcast. A definite success or refusal settles it; an unknown
     * outcome, a cancellation or process death leaves it blocking until the wallet reports either
     * side of the replacement.
     */
    override suspend fun sendFeeBump(quote: WalletRpc.FeeBumpQuote, passphrase: CharArray?): String =
        sendMutex.withLock {
            val secret = passphrase?.takeIf { it.isNotEmpty() }
            var intent: PendingSend? = null
            val scope = activeScope()
            val network = scope.network
            val walletName = scope.walletName
            val store = pendingStore(network, walletName)
            try {
                if (store.isCorrupt()) throw PendingSendStateCorruptException()
                val unresolved = pendingSendsFor(store, walletName)
                // The transaction being replaced may already have a pending record. Any other
                // unresolved payment still blocks the replacement, just as it blocks a new send.
                val blocking = unresolved.filterNot { it.txid == quote.txid }
                if (blocking.isNotEmpty()) throw PendingSendUnresolvedException(blocking)
                val txid = walletMutex.withLock {
                    val rpc = WalletRpc(node(), walletName)
                    val wallet = guardStorage("Checking the wallet before increasing the fee") { rpc.walletInfo() }
                    if (wallet.encrypted && secret == null) {
                        error("Wallet passkey is required to increase the fee")
                    }
                    val original = guardStorage("Reading the original transaction") { rpc.transaction(quote.txid) }
                        ?: error("The original transaction could not be found in this wallet")
                    val recipient = original.address.trim()
                    val recipientSatoshis = kotlin.math.abs(original.amountSatoshis)
                    require(recipient.isNotEmpty()) { "The original payment has no recipient to record" }
                    require(recipientSatoshis > 0L) { "The original payment has no amount to record" }
                    val attemptSecret = secret?.copyOf()
                    try {
                        if (attemptSecret != null) {
                            guardStorage("Unlocking the wallet for fee increase") { rpc.unlock(attemptSecret) }
                            attemptSecret.fill('\u0000')
                        }
                        val hex = guardStorage("Signing the replacement transaction") { rpc.finalizeFeeBump(quote) }
                        val replacementTxid = try {
                            WalletRpc.transactionIdOf(hex)
                        } catch (t: Throwable) {
                            throw IllegalStateException("Core returned an invalid replacement transaction", t)
                        }
                        val pending = PendingSend(
                            recipient = recipient,
                            recipientSatoshis = recipientSatoshis,
                            feeSatoshis = quote.newFeeSatoshis,
                            createdAtMillis = System.currentTimeMillis(),
                            createdAtElapsedRealtime = SystemClock.elapsedRealtime(),
                            txid = replacementTxid,
                            replacesTxid = quote.txid
                        )
                        // Written before the broadcast on purpose: a lost reply or process death
                        // must leave the original/replacement relationship on disk.
                        try {
                            store.recordReplacement(pending)
                        } catch (t: Throwable) {
                            if (t.reportsStorageFailure()) {
                                throw reportStorageFailure(t, "Saving the pending payment record")
                            }
                            throw t
                        }
                        intent = pending
                        val sent = rpc.broadcastHex(hex)
                        sent.ifBlank { replacementTxid }
                    } finally {
                        attemptSecret?.fill('\u0000')
                        if (attemptSecret != null) {
                            lockAfterSecretUse(rpc)
                        }
                    }
                }
                // Definite success: the wallet will list the replacement, so the record has done
                // its job. The record stays on an unknown outcome or cancellation.
                intent?.let { pending ->
                    runCatching { store.remove(pending) }
                        .onFailure { Log.w("NodeController", "pending fee-bump removal failed after success", it) }
                }
                txid
            } catch (t: Throwable) {
                val storage = t.reportsStorageFailure()
                // Core already holding the replacement means it is on the network.
                if (t.isPaymentAlreadyKnown()) {
                    val settled = intent?.txid.orEmpty()
                    intent?.let { pending ->
                        runCatching { store.remove(pending) }
                            .onFailure { Log.w("NodeController", "pending fee-bump removal failed after already known", it) }
                    }
                    if (settled.isNotBlank()) return@withLock settled
                }
                if (storage) {
                    if (t is StorageFailureException) throw t
                    val reported = reportStorageFailure(t, "Sending the replacement payment")
                    if (t.isAmbiguousBroadcast()) throw t
                    intent?.let { pending ->
                        runCatching { store.remove(pending) }
                            .onFailure { Log.w("NodeController", "pending fee-bump removal failed after storage refusal", it) }
                    }
                    throw reported
                }
                if (!t.isAmbiguousBroadcast() && t !is CancellationException) {
                    intent?.let { pending ->
                        runCatching { store.remove(pending) }
                            .onFailure { Log.w("NodeController", "pending fee-bump removal failed after refusal", it) }
                    }
                }
                throw t
            } finally {
                secret?.fill('\u0000')
            }
        }

    /**
     * Asks Core to lock the wallet after a signature, even when the operation was cancelled, and
     * records a failed lock instead of swallowing it. The result is kept; an unlocked Core wallet
     * could sign without a fresh passphrase, so the warning stays visible to the user.
     */
    private suspend fun lockAfterSecretUse(rpc: WalletRpc) {
        val locked = withContext(NonCancellable) { lockAndConfirm(rpc) }
        if (locked) {
            clearLockWarning()
        } else {
            // The operation is already done, so restarting Core here would tear down the node
            // mid-flight for a lock that Core's own unlock timeout already covers. Warn instead
            // and leave the node running; the user can lock or restart from Node Status.
            val message = "Core did not confirm the wallet lock after sending. " +
                "Lock the wallet manually or restart the node."
            _lockWarning.value = message
            Log.w("NodeController", message)
        }
    }

    /**
     * Unlocks, then signs and broadcasts the exact funded transaction the user confirmed.
     *
     * Deliberately not retried. A failed unlock is safe to repeat, but a failed broadcast is not:
     * Core can accept `sendrawtransaction` and lose the reply, and a second attempt would create a
     * second payment. A timeout is not proof that the first payment failed, so the caller has to
     * resolve the outcome before sending again.
     */
    /**
     * Sends one payment, and never lets a second one out while an earlier outcome is unknown.
     *
     * The intent is written before the broadcast: a process killed in the middle of the RPC still
     * leaves the payment visible, so the next visit cannot send it a second time. A definite
     * success or a refusal settles the record; an unknown outcome and a cancellation leave it in
     * place. A payment the wallet now lists is dropped by [pendingSends] before this check, so the
     * block lifts by itself once the earlier payment shows up. Nothing is retried here.
     *
     * An unencrypted wallet is allowed to send, but only after the screen shows a clear warning:
     * the wallet file stays unencrypted, so anyone who gets it can read its keys. The controller
     * does not refuse the send on that ground alone.
     */
    override suspend fun send(estimate: WalletRpc.FeeEstimate, passphrase: CharArray?): String =
        sendMutex.withLock {
            val secret = passphrase?.takeIf { it.isNotEmpty() }
            var intent: PendingSend? = null
            // Keep the network, wallet and pending records together for the whole send, so a
            // switch cannot make one wallet's record gate or settle another wallet.
            val scope = activeScope()
            val network = scope.network
            val walletName = scope.walletName
            val store = pendingStore(network, walletName)
            try {
                // A damaged record may describe a payment whose outcome is unknown, so nothing may be
                // sent while it cannot be read. Checked before the unresolved list, which cannot see it.
                if (store.isCorrupt()) throw PendingSendStateCorruptException()
                // Checked in the controller, not only on the screen: a double tap or a second caller
                // must hit the same wall, and the wallet's own state decides, not a button's render.
                val unresolved = pendingSendsFor(store, walletName)
                if (unresolved.isNotEmpty()) throw PendingSendUnresolvedException(unresolved)
                require(estimate.address.isNotBlank()) { "No recipient to record; estimate the fee again" }
                val txid = walletMutex.withLock {
                    val rpc = WalletRpc(node(), walletName)
                    val wallet = guardStorage("Checking the wallet before sending") { rpc.walletInfo() }
                    // An unencrypted wallet may still send; the screen shows a clear warning about
                    // the unencrypted file. Core needs no passkey to sign in that case.
                    // WalletRpc.unlock wipes the array it is given, so it gets its own copy.
                    val attemptSecret = secret?.copyOf()
                    try {
                        if (attemptSecret != null) {
                            guardStorage("Unlocking the wallet for sending") { rpc.unlock(attemptSecret) }
                        }
                        // Finalize first: the bytes give the exact txid, so the record can name the
                        // transaction even when Core never confirms the broadcast.
                        val hex = guardStorage("Signing the transaction") { rpc.finalize(estimate) }
                        val pending = PendingSend(
                            recipient = estimate.address,
                            recipientSatoshis = estimate.recipientSatoshis,
                            feeSatoshis = estimate.feeSatoshis,
                            createdAtMillis = System.currentTimeMillis(),
                            createdAtElapsedRealtime = SystemClock.elapsedRealtime(),
                            txid = WalletRpc.transactionIdOf(hex)
                        )
                        // Written before the broadcast on purpose: the gap between sending and
                        // recording is where a process death would lose the only evidence that
                        // money may have moved.
                        try {
                            store.record(pending)
                        } catch (t: Throwable) {
                            if (t.reportsStorageFailure()) {
                                throw reportStorageFailure(t, "Saving the pending payment record")
                            }
                            throw t
                        }
                        intent = pending
                        val sent = rpc.broadcastHex(hex)
                        // A spend is when a stale backup starts losing real money, so count it. The
                        // payment has already gone out, so a bookkeeping failure must never turn
                        // this success into an error the screen calls a failed send.
                        runCatching { recordSend(network, walletName) }
                            .onFailure { failure ->
                                Log.w("NodeController", "send bookkeeping failed after payment", failure)
                                logDiagnostic("send", "send bookkeeping failed after payment", failure)
                            }
                        sent
                    } finally {
                        if (attemptSecret != null) {
                            lockAfterSecretUse(rpc)
                        }
                    }
                }
                // Definite success: the wallet will list it, so the record has done its job.
                intent?.let { pending ->
                    runCatching { store.remove(pending) }
                        .onFailure { Log.w("NodeController", "pending send removal failed after success", it) }
                }
                runCatching {
                    PaymentNotifier.notifySent(
                        appContext,
                        txid,
                        estimate.recipientSatoshis,
                        estimate.address,
                        notificationScope(network, walletName)
                    )
                }.onFailure { failure ->
                    Log.w("NodeController", "sent notification failed", failure)
                    logDiagnostic("send", "sent notification failed", failure)
                }
                txid
            } catch (t: Throwable) {
                val storage = t.reportsStorageFailure()
                // Core already holding the transaction still means the payment succeeded.
                if (t.isPaymentAlreadyKnown()) {
                    intent?.takeIf { it.txid.isNotBlank() }?.let { settled ->
                        runCatching {
                            PaymentNotifier.notifySent(
                                appContext,
                                settled.txid,
                                estimate.recipientSatoshis,
                                estimate.address,
                                notificationScope(network, walletName)
                            )
                        }.onFailure { failure ->
                            Log.w("NodeController", "already-known notification failed", failure)
                            logDiagnostic("send", "already-known notification failed", failure)
                        }
                    }
                }
                if (storage) {
                    // The app-side guards already reported and wrapped their own failures; a
                    // storage error from a Core RPC or stream is reported here. The wallet files
                    // and saved records are never rewritten to work around a full disk.
                    if (t is StorageFailureException) throw t
                    val reported = reportStorageFailure(t, "Sending the payment")
                    if (t.isAmbiguousBroadcast()) throw t
                    // A definite refusal means nothing was broadcast, so settle the record.
                    intent?.let { pending ->
                        runCatching { store.remove(pending) }
                            .onFailure { Log.w("NodeController", "pending send removal failed after storage refusal", it) }
                    }
                    throw reported
                }
                // The chain is checked, not the top exception: a wrapped unknown outcome is still
                // one. A refusal or a success is settled. An unknown outcome and a cancellation are
                // not: Core may have accepted the payment, so the record stays and blocks the next
                // send.
                if (!t.isAmbiguousBroadcast() && t !is CancellationException) {
                    intent?.let { pending ->
                        runCatching { store.remove(pending) }
                            .onFailure { Log.w("NodeController", "pending send removal failed after refusal", it) }
                    }
                }
                throw t
            } finally {
                // One wipe for the caller-owned copy.
                secret?.fill('\u0000')
            }
        }

    /**
     * Pending payments, after dropping the ones the wallet reports.
     *
     * A node that cannot answer leaves the live list untouched: nothing is cleared on a guess.
     * A record is never dropped by time alone, because a silent wallet does not prove that a
     * payment failed. The user can resolve a record by hand after checking Transactions.
     */
    override suspend fun pendingSends(): List<PendingSend> {
        val scope = activeScope()
        return pendingSendsFor(pendingStore(scope.network, scope.walletName), scope.walletName)
    }

    /** Pending sends for one wallet, after dropping the ones that wallet reports. */
    private suspend fun pendingSendsFor(store: PendingSendStore, walletName: String?): List<PendingSend> {
        val live = guardStorage("Loading pending payments") { store.live() }
        if (live.isEmpty()) return live
        val stillPending = try {
            walletMutex.withLock { reconcilePending(live, WalletRpc(node(), walletName)) }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Checking pending payments")
            return live
        }
        if (stillPending.size != live.size) {
            guardStorage("Updating pending payments") { store.keep(stillPending) }
        }
        return stillPending
    }

    /** Store fixed to one network and wallet, so a switch during a call cannot mix their records. */
    private fun pendingStore(network: RuntimeBackend.Network, walletName: String?): PendingSendStore =
        PendingSendStore(prefs, key = { pendingSendKey(network, walletName) })

    /**
     * Drops the records whose exact transaction Core reports. A record with a txid is looked up
     * by that txid, so a payment outside the latest 25 history entries still settles. Legacy
     * records without a txid fall back to the recent list. A failed lookup keeps the record.
     */
    private suspend fun reconcilePending(live: List<PendingSend>, rpc: WalletRpc): List<PendingSend> {
        val legacyTransactions = if (live.any { it.txid.isBlank() }) rpc.transactions() else null
        return live.filter { intent ->
            if (intent.txid.isNotBlank()) {
                val tx = rpc.transaction(intent.txid)
                // Keep the record only while Core does not list the transaction at all. Once Core
                // knows it (unconfirmed, confirmed, conflicted or abandoned) the outcome is known
                // and the record stops blocking: a conflicted or abandoned original was replaced
                // through RBF or cannot confirm, so it must not hold later sends forever.
                if (tx != null) {
                    false
                } else if (intent.replacesTxid.isNotBlank()) {
                    // A fee-bump record also names the transaction it replaces. Core marks that
                    // original conflicted or abandoned once the replacement takes its place, so
                    // the relationship still settles after a restart or reorg even when the
                    // replacement is no longer reported under its own txid.
                    val original = rpc.transaction(intent.replacesTxid)
                    original?.conflictedOrAbandoned != true
                } else {
                    true
                }
            } else {
                legacyTransactions == null ||
                    PendingSendReconciler.resolve(listOf(intent), legacyTransactions).isNotEmpty()
            }
        }
    }

    /**
     * Asks the wallet once more, then drops the one pending record the user named and confirmed.
     *
     * The record blocks a retry, so it may only be cleared by the user reading Transactions, never
     * by a failed lookup: a node that cannot answer must not make the app forget a payment. A
     * wallet that does answer settles the question both ways, because a payment it lists is
     * already dropped by the reconciler and one it does not list cannot be confirmed from here.
     * Other pending records are left alone: they stay until the user resolves each one.
     */
    override suspend fun resolvePendingSend(intent: PendingSend): List<PendingSend> {
        val scope = activeScope()
        val walletName = scope.walletName
        val store = pendingStore(scope.network, walletName)
        val live = guardStorage("Loading pending payments") { store.live() }
        if (live.isEmpty()) return emptyList()
        val resolved = try {
            walletMutex.withLock { reconcilePending(live, WalletRpc(node(), walletName)) }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Checking pending payments")
            // The check did not answer, so nothing is dropped.
            return live
        }
        // The check answered. Payments it now reports are settled, and the one the user confirmed
        // is resolved here; everything else stays pending.
        // Drop only the one record the user named, even when several share the same fields:
        // filterNot would forget every identical twin, the way the settled-intent removal does not.
        val index = resolved.indexOf(intent)
        val remaining = if (index >= 0) resolved.filterIndexed { i, _ -> i != index } else resolved
        guardStorage("Updating pending payments") { store.keep(remaining) }
        return remaining
    }

    /** True while the stored record of earlier payments cannot be read at all. */
    override fun isPendingSendsCorrupt(): Boolean =
        try {
            pendingSendStore.isCorrupt()
        } catch (t: Throwable) {
            if (!t.reportsStorageFailure()) throw t
            reportStorageFailure(t, "Reading the pending payment record")
            false
        }

    /**
     * Clears a damaged record after the user has checked Transactions and confirmed.
     *
     * A damaged record cannot be reconciled or named, because none of it decodes, so no lookup can
     * decide it: clearing is the user's decision. The wallet is still asked once more first, so a
     * node that cannot answer keeps the block instead of letting the keyboard alone decide. The
     * raw text is kept under its own key by the store, so nothing is silently thrown away.
     */
    override suspend fun discardCorruptPendingSends(): Boolean = sendMutex.withLock {
        val scope = activeScope()
        val walletName = scope.walletName
        val store = pendingStore(scope.network, walletName)
        if (!guardStorage("Reading the pending payment record") { store.isCorrupt() }) return@withLock false
        // Ask the wallet once more before clearing. Any successful wallet answer counts; the
        // exact list is not readable while the record is damaged, so only reachability is checked.
        val answered = try {
            walletMutex.withLock { WalletRpc(node(), walletName).transactions() }
            true
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Checking the wallet")
            false
        }
        if (!answered) return@withLock false
        // Report success only when the clear was committed to disk. A failed write leaves the
        // damaged record and the send gate in place.
        guardStorage("Clearing the damaged payment record") {
            store.discardCorrupt()
        }
    }

    /** Payments retired by older builds, kept until the user dismisses the warning. */
    override fun retiredSends(): List<PendingSend> =
        try {
            pendingSendStore.retired()
        } catch (t: Throwable) {
            if (!t.reportsStorageFailure()) throw t
            reportStorageFailure(t, "Reading retired pending payments")
            emptyList()
        }

    override fun dismissRetiredSends() {
        try {
            pendingSendStore.dismissRetired()
        } catch (t: Throwable) {
            if (!t.reportsStorageFailure()) throw t
            throw reportStorageFailure(t, "Saving dismissed pending payments")
        }
    }

    /** The stored intents, without asking the node: used by tests to see what a send recorded. */
    internal fun pendingSendIntents(): List<PendingSend> = pendingSendStore.all()

    suspend fun transactions(count: Int = 25): List<WalletRpc.WalletTransaction> =
        walletMutex.withLock {
            guardStorage("Reading transactions") { walletRpc().transactions(count) }
        }

    /** Peers Core is connected to, for the Node Status peer list. Node-level, so no wallet lock. */
    suspend fun peers(): List<WalletRpc.PeerInfo> {
        // A stopped node has no RPC to answer; degrade to an empty list instead of throwing.
        if (!_state.value.isRunning) return emptyList()
        return try {
            walletRpc().peerInfo()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            android.util.Log.w("NodeController", "peers() failed", t)
            emptyList()
        }
    }
    suspend fun unspent(): List<WalletRpc.Utxo> = walletMutex.withLock {
        guardStorage("Loading spendable coins") { walletRpc().unspent() }
    }
    suspend fun lockWallet() = walletMutex.withLock {
        if (!lockAndConfirm(walletRpc())) {
            val message = "Core did not confirm that the wallet is locked. Try again or restart the node."
            _lockWarning.value = message
            throw WalletLockException(message)
        }
        clearLockWarning()
    }

    /**
     * Asks Core to lock the wallet and checks the result in `getwalletinfo`. A `walletlock` reply
     * or timeout alone does not prove the key was dropped, so the answer is the unlock deadline;
     * an unencrypted wallet or an expired/zero deadline means locked. One retry covers a lost reply.
     */
    private suspend fun lockAndConfirm(rpc: WalletRpc): Boolean {
        repeat(2) { attempt ->
            try {
                rpc.lock()
                val info = rpc.walletInfo()
                val nowSeconds = System.currentTimeMillis() / 1_000L
                if (!info.encrypted || info.unlockedUntil <= nowSeconds) return true
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w("NodeController", "walletlock attempt ${attempt + 1} failed", t)
            }
        }
        return false
    }

    suspend fun setWalletPassphrase(newPassphrase: CharArray) = walletMutex.withLock {
        val b: RuntimeBackend
        try {
            b = node()
            guardStorage("Encrypting the wallet") { walletRpc().encrypt(newPassphrase) }
        } finally {
            newPassphrase.fill('\u0000')
        }
        restartForWalletChange(b, "Wallet encrypted. Core is restarting…")
    }

    suspend fun changeWalletPassphrase(oldPassphrase: CharArray, newPassphrase: CharArray) = walletMutex.withLock {
        try {
            val rpc = walletRpc()
            guardStorage("Changing the wallet passkey") { rpc.changePassphrase(oldPassphrase, newPassphrase) }
            // Lock the wallet so the old unlocked session cannot spend after the passkey change.
            // If Core does not confirm the lock, restart Core: the new process opens the wallet
            // locked, so the session that knew the old passkey cannot linger in memory.
            if (!lockAndConfirm(rpc)) {
                val message = "Passkey changed, but Core did not confirm the wallet lock. " +
                    "Restarting Core to lock the wallet."
                _lockWarning.value = message
                restartForWalletChange(node(), message)
                throw WalletLockException(message)
            }
            clearLockWarning()
        } finally {
            oldPassphrase.fill('\u0000')
            newPassphrase.fill('\u0000')
        }
    }

    private suspend fun restartCoreAfterWalletChange(b: RuntimeBackend, message: String) {
        startJob?.cancel()
        startJob = null
        backend = null
        // This run is being replaced; the next start records its own peers.
        forgetRunPeers()
        _state.value = State(status = Status.STARTING, message = message)
        runCatching { b.stop() }
        delay(1200)
        startCoreFromService()
    }

    suspend fun inspectWalletDat(source: File): WalletInfo = CoreWalletMigration(node()).inspect(source)

    suspend fun importWalletDat(source: File, destination: File): ImportResult =
    sendMutex.withLock {
        walletMutex.withLock {
            val result = guardStorage("Importing the wallet") {
                val imported = CoreWalletMigration(node()).import(source, destination)
                node().rpcCall(
                    "loadwallet",
                    org.json.JSONArray().put(destination.name),
                    readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                )
                imported
            }
            setActiveWalletName(destination.name)
            result
        }
    }

    /** Lists the wallets on the active network, active first, then by name. */
    suspend fun wallets(): List<WalletSummary> {
        requireNotRootBlocked()
        val scope = activeScope()
        val active = scope.walletName
        val b = backend
        return guardStorage("Listing wallets") {
            val loaded = if (b != null) loadedWalletNames(b) else emptySet()
            val onDisk = if (b != null) walletNamesOnDisk(b) else walletNamesOnDisk(scope.network)
            val names = (loaded + onDisk + listOfNotNull(active))
                .filter { it.isNotBlank() }
                .distinct()
                .sortedWith(compareBy<String> { it != active }.thenBy { it.lowercase() })
            names.map { name ->
                WalletSummary(name = name, loaded = name in loaded, active = name == active)
            }
        }
    }

    /**
     * Makes [name] the active wallet. Loads it into the running node first when it is only on disk,
     * and leaves the active wallet unchanged if the load fails.
     */
    suspend fun switchWallet(name: String) = withContext(Dispatchers.IO) {
        val walletName = name.trim()
        require(walletName.isNotEmpty()) { "Wallet name is required" }
        // Hold the send lock too, so the active wallet cannot change while a send is in flight.
        sendMutex.withLock {
            walletMutex.withLock {
                requireNotRootBlocked()
                val b = backend ?: error("Start the node before switching wallets")
                val loaded = guardStorage("Listing wallets") { loadedWalletNames(b) }
                if (walletName == activeScope().walletName && walletName in loaded) return@withLock
                if (walletName !in loaded) {
                    val onDisk = guardStorage("Listing wallets") { walletNamesOnDisk(b) }
                    check(walletName in onDisk) {
                        "Wallet '$walletName' was not found on this network"
                    }
                    guardStorage("Opening wallet '$walletName'") {
                        b.rpcCall(
                            "loadwallet",
                            org.json.JSONArray().put(walletName),
                            readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                        )
                    }
                }
                setActiveWalletName(walletName)
            }
        }
    }

    /** Creates a new wallet on the active network and makes it the active wallet. */
    suspend fun createWallet(name: String) = withContext(Dispatchers.IO) {
        val walletName = validateWalletName(name)
        sendMutex.withLock {
            walletMutex.withLock {
                requireNotRootBlocked()
                val b = backend ?: error("Start the node before creating a wallet")
                val network = activeScope().network
                val pendingKey = pendingWalletCreationKey(network)
                val pendingName = prefs.getString(pendingKey, null)?.trim()
                val loaded = guardStorage("Listing wallets") { loadedWalletNames(b) }
                val onDisk = guardStorage("Listing wallets") { walletNamesOnDisk(b) }
                val exists = walletName in loaded || walletName in onDisk
                val recovering = pendingName == walletName && exists
                check(exists.not() || recovering) { "A wallet named '$walletName' already exists" }

                if (!exists) {
                    // Record the attempt before Core changes the wallet directory, so a cancelled
                    // or failed activation can retry without stopping at "already exists".
                    requirePrefsCommit(
                        prefs.edit().putString(pendingKey, walletName).commit(),
                        "Saving the new wallet name"
                    )
                    guardStorage("Creating wallet '$walletName'") {
                        b.rpcCall(
                            "createwallet",
                            org.json.JSONArray().put(walletName),
                            readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                        )
                    }
                } else if (walletName !in loaded) {
                    // The previous attempt created the wallet but did not finish activation.
                    guardStorage("Opening wallet '$walletName'") {
                        b.rpcCall(
                            "loadwallet",
                            org.json.JSONArray().put(walletName),
                            readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                        )
                    }
                }
                setActiveWalletName(walletName, network)
                // The wallet is active now. A failed cleanup leaves an idempotent recovery marker;
                // it must not turn a completed activation into an error.
                runCatching { prefs.edit().remove(pendingKey).commit() }
            }
        }
    }

    /**
     * Closes [name] in the running node. The wallet file stays on disk. The active wallet cannot
     * be unloaded, so there is always one wallet the screen and the send path can use.
     */
    suspend fun unloadWallet(name: String) = withContext(Dispatchers.IO) {
        val walletName = name.trim()
        require(walletName.isNotEmpty()) { "Wallet name is required" }
        sendMutex.withLock {
            walletMutex.withLock {
                requireNotRootBlocked()
                val b = backend ?: error("Start the node before unloading a wallet")
                check(walletName != activeScope().walletName) {
                    "Switch to another wallet before unloading '$walletName'"
                }
                val loaded = guardStorage("Listing wallets") { loadedWalletNames(b) }
                check(walletName in loaded) { "Wallet '$walletName' is not loaded" }
                guardStorage("Unloading wallet '$walletName'") {
                    b.rpcCall(
                        "unloadwallet",
                        org.json.JSONArray().put(walletName),
                        readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                    )
                }
            }
        }
    }

    /** Builds a backend only for the offline wallet tool; it is never started or given an RPC port. */
    internal var createOfflineWalletRuntime: (RuntimeBackend.Network) -> RuntimeBackend =
        { network -> RuntimeBackendFactory.create(appContext, network = network) }

    /** The wallet database file for [walletName] in the layout Core actually uses. */
    private suspend fun walletDatFile(b: RuntimeBackend?, network: Network, walletName: String): File? {
        val coreOnDisk = if (b != null) runCatching { walletNamesOnDisk(b) }.getOrNull() else null
        val entry = runCatching { walletEntryPath(b?.dataDir ?: dataDir, network, walletName, coreOnDisk) }.getOrNull() ?: return null
        return when {
            entry.isDirectory -> File(entry, "wallet.dat").takeIf { it.isFile }
            entry.isFile -> entry
            else -> null
        }
    }

    /** Offline passkey check using the wallet file Core reports, or false when it cannot be read. */
    private suspend fun checkPassphraseOffline(
        b: RuntimeBackend?,
        network: Network,
        walletName: String,
        passphrase: CharArray
    ): Boolean {
        val runtime = b ?: createOfflineWalletRuntime(network)
        val source = walletDatFile(b, network, walletName) ?: return false
        return CoreWalletMigration(runtime).checkPassphrase(source, passphrase)
    }

    /**
     * True when the wallet [name] is encrypted, or null when it cannot be checked. A loaded
     * wallet uses Core's RPC answer; otherwise the wallet tool reads a copy of the file.
     */
    suspend fun walletIsEncrypted(name: String): Boolean? = withContext(Dispatchers.IO) {
        requireNotRootBlocked()
        val walletName = runCatching { validateWalletName(name) }.getOrNull() ?: return@withContext null
        val b = backend
        if (b != null) {
            val fromRpc = runCatching { WalletRpc(b, walletName).walletInfo().encrypted }.getOrNull()
            if (fromRpc != null) return@withContext fromRpc
        }
        val network = activeScope().network
        val runtime = b ?: createOfflineWalletRuntime(network)
        val source = walletDatFile(b, network, walletName) ?: return@withContext null
        runCatching { CoreWalletMigration(runtime).inspect(source).encrypted }.getOrNull()
    }

    /**
     * Checks the passkey of [name]. A loaded wallet uses a short Core unlock; otherwise the
     * wallet tool checks the encrypted master key without changing the live wallet.
     */
    suspend fun verifyWalletPassphrase(name: String, passphrase: CharArray): Boolean = walletMutex.withLock {
        try {
            requireNotRootBlocked()
            val walletName = validateWalletName(name)
            val b = backend
            if (b != null) {
                val rpc = WalletRpc(b, walletName)
                val info = runCatching { rpc.walletInfo() }.getOrNull()
                if (info != null) {
                    if (!info.encrypted) return@withLock true
                    return@withLock try {
                        guardStorage("Verifying the wallet passkey") { rpc.unlock(passphrase, seconds = 1) }
                        runCatching { rpc.lock() }
                        true
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Verifying the wallet passkey")
                        false
                    }
                }
            }
            val network = activeScope().network
            checkPassphraseOffline(b, network, walletName, passphrase)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    /**
     * Deletes [name] from the active network. A wallet with an unresolved pending payment record
     * is refused, so the evidence of an in-flight payment is not lost. A loaded wallet is unloaded
     * first, and deleting the active wallet switches to another wallet on the same network first
     * so one wallet stays active. App-side data for that wallet is removed too. The only wallet
     * cannot be deleted.
     */
    suspend fun deleteWallet(name: String): WalletDeleteResult = withContext(Dispatchers.IO) {
        val walletName = validateWalletName(name)
        sendMutex.withLock {
            walletMutex.withLock {
                requireNotRootBlocked()
                val b = backend
                val network = activeScope().network
                // Captured before any active-wallet switch below, because the legacy keys belong to
                // the wallet that was active before the switch.
                val legacyOwner = legacyOwnerScope(prefs)
                val loaded = if (b != null) guardStorage("Listing wallets") { loadedWalletNames(b) } else emptySet()
                val onDisk = if (b != null) {
                    guardStorage("Listing wallets") { walletNamesOnDisk(b) }
                } else {
                    walletNamesOnDisk(network)
                }
                check(walletName in loaded || walletName in onDisk || onDisk.any { File(it).name == walletName }) {
                    "Wallet '$walletName' was not found on this network"
                }
                check(unresolvedPendingSendsFor(b, network, walletName).isEmpty()) {
                    "Wallet '$walletName' has an unresolved pending payment. Check Transactions before you delete it."
                }
                // Pick and open the next wallet before touching the active wallet. A failure here
                // leaves the current active wallet unchanged.
                val wasActive = walletName == activeScope().walletName
                var next: String? = null
                var nextOpened = false
                if (wasActive) {
                    val candidates = (loaded + onDisk)
                        .filter { it != walletName && it.isNotBlank() }
                        .distinct()
                    val candidate = candidates.firstOrNull { it in loaded } ?: candidates.firstOrNull()
                    check(candidate != null) { "The only wallet on this network cannot be deleted" }
                    if (b != null && candidate !in loaded) {
                        guardStorage("Opening wallet '$candidate'") {
                            b.rpcCall(
                                "loadwallet",
                                org.json.JSONArray().put(candidate),
                                readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                            )
                        }
                        nextOpened = true
                    }
                    next = candidate
                }
                val wasLoaded = b != null && walletName in loaded
                var targetUnloaded = false
                try {
                    if (wasLoaded) {
                        guardStorage("Unloading wallet '$walletName'") {
                            b.rpcCall(
                                "unloadwallet",
                                org.json.JSONArray().put(walletName),
                                readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                            )
                        }
                        targetUnloaded = true
                    }
                    guardStorage("Deleting wallet '$walletName'") {
                        // Use the path Core reports as live when both layouts have wallets;
                        // never delete the first layout copy that happens to exist.
                        val target = walletEntryPath(
                            b?.dataDir ?: dataDir,
                            network,
                            walletName,
                            onDisk
                        )
                        check(target.exists()) { "The wallet file for '$walletName' was not found on this device" }
                        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
                        check(deleted && !target.exists()) {
                            "The wallet file for '$walletName' could not be deleted"
                        }
                    }
                } catch (t: Throwable) {
                    // The delete failed: restore the loaded wallets and keep the active wallet as it
                    // was, so no partial switch remains. A restore failure is reported in the result
                    // instead of being only logged.
                    val restoreWarnings = mutableListOf<String>()
                    if (targetUnloaded && b != null) {
                        runCatching {
                            b.rpcCall(
                                "loadwallet",
                                org.json.JSONArray().put(walletName),
                                readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                            )
                        }.onFailure {
                            Log.w("NodeController", "Could not reopen wallet '$walletName' after a failed delete", it)
                            restoreWarnings += "Could not reopen wallet '$walletName' after a failed delete: ${it.message ?: it}"
                        }
                    }
                    if (nextOpened && next != null && b != null) {
                        runCatching {
                            b.rpcCall(
                                "unloadwallet",
                                org.json.JSONArray().put(next),
                                readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
                            )
                        }.onFailure {
                            Log.w("NodeController", "Could not unload wallet '$next' after a failed delete", it)
                            restoreWarnings += "Could not unload wallet '$next' after a failed delete: ${it.message ?: it}"
                        }
                    }
                    return@withContext WalletDeleteResult(
                        walletName = walletName,
                        appDataCleared = false,
                        activeWalletSwitched = false,
                        deleted = false,
                        warning = restoreWarnings.joinToString("; ").ifBlank { t.message }
                    )
                }
                // The wallet file is gone. From here on the delete is a success, and cleanup
                // problems are warnings only.
                var appDataCleared = true
                try {
                    appDataCleared = forgetWalletData(network, walletName)
                } catch (t: Throwable) {
                    Log.w("NodeController", "Wallet '$walletName' was deleted, but app data cleanup failed", t)
                    appDataCleared = false
                }
                var activeWalletSwitched = true
                var legacyCleared = true
                if (wasActive && next != null) {
                    try {
                        // Store the next active wallet and remove the old shared keys in one commit,
                        // so the next wallet can never become legacy owner while old keys remain.
                        val editor = prefs.edit().putString(walletNameKey(network), next)
                        removeLegacyKeys(editor, network, walletName, legacyOwner)
                        val notificationsCleared = try {
                            clearLegacyNotifications(network, walletName, legacyOwner)
                        } catch (t: Throwable) {
                            Log.w("NodeController", "Wallet '$walletName' was deleted, but legacy notification cleanup failed", t)
                            false
                        }
                        legacyCleared = notificationsCleared
                        // Keep the old wallet as the legacy owner when notification cleanup fails, so
                        // the next wallet cannot inherit the old shared notification keys.
                        if (notificationsCleared) {
                            editor.remove(KEY_LEGACY_OWNER)
                        } else {
                            editor.putString(KEY_LEGACY_OWNER, legacyOwner)
                        }
                        requirePrefsCommit(editor.commit(), "Saving the active wallet")
                        activeWalletSwitched = applyActiveWalletName(next, network)
                        if (!activeWalletSwitched) {
                            // applyActiveWalletName returned false: the active network changed while
                            // the delete ran, so the new network's scope must not be overwritten.
                            // Revert the committed prefs for the network we operated on to the
                            // current in-memory active wallet, so prefs and state agree, and keep
                            // the switch reported as failed for the toast.
                            val currentInMemory = synchronized(scopeLock) { activeWalletName }
                            runCatching {
                                prefs.edit().putString(walletNameKey(network), currentInMemory).commit()
                            }.onFailure { Log.w("NodeController", "Could not revert the active wallet after a failed switch deleting '$walletName'", it) }
                        }
                        if (activeWalletSwitched) {
                            runCatching { refreshBackupReminder() }
                                .onFailure { Log.w("NodeController", "Could not refresh backup reminder after deleting '$walletName'", it) }
                        }
                    } catch (t: Throwable) {
                        Log.w("NodeController", "Wallet '$walletName' was deleted, but the active wallet switch failed", t)
                        activeWalletSwitched = false
                        legacyCleared = false
                    }
                } else {
                    try {
                        legacyCleared = clearLegacyWalletData(network, walletName, legacyOwner)
                    } catch (t: Throwable) {
                        Log.w("NodeController", "Wallet '$walletName' was deleted, but legacy data cleanup failed", t)
                        legacyCleared = false
                    }
                }
                appDataCleared = appDataCleared && legacyCleared
                // If the deleted wallet was the legacy owner and its cleanup succeeded, the override
                // is stale; remove it so no deleted wallet stays the legacy owner.
                if (legacyCleared && legacyOwner == "$network:$walletName" &&
                    prefs.getString(KEY_LEGACY_OWNER, null)?.trim() == legacyOwner
                ) {
                    runCatching { prefs.edit().remove(KEY_LEGACY_OWNER).commit() }
                }
                WalletDeleteResult(walletName, appDataCleared, activeWalletSwitched)
            }
        }
    }

    /** Pending sends for one wallet that Core does not yet report as settled; caller holds both locks. */
    private suspend fun unresolvedPendingSendsFor(
        b: RuntimeBackend?,
        network: Network,
        walletName: String
    ): List<PendingSend> {
        val store = pendingStore(network, walletName)
        check(!store.isCorrupt()) {
            "Wallet '$walletName' has a damaged pending payment record. Check Transactions before you delete it."
        }
        val live = guardStorage("Loading pending payments") { store.live() }
        if (live.isEmpty() || b == null) return live
        val stillPending = try {
            reconcilePending(live, WalletRpc(b, walletName))
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t.reportsStorageFailure()) throw reportStorageFailure(t, "Checking pending payments")
            return live
        }
        if (stillPending.size != live.size) {
            guardStorage("Updating pending payments") { store.keep(stillPending) }
        }
        return stillPending
    }

    /** Adds removal of the old shared keys to [editor] when [legacyOwner] owns them. */
    private fun removeLegacyKeys(
        editor: SharedPreferences.Editor,
        network: Network,
        walletName: String,
        legacyOwner: String
    ) {
        if (legacyOwner != "$network:$walletName") return
        val pendingKey = pendingSendKey(network, walletName)
        val pendingOwner = prefs.getString(PendingSendStore.OWNER_KEY, null)
        editor.remove(KEY_LAST_BACKUP_AT)
            .remove(KEY_SENDS_SINCE_BACKUP)
            .remove(LEGACY_KEY_CREATED_HEIGHT + walletName)
        if (pendingOwner == pendingKey || pendingOwner == null) {
            editor.remove(PendingSendStore.KEY)
                .remove(PendingSendStore.RETIRED_KEY)
                .remove(PendingSendStore.DAMAGED_KEY)
                .remove(PendingSendStore.OWNER_KEY)
        }
    }

    /** Clears the old shared notification keys when [legacyOwner] owns them. */
    private fun clearLegacyNotifications(network: Network, walletName: String, legacyOwner: String): Boolean {
        if (legacyOwner != "$network:$walletName") return true
        return appContext.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE).edit()
            .remove(PaymentNotifier.KEY_SEEN)
            .remove(PaymentNotifier.KEY_CONFIRMED)
            .commit()
    }

    /** Clears all old shared keys owned by [legacyOwner], when the deleted wallet is not active, so no active-wallet switch happens. */
    private fun clearLegacyWalletData(network: Network, walletName: String, legacyOwner: String): Boolean {
        val editor = prefs.edit()
        removeLegacyKeys(editor, network, walletName, legacyOwner)
        if (!editor.commit()) return false
        val notificationsCleared = clearLegacyNotifications(network, walletName, legacyOwner)
        // Once this cleanup succeeds, an override that pointed at the deleted wallet is stale.
        if (notificationsCleared && legacyOwner == "$network:$walletName" &&
            prefs.getString(KEY_LEGACY_OWNER, null)?.trim() == legacyOwner
        ) {
            runCatching { prefs.edit().remove(KEY_LEGACY_OWNER).commit() }
        }
        return notificationsCleared
    }

    /** Removes the app-side records and files of a deleted wallet; false when any cleanup failed. */
    private fun forgetWalletData(network: Network, walletName: String): Boolean {
        val scope = "$network:$walletName"
        val pendingKey = pendingSendKey(network, walletName)
        val editor = prefs.edit()
            .remove(ReceiveAddressBook.key(network.name, walletName))
            .remove(creationHeightKey(network, walletName))
            .remove(backupLastKey(scope))
            .remove(backupSendsKey(scope))
            .remove(pendingKey)
            .remove("${pendingKey}_retired")
            .remove("${pendingKey}_damaged")
        if (prefs.getString(pendingWalletCreationKey(network), null) == walletName) {
            editor.remove(pendingWalletCreationKey(network))
        }
        if (prefs.getString(KEY_FIRST_WALLET_NAME, null) == walletName) {
            editor.remove(KEY_FIRST_WALLET_NAME)
        }
        if (prefs.getString(PendingSendStore.OWNER_KEY, null) == pendingKey) {
            editor.remove(PendingSendStore.KEY)
                .remove(PendingSendStore.RETIRED_KEY)
                .remove(PendingSendStore.DAMAGED_KEY)
                .remove(PendingSendStore.OWNER_KEY)
        }
        val recordsCleared = editor.commit()
        val scopeKey = notificationScope(network, walletName)
        val notificationsCleared = appContext.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE).edit()
            .remove(PaymentNotifier.seenKey(scopeKey))
            .remove(PaymentNotifier.confirmedKey(scopeKey))
            .remove(PaymentNotifier.KEY_BASELINE_PREFIX + scopeKey)
            .remove(PaymentNotifier.KEY_CONFIRMED_BASELINE_PREFIX + scopeKey)
            .commit()
        val labelsCleared = runCatching {
            val dir = AddressBook.scopedDir(appContext.filesDir, network.name, walletName)
            if (dir.exists() && !dir.deleteRecursively()) {
                Log.w("NodeController", "address book cleanup failed for $walletName")
                false
            } else {
                true
            }
        }.getOrDefault(false)
        val cleared = recordsCleared && notificationsCleared && labelsCleared
        if (!cleared) {
            logDiagnostic(
                "deleteWallet",
                "wallet $walletName deleted, but app data cleanup failed " +
                    "(records=$recordsCleared notifications=$notificationsCleared labels=$labelsCleared)"
            )
        }
        return cleared
    }

    internal fun validateWalletName(raw: String): String {
        val name = raw.trim()
        require(name.isNotEmpty()) { "Enter a wallet name" }
        require(name.length <= 40) { "Wallet names can have at most 40 characters" }
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) {
            "Use letters, digits, dots, dashes and underscores; start with a letter or digit"
        }
        return name
    }

    private suspend fun loadedWalletNames(b: RuntimeBackend): Set<String> =
        b.rpcArray("listwallets").let { array ->
            (0 until array.length())
                .map { array.optString(it).trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }

    private suspend fun walletNamesOnDisk(b: RuntimeBackend): Set<String> {
        val wallets = b.rpcCall("listwalletdir").optJSONArray("wallets") ?: return emptySet()
        return buildSet {
            for (i in 0 until wallets.length()) {
                wallets.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }

    /** Wallet names found in one on-disk wallet directory. */
    private fun walletNamesInDirectory(walletDir: File): Set<String> {
        val entries = runCatching { walletDir.listFiles() }.getOrNull() ?: return emptySet()
        val names = mutableSetOf<String>()
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            when {
                entry.isDirectory -> {
                    if (!BackupStagingCleanup.isMigrationWorkspaceName(entry.name) &&
                        File(entry, "wallet.dat").isFile
                    ) {
                        names += entry.name
                    }
                }
                entry.isFile -> if (isWalletFile(entry)) names += entry.name
                else -> Unit
            }
        }
        return names
    }

    /** Wallet names found on disk for [network], used while the node is stopped. */
    private fun walletNamesOnDisk(network: Network): Set<String> =
        walletNamesInDirectory(RuntimeBackend.walletDirectory(dataDir, network))

    /**
     * Resolves the wallet path Core actually uses. Core reports wallet names relative to its own
     * wallet directory, and [RuntimeBackend.walletDirectory] applies Core's wallet-directory rule,
     * so never infer the layout by matching directory contents.
     *
     * Core-reported names are validated before use: a reported path must resolve inside Core's
     * wallet base directory, and there must be exactly one reported path whose final component
     * matches [walletName]. Path traversal and ambiguous basename matches are rejected so a
     * crafted report cannot select a different file.
     */
    private fun walletEntryPath(
        nodeDataDir: File,
        network: Network,
        walletName: String,
        coreOnDisk: Set<String>? = null
    ): File {
        val walletDir = RuntimeBackend.walletDirectory(nodeDataDir, network)
        val baseDir = RuntimeBackend.walletBaseDirectory(nodeDataDir, network)
        val baseCanonical = canonicalFileOrNormalized(baseDir)
        val reported = coreOnDisk
        if (reported == null) {
            return File(walletDir, walletName)
        }
        val matches = reported.filter { File(it).name == walletName }
        val valid = matches.filter { name ->
            val resolved = canonicalFileOrNormalized(File(walletDir, name))
            resolved.path == baseCanonical.path ||
                resolved.path.startsWith(baseCanonical.path + File.separator)
        }
        check(matches.isNotEmpty()) { "Wallet '$walletName' was not reported by Core" }
        check(valid.isNotEmpty()) { "Core-reported wallet path for '$walletName' escapes the wallet directory" }
        check(valid.size <= 1) { "Multiple Core-reported wallet paths for '$walletName'" }
        return File(walletDir, valid.first())
    }

    /** Canonical file when possible, otherwise a normalized absolute path. */
    private fun canonicalFileOrNormalized(file: File): File =
        runCatching { file.canonicalFile }.getOrElse { file.absoluteFile.normalize() }

    suspend fun createWalletBackup(destination: File, password: CharArray): WalletBackupManager.BackupResult =
        walletMutex.withLock {
            try {
                val scope = activeScope()
                val network = scope.network
                val activeName = scope.walletName
                val name = activeName ?: DEFAULT_WALLET_NAME
                val addresses = ReceiveAddressBook(
                    prefs,
                    ReceiveAddressBook.key(network.name, name)
                ).all()
                val result = WalletBackupManager(
                    appContext,
                    node(),
                    receiveAddresses = { addresses },
                    addressBookDir = { walletName ->
                        AddressBook.scopedDir(
                            appContext.filesDir,
                            network.name,
                            walletName,
                            claimLegacy = isLegacyOwner(network, walletName)
                        )
                    }
                ).createCoreBackup(
                    destination,
                    password,
                    name,
                    walletCreationHeight(name, network)
                )
                recordBackupCreated(network, name)
                result
            } finally {
                password.fill('\u0000')
            }
        }

    /**
     * Restores a backup and returns what it installed, including whether the labels came back.
     *
     * The caller reports a label failure as a partial result: the wallet import already happened
     * and is never undone, so it must not be described as a failed restore.
     */
    suspend fun restoreWalletBackup(
        input: File,
        password: CharArray,
        destination: File,
        expectedNetwork: Network? = null
    ): WalletBackupManager.RestoreResult =
        sendMutex.withLock {
            walletMutex.withLock {
                try {
                    val scope = activeScope()
                    val network = scope.network
                    if (expectedNetwork != null && network != expectedNetwork) {
                        error(
                            "The active network changed to ${network.label} after this backup was selected. " +
                                "Select the backup again."
                        )
                    }
                    val restored = WalletBackupManager(
                        appContext,
                        node(),
                        restoreReceiveAddresses = { walletName, records ->
                            restoreReceiveAddressRecords(network, walletName, records)
                        },
                        addressBookDir = { walletName ->
                            AddressBook.scopedDir(
                                appContext.filesDir,
                                network.name,
                                walletName,
                                claimLegacy = false
                            )
                        }
                    ).restoreCoreBackup(input, password, destination)
                    val walletName = destination.name
                    // The wallet file is in place from here on, so a failed load is not a failed
                    // restore: it is a finished restore whose wallet Core has not opened yet.
                    // Throwing here would also make every retry refuse, because the destination
                    // already exists.
                    val walletLoaded = loadRestoredWallet(walletName, network)
                    // The creation height belongs to the wallet, not to this restore: carry it
                    // forward so the next backup still says when the wallet began.
                    restored.manifest.creationHeight?.let {
                        rememberWalletCreationHeight(walletName, it, network)
                    }
                    restored.copy(walletLoaded = walletLoaded)
                } finally {
                    password.fill('\u0000')
                }
            }
        }

    /**
     * Opens the restored wallet and makes it the active one.
     *
     * False means the import is done but Core did not load the wallet. That is reported, never
     * thrown: the payment file exists and a retry of the restore would be refused.
     */
    /** Merges the backup's saved receiving addresses into the restored wallet's own list. */
    private fun restoreReceiveAddressRecords(
        network: Network,
        walletName: String,
        records: List<ReceiveAddressRecord>
    ): Boolean = runCatching {
        val book = ReceiveAddressBook(
            prefs,
            ReceiveAddressBook.key(network.name, walletName)
        )
        book.prepend(records.map { it.address })
        true
    }.getOrDefault(false)

    /**
     * Address-book directory for the active wallet. The older shared book belongs to the fixed
     * legacy owner, so old labels stay with that wallet and never appear in another.
     */
    fun addressBookDirectory(): File {
        val scope = activeScope()
        return AddressBook.scopedDir(
            appContext.filesDir,
            scope.network.name,
            scope.walletName,
            claimLegacy = isLegacyOwner(scope.network, scope.walletName)
        )
    }

    /** True when this network and wallet are the fixed owner of records from before wallet scoping. */
    private fun isLegacyOwner(network: Network, walletName: String?): Boolean {
        val wallet = walletName?.trim().orEmpty()
        if (wallet.isEmpty()) return false
        return legacyOwnerScope(prefs) == "${network.name}:$wallet"
    }

    internal suspend fun loadRestoredWallet(walletName: String, network: Network = activeScope().network): Boolean {
        val loaded = runCatching {
            node().rpcCall(
                "loadwallet",
                org.json.JSONArray().put(walletName),
                readTimeoutMillis = RuntimeBackend.LOAD_WALLET_READ_TIMEOUT_MILLIS
            )
        }.isSuccess
        if (loaded) {
            setActiveWalletName(walletName, network)
        } else {
            // Keep the previous active wallet in memory and on disk. The restored wallet file is
            // on disk and can be opened from the wallet list later or after a restart; the failed
            // load must not replace the wallet the user is already using.
            logDiagnostic("loadRestoredWallet", "could not open restored wallet '$walletName' on ${network.name}; keeping the previous active wallet")
        }
        return loaded
    }

    /**
     * Test-restore: proves a backup decrypts and holds a wallet Core can open, without touching
     * the live wallet or loading anything. Safe to run before a real restore.
     */
    /**
     * Writes an older backup under the current container cost. The wallet itself is not touched:
     * this re-encrypts the file the user picked and never loads or replaces anything.
     */
    suspend fun upgradeWalletBackup(input: File, output: File, password: CharArray): Int =
        walletMutex.withLock {
            requireNotRootBlocked()
            try {
                WalletBackupVerifier(appContext, backend).upgrade(input, output, password)
            } finally {
                password.fill('\u0000')
            }
        }

    suspend fun verifyWalletBackup(input: File, password: CharArray): BackupVerification =
        walletMutex.withLock {
            requireNotRootBlocked()
            try {
                val verification = WalletBackupVerifier(appContext, backend).verify(input, password)
                // Compare what the backup claims with this device: a different wallet, a different
                // build, or a height the node has not reached yet are all worth saying out loud.
                verification.copy(
                    notes = BackupManifest.notes(
                        BackupManifest(
                            appVersion = verification.appVersion,
                            walletName = verification.walletName,
                            creationHeight = verification.creationHeight,
                            walletSha256 = verification.walletSha256
                        ),
                        currentAppVersion = RuntimeManifest.APP_VERSION,
                        chainHeight = currentChainHeight(),
                        activeWalletName = activeScope().walletName
                    )
                )
            } finally {
                password.fill('\u0000')
            }
        }

    /** Chain height as the node reports it, or null when the node cannot answer. */
    private suspend fun currentChainHeight(): Long? = runCatching {
        node().rpcCall("getblockchaininfo").optLong("blocks", -1L).takeIf { it >= 0L }
    }.getOrNull()

    /**
     * The wallet's birthday on this device: remembered the first time this wallet is seen and
     * carried forward by restores, so every backup repeats one value instead of inventing a new one.
     */
    private suspend fun walletCreationHeight(walletName: String, network: Network): Long {
        val key = creationHeightKey(network, walletName)
        prefs.getLong(key, -1L).takeIf { it >= 0L }?.let { return it }
        migrateLegacyCreationHeight(network, walletName)
        prefs.getLong(key, -1L).takeIf { it >= 0L }?.let { return it }
        val height = currentChainHeight()
            ?: error("The node did not report a chain height, so this wallet's creation height is unknown")
        rememberWalletCreationHeight(walletName, height, network)
        return height
    }

    /** Keeps the earliest height known for a wallet on its network: a birthday only moves earlier. */
    private fun rememberWalletCreationHeight(walletName: String, height: Long, network: Network) {
        if (height < 0L) return
        val key = creationHeightKey(network, walletName)
        val current = prefs.getLong(key, -1L)
        if (current >= 0L && current <= height) return
        prefs.edit().putLong(key, height).commit()
    }

    /** Moves the old network-agnostic birthday to the first network that reads it. */
    private fun migrateLegacyCreationHeight(network: Network, walletName: String) {
        val key = creationHeightKey(network, walletName)
        val legacyKey = LEGACY_KEY_CREATED_HEIGHT + walletName
        if (prefs.contains(key) || !prefs.contains(legacyKey)) return
        val legacy = prefs.getLong(legacyKey, -1L)
        if (legacy < 0L) return
        prefs.edit().putLong(key, legacy).remove(legacyKey).commit()
    }

    private fun creationHeightKey(network: Network, walletName: String) =
        "$KEY_CREATED_HEIGHT${network.name}:$walletName"

    private fun backupScope(network: Network, walletName: String?): String? {
        val wallet = walletName?.trim().orEmpty()
        if (wallet.isEmpty()) return null
        return "${network.name}:$wallet"
    }

    private fun backupLastKey(scope: String) = "${KEY_LAST_BACKUP_AT}_$scope"

    private fun backupSendsKey(scope: String) = "${KEY_SENDS_SINCE_BACKUP}_$scope"

    /**
     * Moves the old shared reminder values into [scope] when it is the fixed legacy owner.
     *
     * The fixed owner is the saved active wallet on MAINNET, else the saved active wallet on
     * TESTNET, else the default wallet. The old keys are removed in the same commit, so a later
     * wallet can never read them. A failed commit leaves the old values for the owner to retry.
     */
    private fun migrateLegacyBackupReminder(scope: String) {
        synchronized(backupReminderLock) {
            if (legacyOwnerScope(prefs) != scope) return
            val hasLegacy = prefs.contains(KEY_LAST_BACKUP_AT) || prefs.contains(KEY_SENDS_SINCE_BACKUP)
            if (!hasLegacy) return
            val lastKey = backupLastKey(scope)
            val sendsKey = backupSendsKey(scope)
            val editor = prefs.edit()
            if (!prefs.contains(lastKey)) editor.putLong(lastKey, prefs.getLong(KEY_LAST_BACKUP_AT, 0L))
            if (!prefs.contains(sendsKey)) editor.putInt(sendsKey, prefs.getInt(KEY_SENDS_SINCE_BACKUP, 0))
            editor.remove(KEY_LAST_BACKUP_AT).remove(KEY_SENDS_SINCE_BACKUP).commit()
        }
    }

    private fun readBackupReminder(
        network: Network = activeNetwork,
        walletName: String? = activeWalletName
    ): BackupReminder.State {
        val scope = backupScope(network, walletName)
            ?: return BackupReminder.State(
                lastBackupAt = prefs.getLong(KEY_LAST_BACKUP_AT, 0L),
                sendsSinceBackup = prefs.getInt(KEY_SENDS_SINCE_BACKUP, 0)
            )
        migrateLegacyBackupReminder(scope)
        val lastKey = backupLastKey(scope)
        val sendsKey = backupSendsKey(scope)
        val ownsLegacy = legacyOwnerScope(prefs) == scope
        val hasLegacy = prefs.contains(KEY_LAST_BACKUP_AT) || prefs.contains(KEY_SENDS_SINCE_BACKUP)
        val useLegacy = ownsLegacy && hasLegacy
        return BackupReminder.State(
            lastBackupAt = if (!prefs.contains(lastKey) && useLegacy) {
                prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
            } else {
                prefs.getLong(lastKey, 0L)
            },
            sendsSinceBackup = if (!prefs.contains(sendsKey) && useLegacy) {
                prefs.getInt(KEY_SENDS_SINCE_BACKUP, 0)
            } else {
                prefs.getInt(sendsKey, 0)
            }
        )
    }

    private fun refreshBackupReminder() {
        val scope = activeScope()
        _backupReminder.value = readBackupReminder(scope.network, scope.walletName)
    }

    private fun recordBackupCreated(network: Network, walletName: String?) {
        val now = System.currentTimeMillis()
        val scope = backupScope(network, walletName)
        if (scope == null) {
            prefs.edit {
                putLong(KEY_LAST_BACKUP_AT, now)
                putInt(KEY_SENDS_SINCE_BACKUP, 0)
            }
            val current = activeScope()
            if (backupScope(current.network, current.walletName) == null) {
                _backupReminder.value = BackupReminder.State(lastBackupAt = now, sendsSinceBackup = 0)
            }
            return
        }
        val lastKey = backupLastKey(scope)
        val sendsKey = backupSendsKey(scope)
        migrateLegacyBackupReminder(scope)
        val saved = prefs.edit().putLong(lastKey, now).putInt(sendsKey, 0).commit()
        val current = activeScope()
        if (saved && backupScope(current.network, current.walletName) == scope) {
            _backupReminder.value = BackupReminder.State(lastBackupAt = now, sendsSinceBackup = 0)
        }
    }

    private fun recordSend(network: Network, walletName: String?) {
        val scope = backupScope(network, walletName)
        if (scope == null) {
            val sends = prefs.getInt(KEY_SENDS_SINCE_BACKUP, 0) + 1
            if (!prefs.edit().putInt(KEY_SENDS_SINCE_BACKUP, sends).commit()) {
                throw StorageFailureException("Could not save the send counter; storage may be full. Try again")
            }
            val current = activeScope()
            if (backupScope(current.network, current.walletName) == null) {
                _backupReminder.value = _backupReminder.value.copy(sendsSinceBackup = sends)
            }
            return
        }
        val sendsKey = backupSendsKey(scope)
        val current = readBackupReminder(network, walletName)
        val sends = current.sendsSinceBackup + 1
        if (!prefs.edit().putInt(sendsKey, sends).commit()) {
            throw StorageFailureException("Could not save the send counter; storage may be full. Try again")
        }
        val active = activeScope()
        if (backupScope(active.network, active.walletName) == scope) {
            _backupReminder.value = current.copy(sendsSinceBackup = sends)
        }
    }

    /** The prune mode the next Core start will use. */
    fun pruneMode(): NodeStorage.Mode =
        NodeStorage.Mode.values().firstOrNull { it.name == prefs.getString(KEY_PRUNE_MODE, null) } ?: NodeStorage.Mode.FULL

    /** The network the next Core start will use. */
    val network: RuntimeBackend.Network get() = activeNetwork
    fun network(): RuntimeBackend.Network = activeNetwork

    /** How long the current Core run has been up, or null while it is not running. */
    fun runningForMillis(): Long? = runningSinceMillis?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }

    /** Optional peer Core dials on testnet, because Stohn testnet ships without seeds. */
    fun testnetPeer(): String? = prefs.getString(KEY_TESTNET_PEER, null)

    /** Optional peer for mainnet, whose fixed peers or bundled seeds may be stale. */
    fun mainnetPeer(): String? = prefs.getString(KEY_MAINNET_PEER, null)

    /**
     * True when Core accepts inbound P2P connections. Off by default: outbound-only keeps the
     * phone from listening for peers and from advertising its network address.
     */
    fun allowInboundPeers(): Boolean = prefs.getBoolean(KEY_ALLOW_INBOUND_PEERS, false)

    /** Saves the inbound peer setting and restarts a running node so it takes effect. */
    suspend fun setAllowInboundPeers(enabled: Boolean) = withContext(Dispatchers.IO) {
        // Serialize with wallet operations: restarting Core must not run mid-wallet work.
        sendMutex.withLock {
            walletMutex.withLock {
                requirePrefsCommit(
                    prefs.edit().putBoolean(KEY_ALLOW_INBOUND_PEERS, enabled).commit(),
                    "Could not save the inbound peer setting"
                )
                if (_state.value.isRunning || _state.value.status == Status.STOPPING) {
                    stopCoreInPlace("Applying peer setting…")
                    userStopped = false
                    startCoreFromService()
                }
            }
        }
    }

    /** The custom peer for the currently selected network, if any. */
    fun peer(): String? = if (activeNetwork == RuntimeBackend.Network.TESTNET) testnetPeer() else mainnetPeer()

    /**
     * The peers the signed runtime manifest pins for the active network, in dial order.
     *
     * Once a run is up this is the list that run was launched with, for the same reason
     * [skippedPeer] reads its own record: a refresh can stage a new document while Core keeps
     * running on the old peers, and the screen has to describe the run in front of it. Before any
     * run it falls back to what the document says now, so a pin is visible before a probe has
     * anything to report. An unreadable staged document yields no peers here because the start path
     * is where such a document is fatal — this must not take the screen down with it.
     */
    fun pinnedPeers(): List<String> {
        manifestPeersInRun?.takeIf { it.network == activeNetwork }?.let { return it.peers }
        val cached = cachedPinnedPeers
        if (cached != null && cached.first == activeNetwork) return cached.second
        val peers = runCatching { documentPins(appContext).peersFor(activeNetwork) }.getOrDefault(emptyList())
        cachedPinnedPeers = activeNetwork to peers
        return peers
    }

    /** [pinnedPeers] with the pin resolution replaced, so a test need not sign a document. */
    internal fun pinnedPeers(resolve: (Context) -> RuntimePins): List<String> {
        manifestPeersInRun?.takeIf { it.network == activeNetwork }?.let { return it.peers }
        return runCatching { resolve(appContext).peersFor(activeNetwork) }.getOrDefault(emptyList())
    }

    /** Records the manifest peers a run is launched with; [forgetRunPeers] ends the record. */
    internal fun recordRunPinnedPeers(network: Network, peers: List<String>) {
        manifestPeersInRun = ManifestPeers(network, peers)
    }

    /** The document's pins as they stand, which is what the next start will dial. */
    private fun pinnedPeersFor(network: Network, resolve: (Context) -> RuntimePins): List<String> {
        val peers = runCatching { resolve(appContext).peersFor(network) }.getOrDefault(emptyList())
        if (network == activeNetwork) cachedPinnedPeers = network to peers
        return peers
    }

    /** Drop the cached document pins so a freshly staged manifest is picked up. */
    fun invalidatePinnedPeersCache() {
        cachedPinnedPeers = null
    }

    /**
     * Both records describe one run, so they are dropped together, and so is the pin cache: the
     * next start resolves the document afresh, and a manifest staged while this run was up must be
     * visible as soon as the run ends rather than only after the next one re-caches its peers.
     */
    private fun forgetRunPeers() {
        skippedInRun = null
        manifestPeersInRun = null
        cachedPinnedPeers = null
    }

    /**
     * Records the peer a run starts without. Called from [startCoreFromService] before Core is
     * launched, so every call belongs to one run and replaces the last record, including with null
     * when the saved peer is usable.
     */
    internal fun recordRunPeer(network: Network, savedPeer: String?) {
        skippedInRun = if (RuntimeBackend.peerArgumentWarning(network, savedPeer) == null) null
        else SkippedPeer(network, savedPeer.orEmpty().trim())
    }

    /**
     * The peer the current Core run started without because the launcher dropped it, or null when
     * this run dials the saved peer. Read from the run's own record rather than re-validating the
     * stored config: a replacement saved under a running Core belongs to the next run, not this one.
     */
    fun skippedPeer(): String? = skippedInRun?.takeIf { it.network == activeNetwork }?.peer

    /** Saves a testnet peer in host[:port] form; blank clears it. Restarts a running testnet node. */
    suspend fun setTestnetPeer(raw: String?) = setPeer(KEY_TESTNET_PEER, raw, RuntimeBackend.Network.TESTNET)

    /** Saves a mainnet peer in host[:port] form; blank clears it. Restarts a running mainnet node. */
    suspend fun setMainnetPeer(raw: String?) = setPeer(KEY_MAINNET_PEER, raw, RuntimeBackend.Network.MAINNET)

    private suspend fun setPeer(key: String, raw: String?, network: RuntimeBackend.Network) = withContext(Dispatchers.IO) {
        // Serialize with wallet operations: restarting Core must not run mid-wallet work.
        sendMutex.withLock {
            walletMutex.withLock {
                // A comma-separated list is stored in its validated, de-duplicated form, so what the field
                // shows next time is exactly what Core is told to dial.
                val peers = TestnetPeer.normalizeList(raw)
                val editor = prefs.edit()
                if (peers.isEmpty()) editor.remove(key) else editor.putString(key, peers.joinToString(","))
                requirePrefsCommit(editor.commit(), "Could not save the ${network.label} peer")
                val scope = activeScope()
                if (scope.network == network && (_state.value.isRunning || _state.value.status == Status.STOPPING)) {
                    stopCoreInPlace("Applying ${network.label} peer…")
                    userStopped = false
                    startCoreFromService()
                }
            }
        }
    }

    /**
     * Switches network by stopping the node first. Each network keeps its own chain data under
     * Core's network subdirectory, so the downloaded chain is not deleted here.
     */
    suspend fun applyNetwork(network: RuntimeBackend.Network) = withContext(Dispatchers.IO) {
        logDiagnostic("applyNetwork", "request ${network.name}; current ${activeNetwork.name}; state ${_state.value.status}")
        try {
            // Wait for a send and any wallet operation to finish, so a network switch cannot stop
            // Core mid-broadcast or mid-wallet work, and cannot move the wallet scope under it.
            sendMutex.withLock {
                walletMutex.withLock wallet@ {
                    if (network == activeNetwork) return@wallet
                    val wasRunning = _state.value.isRunning || _state.value.status == Status.STOPPING
                    // Save before stopping: a failed commit must leave a running node on its old network.
                    requirePrefsCommit(
                        prefs.edit().putString(KEY_NETWORK, network.name).commit(),
                        "Could not save the network"
                    )
                    if (wasRunning) stopCoreInPlace("Switching network…")
                    // Each network has its own wallet namespace; do not carry a mainnet name onto testnet.
                    val walletName = prefs.getString(walletNameKey(network), null)
                    val firstWalletSetupNeeded = needsFirstWalletName(network, walletName)
                    synchronized(scopeLock) {
                        activeNetwork = network
                        activeWalletName = walletName
                        _activeWallet.value = walletName
                        _activeNetwork.value = network
                    }
                    cachedPinnedPeers = null
                    refreshBackupReminder()
                    if (wasRunning) {
                        if (firstWalletSetupNeeded) {
                            // Wait for the setup screen to ask for the wallet name before Core
                            // creates the first wallet on this network.
                            runningSinceMillis = null
                            _state.value = State(status = Status.STOPPED, message = "Set up your wallet")
                        } else {
                            userStopped = false
                            startCoreFromService()
                        }
                    }
                    logDiagnostic("applyNetwork", "completed; now ${activeScope().network.name}")
                }
            }
        } catch (t: Throwable) {
            Log.e("NodeController", "applyNetwork failed", t)
            logDiagnostic("applyNetwork", "failed", t)
            throw t
        }
    }

    /**
     * Stops Core without tearing down the foreground service. Tearing the service down and
     * starting a new one races the old onDestroy against the new start.
     */
    private suspend fun stopCoreInPlace(message: String) {
        val oldBackend = backend
        backend = null
        // The run is over before the next one starts; a record belongs to the run that made it.
        forgetRunPeers()
        _state.value = State(status = Status.STOPPING, message = message)
        startJob?.cancelAndJoin()
        startJob = null
        try {
            oldBackend?.stop()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.e("NodeController", "Failed to stop Core", t)
        }
        delay(500)
    }

    private fun logDiagnostic(tag: String, message: String, throwable: Throwable? = null) =
        appendDiagnostic(appContext, tag, message, throwable)

    /** Bytes and files the node's data directory currently holds. */
    suspend fun chainUsage(): NodeStorage.Usage = withContext(Dispatchers.IO) { NodeStorage.measure(dataDir) }

    /** Free space on the volume the node writes to, or zero when the device will not say. */
    fun freeBytes(): Long = runCatching {
        StatFs(appContext.filesDir.absolutePath).availableBytes
    }.getOrElse { t ->
        Log.w("NodeController", "StatFs failed; reporting 0 free bytes", t)
        0L
    }

    /**
     * Switches prune mode by clearing the chain database, which is the only way Core accepts a
     * different `-prune`. Wallet files, the config and the RPC cookie are untouched; the chain is
     * downloaded again on the next start. The node is stopped first so nothing writes into a
     * database that is about to be deleted.
     */
    suspend fun applyPruneMode(mode: NodeStorage.Mode): NodeStorage.Usage = withContext(Dispatchers.IO) {
        // Serialize with wallet operations and sends: stopping Core to clear and restart the
        // chain must not run mid-wallet work or mid-broadcast.
        sendMutex.withLock {
            walletMutex.withLock wallet@ {
                val previous = pruneMode()
                if (mode == previous) return@wallet NodeStorage.Usage(0L, 0)
                val wasRunning = _state.value.isRunning || _state.value.status == Status.STOPPING
                if (wasRunning) {
                    stop()
                    repeat(60) {
                        if (_state.value.status == Status.STOPPED) return@repeat
                        delay(250)
                    }
                    check(_state.value.status == Status.STOPPED) {
                        "The node did not stop, so the chain database was left alone"
                    }
                    // The service clears the backend before Core's process is gone; give it a moment so the
                    // delete never races a dying writer.
                    delay(1200)
                }
                // Clear the chain before saving the new mode: a crash between the two leaves an empty
                // chain under the old mode, which Core starts safely, never an old chain under a new mode.
                val freed = runCatching { NodeStorage.resetChainData(dataDir, activeNetwork) }.getOrElse { failure ->
                    if (wasRunning) start()
                    throw failure
                }
                // Persist the new mode only after the chain was cleared: a failed write must not leave a
                // mode recorded against a chain that still exists. Commit synchronously so a failure is
                // reported instead of being lost.
                val modeEditor = prefs.edit().putString(KEY_PRUNE_MODE, mode.name)
                if (!modeEditor.commit()) {
                    if (wasRunning) start()
                    error("Could not save the storage mode; try again")
                }
                if (wasRunning) start()
                freed
            }
        }
    }

    /**
     * Stops the node and refuses every later start or wallet operation after root is detected.
     * Called from the activity and the node service, so the node stops even when the screen is gone.
     */
    fun blockForRootedDevice() {
        rootBlocked = true
        userStopped = true
        forgetRunPeers()
        if (_state.value.isRunning) {
            stop()
            return
        }
        val stopped = runCatching { appContext.stopService(Intent(appContext, NodeService::class.java)) }
            .getOrDefault(false)
        if (!stopped) stopCoreFromService()
    }

    /**
     * Asks the foreground service to stop. The service owns the runtime, so the shutdown itself
     * happens in [stopCoreFromService]; this only records the user's choice and shows it, so the
     * node screen cannot offer Start until Stop has finished.
     */
    fun stop() {
        if (!_state.value.isRunning) return
        userStopped = true
        // Core is on its way out, so it is not running without a peer any more.
        forgetRunPeers()
        _state.value = _state.value.copy(status = Status.STOPPING, message = "Stopping the local node…")
        val stopped = runCatching { appContext.stopService(Intent(appContext, NodeService::class.java)) }
            .getOrDefault(false)
        // stopService returns false when the service was never running (for example after the
        // system killed it), and then nothing else will release the backend.
        if (!stopped) stopCoreFromService()
    }

    /**
     * Auto-start on app open, unless the user has asked the node to stay stopped. A rotation or a
     * trip through a system dialog recreates the screen and re-runs this, so the choice has to
     * outlive the composition; it deliberately does not outlive the process.
     */
    fun startUnlessStopped() {
        if (userStopped) return
        start()
    }

    internal fun stopCoreFromService() {
        startJob?.cancel()
        startJob = null
        runningSinceMillis = null
        storageFailure = null
        forgetRunPeers()
        val b = backend
        backend = null
        scope.launch { runCatching { b?.stop() } }
        _state.value = State()
    }

    companion object {
        /** True when [t] (or a cause of it) reports a full disk or a failed database write. */
        fun isStorageFailure(t: Throwable): Boolean = t.reportsStorageFailure()

        /** True when the app is exempt from battery optimizations. */
        fun isIgnoringBatteryOptimizations(context: Context): Boolean =
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(context.packageName)

        /** True when Android has placed this app in the restricted background state. */
        fun isBackgroundRestricted(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isBackgroundRestricted == true
            } else false

        /** Asks for the exemption only when it is not granted, so automatic starts do not repeat. */
        fun requestBatteryOptimizationExemption(context: Context) {
            runCatching {
                if (isIgnoringBatteryOptimizations(context)) return
                openBatteryOptimizationSettings(context)
            }
        }

        /** Opens Android's battery optimization settings so the user can allow or undo the exemption. */
        fun openBatteryOptimizationSettings(context: Context) {
            runCatching {
                // The direct request dialog needs a Play-restricted permission, so open the
                // system battery optimization list instead. Fall back to this app's page when
                // the device has no such list.
                runCatching {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }.onFailure {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            }
        }

        private const val KEY_LAST_BACKUP_AT = "last_backup_at"
        private const val KEY_SENDS_SINCE_BACKUP = "sends_since_backup"
        internal const val WALLET_PREFS = "stohn_wallet"
        private const val KEY_CREATED_HEIGHT = "created_height_"
        private const val LEGACY_KEY_CREATED_HEIGHT = "created_height:"
        private const val KEY_PRUNE_MODE = "prune_mode"
        private const val KEY_NETWORK = "network"
        private const val KEY_TESTNET_PEER = "testnet_peer"
        private const val KEY_MAINNET_PEER = "mainnet_peer"
        private const val KEY_ALLOW_INBOUND_PEERS = "allow_inbound_peers"
        private const val DEFAULT_WALLET_NAME = "stohn-wallet"
        // The name the setup screen chose for the first wallet, used once on an empty start.
        internal const val KEY_FIRST_WALLET_NAME = "first_wallet_name"
        // Overrides the derived legacy owner after a failed cleanup, so a later wallet cannot
        // inherit shared keys that cleanup did not remove.
        internal const val KEY_LEGACY_OWNER = "legacy_owner_scope"
        // Top-level Core data files that are not wallets when scanning the data directory.
        private val NON_WALLET_DATA_FILES = setOf(
            "anchors.dat",
            "banlist.dat",
            "fee_estimates.dat",
            "mempool.dat",
            "peers.dat",
            "settings.dat"
        )
        private const val DIAGNOSTICS_FILE = "node_diagnostics.log"
        // Long enough for a cold start that has to load and verify its chain index on a slow device.
        private const val RPC_READY_TIMEOUT_MILLIS = 120_000L
        // Core's own line when another Core still owns the data directory: the one start failure
        // the app can clear by itself.
        private const val DATADIR_LOCK_FAILURE = "Cannot obtain a lock on data directory"
        private const val RPC_READY_POLL_MILLIS = 500L
        // How long a run may report zero peers before it explains itself, unprompted, once.
        private const val NO_PEER_PROBE_DELAY_MILLIS = 10_000L
        // How often a running node looks for new wallet payments to notify about.
        private const val PAYMENT_CHECK_INTERVAL_MILLIS = 8_000L
        private const val RPC_FAILURE_OUTPUT_BYTES = 4096
        private const val RPC_FAILURE_OUTPUT_CHARS = 1500
        private const val DIAGNOSTICS_MAX_BYTES = 512L * 1024L
        private val DIAGNOSTICS_LOCK = Any()

        /** Best-effort SIGTERM to Core when the app process is crashing, so it flushes and closes the wallet. */
        internal fun requestGracefulStopOnCrash(context: Context): List<Int> =
            StaleCore.requestGracefulStop(RuntimeBackend.coreDataDirectories(context.applicationContext))

        /** Masks long hex values and wallet addresses before a diagnostic line is persisted. */
        private fun redactDiagnostic(text: String): String {
            var out = text
            out = out.replace(Regex("\\b[0-9a-fA-F]{32,}\\b"), "[redacted-hex]")
            out = out.replace(Regex("Stoh[A-Za-z0-9]{8,}"), "Stoh…[redacted]")
            return out
        }

        /** Appends to the persistent diagnostics log, rotating it once it exceeds 512 KiB. */
        fun appendDiagnostic(context: Context, tag: String, message: String, throwable: Throwable? = null) {
            try {
                val dir = context.filesDir
                val file = File(dir, DIAGNOSTICS_FILE)
                val line = buildString {
                    append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()))
                    append(" [")
                    append(tag)
                    append("] ")
                    append(redactDiagnostic(message))
                    append('\n')
                    throwable?.let { append(redactDiagnostic(android.util.Log.getStackTraceString(it))); append('\n') }
                }
                synchronized(DIAGNOSTICS_LOCK) {
                    if (file.length() >= DIAGNOSTICS_MAX_BYTES) {
                        val rotated = File(dir, "$DIAGNOSTICS_FILE.1")
                        if (rotated.exists()) rotated.delete()
                        if (!file.renameTo(rotated)) file.writeText("")
                    }
                    file.appendText(line)
                }
            } catch (_: Throwable) {
            }
        }

        /**
         * The failure shown and recorded when Core never opened its RPC port. Names whether Core
         * exited or was still initializing, then quotes what Core itself printed, which is the only
         * description of the cause that exists.
         */
        /**
         * True when Core exited because another Core still holds the data directory lock, which is
         * the one start failure the app can clear without the user force-stopping it.
         */
        internal fun isDataDirectoryLockFailure(alive: Boolean, output: String): Boolean =
            !alive && output.contains(DATADIR_LOCK_FAILURE)

        /**
         * What the lock recovery did, for the node diagnostics: the pids it signalled, the ones
         * that needed SIGKILL, and whether any of them was still alive afterwards. The recovery
         * fires rarely, so the log has to say what it actually did on the run it fired.
         */
        internal fun staleCoreRecoveryMessage(outcome: StaleCore.Outcome): String = buildString {
            if (!outcome.found) {
                append("data directory lock recovery: no stale Core process was found")
                return@buildString
            }
            append("data directory lock recovery: SIGTERM to pids ")
            append(outcome.pids.joinToString(", "))
            if (outcome.forced.isNotEmpty()) {
                append("; SIGKILL to pids ")
                append(outcome.forced.joinToString(", "))
            }
            if (outcome.exited) {
                append("; all exited, so the lock is free")
            } else {
                append("; still alive: ")
                append(outcome.survivors.joinToString(", "))
            }
        }

        /**
         * What the node is doing, in terms the screen can stand behind: a run with no peers cannot
         * download the chain however long it waits, so it must not be described as progress.
         */
        internal fun syncMessage(info: RuntimeBackend.NodeInfo, ready: Boolean): String = when {
            ready -> "Stohn Core is synchronized"
            info.peers == 0 && info.headers == 0L ->
                "No peers yet — the node cannot download the chain until one connects."
            info.peers == 0 ->
                "No peers — waiting for one to connect; ${info.blocks} of ${info.headers} blocks are stored."
            else -> "Synchronizing Stohn blockchain…"
        }

        internal fun rpcNotReadyMessage(alive: Boolean, output: String): String = buildString {
            append("Stohn Core RPC did not become ready")
            append(if (alive) " while Core was still starting" else "; Core exited")
            val quoted = output.trim().takeLast(RPC_FAILURE_OUTPUT_CHARS)
            if (quoted.isNotEmpty()) {
                append(". Core reported:\n")
                append(quoted)
            }
        }

        fun walletNameKey(network: Network): String = "active_wallet_name_${network.name}"

        internal fun pendingWalletCreationKey(network: Network): String =
            "pending_created_wallet_${network.name}"

        internal fun firstWalletNameKey(network: Network): String =
            "first_wallet_name_${network.name}"

        /**
         * Fixed owner for keys written before wallet scoping: the saved active wallet on MAINNET,
         * else the saved active wallet on TESTNET, else the default wallet on MAINNET.
         */
        internal fun legacyOwnerScope(prefs: SharedPreferences): String {
            prefs.getString(KEY_LEGACY_OWNER, null)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            for (network in listOf(Network.MAINNET, Network.TESTNET)) {
                val wallet = prefs.getString(walletNameKey(network), null)?.trim().orEmpty()
                if (wallet.isNotEmpty()) return "${network.name}:$wallet"
            }
            return "${Network.MAINNET.name}:$DEFAULT_WALLET_NAME"
        }

        /** Pending-send key for one network and wallet; the older unsuffixed key when no wallet is known yet. */
        internal fun pendingSendKey(network: Network, walletName: String?): String {
            val wallet = walletName?.trim().orEmpty()
            if (wallet.isEmpty()) return PendingSendStore.KEY
            return "${PendingSendStore.KEY}_${network.name}_$wallet"
        }
        typealias Network = RuntimeBackend.Network
        @Volatile private var instance: NodeController? = null
        fun get(context: Context): NodeController = instance ?: synchronized(this) {
            instance ?: NodeController(context).also { instance = it }
        }
    }
}

/**
 * Core did not confirm that the wallet is locked. The caller must not treat the wallet as locked;
 * the user sees the message and can retry or restart the node.
 */
class WalletLockException(message: String) : IllegalStateException(message)
