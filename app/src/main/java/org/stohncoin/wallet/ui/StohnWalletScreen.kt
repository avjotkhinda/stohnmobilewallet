package org.stohncoin.wallet.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.R
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.NodeStorage
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.core.PendingSend
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.BackupReminder
import org.stohncoin.wallet.wallet.BackupStagingCleanup
import org.stohncoin.wallet.wallet.BackupVerification
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.security.AppAuthManager
import java.io.File

/** A backup file that has been checked against its manifest and is waiting for confirmation. */
private data class PendingRestore(
    val file: File,
    val verification: BackupVerification,
    val destination: File,
    val network: RuntimeBackend.Network
)

/**
 * The offer to encrypt a wallet that has no passkey. It can be dismissed: the passkey is optional,
 * and the send screen and the controller still refuse to spend from an unencrypted wallet.
 */
@Composable
internal fun UnencryptedWalletDialog(onSetPasskey: () -> Unit, onDismiss: () -> Unit = {}) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wallet is not encrypted", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Recommended: set a wallet passkey. The app-lock PIN only gates this screen; it does not encrypt the wallet database.",
                    fontSize = 12.sp
                )
                Text(
                    "Without a wallet passkey, anyone who gets the wallet file could recover its private keys. Sending is still possible, but the wallet file stays unencrypted.",
                    color = DarkMuted,
                    fontSize = 11.sp
                )
            }
        },
        confirmButton = {
            Button(onClick = onSetPasskey) { Text("Set wallet passkey") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        }
    )
}

@Composable
fun StohnWalletScreen(
    node: NodeController,
    openTxid: String? = null,
    openScope: String? = null,
    onOpenTxidConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val state by node.state.collectAsState()
    val activeWallet by node.activeWallet.collectAsState()
    val activeNetwork by node.networkState.collectAsState()
    val backupReminder by node.backupReminder.collectAsState()
    // One address book per network and wallet. The first active wallet claims the older shared one.
    val addressBookDir = remember(activeNetwork, activeWallet) {
        runCatching { node.addressBookDirectory() }.getOrElse {
            File(context.filesDir, ADDRESS_BOOK_DIR)
        }
    }
    val lockWarning by node.lockWarning.collectAsState()
    var route by rememberSaveable { mutableStateOf("home") }
    // Guided setup for a new wallet. MODE_FIRST asks for the name before the node creates the
    // first wallet; MODE_NEW runs the same steps after Create wallet on the Wallet screen.
    val firstWalletSetupNeeded = remember { runCatching { node.needsFirstWalletName() }.getOrDefault(false) }
    var setupMode by rememberSaveable {
        mutableIntStateOf(if (firstWalletSetupNeeded) SETUP_FIRST_WALLET else SETUP_OFF)
    }
    // Bumped each time the setup screen opens, so saved step state from an earlier wallet
    // cannot reopen a new setup on a later step.
    var setupSession by rememberSaveable { mutableIntStateOf(0) }
    // The wallet created by the current new-wallet setup. Backup and passkey steps stay unready
    // until wallet information has loaded for this wallet, not the wallet that was active before.
    var setupCreatedWallet by rememberSaveable { mutableStateOf<String?>(null) }
    // The last network whose first-wallet setup was checked, so a network switch can open or
    // close setup while rotation does not reopen a dismissed first-wallet setup.
    var setupNetwork by rememberSaveable { mutableStateOf(activeNetwork.name) }
    // The wallet named "Not now" on the unencrypted-wallet offer, so it is asked once per wallet.
    var unencryptedDismissedFor by remember { mutableStateOf<String?>(null) }
    var balance by remember { mutableLongStateOf(0L) }
    var transactions by remember { mutableStateOf(emptyList<WalletRpc.WalletTransaction>()) }
    var walletInfo by remember { mutableStateOf<WalletRpc.WalletInfoSnapshot?>(null) }
    // The wallet that walletInfo belongs to, so setup never applies old wallet data to a new one.
    var walletInfoWallet by remember { mutableStateOf<String?>(null) }
    // Why opening the active wallet failed, so setup can show the problem and offer Retry.
    var walletLoadError by remember { mutableStateOf<String?>(null) }
    var wallets by remember { mutableStateOf(emptyList<NodeController.WalletSummary>()) }
    // True only while the wallet has a passkey. The send screen still shows a clear warning for an
    // unencrypted wallet, but sending is allowed.
    var unencryptedAcked by remember { mutableStateOf(true) }
    var receiveAddresses by remember { mutableStateOf(emptyList<NodeController.ReceiveAddressSummary>()) }
    // A backup password must not be persisted into saved state, so it lives in a plain remember holder.
    var backupPassword by remember { mutableStateOf("") }
    // Result of the last Test Backup, cleared whenever the password or the chosen file changes.
    var backupVerification by remember { mutableStateOf<BackupVerification?>(null) }
    var backupVerifyError by remember { mutableStateOf<String?>(null) }
    // The checked file itself, kept only so an older container can be upgraded from it: the user
    // picked it through a document provider, so nothing on disk can be rewritten in place.
    var verifySource by remember { mutableStateOf<File?>(null) }
    // A chosen backup that has been unpacked and checked but not yet installed; confirmed first.
    var pendingRestore by remember { mutableStateOf<PendingRestore?>(null) }
    var dialog by remember { mutableStateOf<DialogKind?>(null) }
    // A failed lock after a passkey use is security-relevant; show it once, then clear it.
    LaunchedEffect(lockWarning) {
        val warning = lockWarning ?: return@LaunchedEffect
        Toast.makeText(context, warning, Toast.LENGTH_LONG).show()
        node.clearLockWarning()
    }
    var busy by remember { mutableStateOf(false) }
    // The credential prompt that must pass before a wallet is permanently deleted.
    var deleteAuthRequest by remember { mutableStateOf<WalletDeleteAuthRequest?>(null) }
    var deleteAuthResult by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    // Payments the wallet never confirmed. Read whenever the home screen opens, so a user who left
    // the send screen still sees the warning instead of paying twice.
    var pendingSends by remember { mutableStateOf(emptyList<PendingSend>()) }
    LaunchedEffect(route) {
        if (route == "home") {
            pendingSends = runCatching { node.pendingSends() }.getOrDefault(pendingSends)
        }
    }
    // Chain storage shown on the node screen; measured when that screen opens and after a mode change.
    var chainUsage by remember { mutableStateOf<NodeStorage.Usage?>(null) }
    var freeSpace by remember { mutableStateOf<Long?>(null) }
    var pruneMode by remember { mutableStateOf(node.pruneMode()) }
    var selectedTx by remember { mutableStateOf<WalletRpc.WalletTransaction?>(null) }
    // Kept after a successful fee bump so the refreshed details name the replaced and replacement transactions.
    var feeBumpNotice by remember { mutableStateOf<FeeBumpNotice?>(null) }
    // The payment shown on the in-app Sent! screen; cleared when the screen closes.
    var sentReceipt by remember { mutableStateOf<SentReceipt?>(null) }
    // Address book is opened from Settings or Send; back returns to whichever one opened it.
    var addressBookFrom by rememberSaveable { mutableStateOf("home") }
    // Backup is reachable from Settings and from the home reminder; back returns to whichever.
    var backupFrom by rememberSaveable { mutableStateOf("security") }
    // Address chosen in the address book, prefilled on the send screen.
    var pendingSendAddress by rememberSaveable { mutableStateOf("") }
    // Coins selected for a coin-control send; not saved across process death.
    var pendingSendInputs by remember { mutableStateOf<List<WalletRpc.Utxo>>(emptyList()) }
    var pendingSendAmount by remember { mutableStateOf("") }
    var pendingSendSubtractFee by remember { mutableStateOf(false) }
    // A PIN shorter than the current six-digit floor was set by an older release, or an old PIN
    // has not been checked yet after a biometric-only unlock: offer a review after unlock. The
    // old PIN keeps working, so this never locks the user out. The flags are re-read each
    // composition, so setting a six-digit PIN clears the prompt automatically.
    var legacyPinPromptDismissed by remember { mutableStateOf(false) }
    var openPinDialog by remember { mutableStateOf(false) }
    val legacyPinKnown = AppAuthManager.hasLegacyPin(context)
    val unverifiedPin = AppAuthManager.hasUnverifiedPin(context)
    val showLegacyPinPrompt = (legacyPinKnown || unverifiedPin) && !legacyPinPromptDismissed
    val homeScanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim().orEmpty()
        if (raw.isEmpty()) return@rememberLauncherForActivityResult
        val request = parseScannedPayment(raw)
        if (request == null) {
            toast(context, "That QR code is not a Stohn payment request")
            return@rememberLauncherForActivityResult
        }
        pendingSendAddress = request.address
        pendingSendAmount = request.satoshis?.let(Amounts::format).orEmpty()
        pendingSendSubtractFee = false
        pendingSendInputs = emptyList()
        route = "send"
    }
    val scope = rememberCoroutineScope()
    suspend fun reloadWallets() {
        wallets = runCatching { node.wallets() }.getOrDefault(wallets)
    }
    // Loads the active wallet's balance, transactions and info, and keeps the failure so a
    // setup step does not wait forever when the wallet cannot be opened.
    suspend fun loadWalletDetails() {
        val requestedWallet = node.activeWallet.value
        try {
            val info = node.walletInfo()
            val txs = runCatching { node.transactions() }.getOrDefault(emptyList())
            if (node.activeWallet.value != requestedWallet) return
            balance = info.balanceSatoshis
            transactions = txs
            walletInfo = info
            walletInfoWallet = requestedWallet
            walletLoadError = null
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (node.activeWallet.value != requestedWallet) return
            walletInfo = null
            walletInfoWallet = null
            walletLoadError = t.message?.trim()?.takeIf { it.isNotEmpty() } ?: "The wallet did not answer"
        }
    }
    // Refreshes the active wallet while keeping walletInfo tied to the wallet that answered.
    // A late answer after a wallet switch is ignored instead of marking setup ready.
    suspend fun refreshWalletDetails(onRefreshed: ((List<WalletRpc.WalletTransaction>) -> Unit)? = null) {
        val requestedWallet = node.activeWallet.value
        runCatching {
            refresh(node) { b, tx, wi ->
                if (node.activeWallet.value != requestedWallet) return@refresh
                balance = b
                transactions = tx
                walletInfo = wi
                walletInfoWallet = requestedWallet
                walletLoadError = null
                onRefreshed?.invoke(tx)
            }
        }
    }
    // Asks for the PIN or wallet passkey before a delete. A wallet with no way to verify either
    // cannot be deleted until the user sets an app-lock PIN.
    suspend fun requestDeleteAuthorization(walletName: String): Boolean {
        val hasPin = runCatching { AppAuthManager.hasPin(context) }.getOrDefault(true)
        val nodeRunning = state.isRunning
        // While the node is stopped, walletIsEncrypted reads the wallet file with the wallet tool.
        val encrypted = if (!hasPin) {
            runCatching { node.walletIsEncrypted(walletName) }.getOrNull()
        } else null
        val request = when (val decision = decideWalletDeleteAuth(walletName, hasPin, nodeRunning, encrypted)) {
            is WalletDeleteAuthDecision.Blocked -> {
                Toast.makeText(context, decision.message, Toast.LENGTH_LONG).show()
                return false
            }
            is WalletDeleteAuthDecision.Authenticate -> decision.request
        }
        val result = CompletableDeferred<Boolean>()
        deleteAuthRequest = request
        deleteAuthResult = result
        return try {
            result.await()
        } finally {
            deleteAuthRequest = null
            deleteAuthResult = null
        }
    }
    val rootRoutes = setOf("home", "wallets", "activity", "settings")
    val goBack: () -> Unit = {
        if (route == "sent") sentReceipt = null
        if (route == "txdetail") feeBumpNotice = null
        if (route == "send") {
            pendingSendInputs = emptyList()
            pendingSendAddress = ""
            pendingSendAmount = ""
            pendingSendSubtractFee = false
        }
        route = when (route) {
            "security", "node", "diagnostics", "appearance" -> "settings"
            "backup" -> backupFrom
            "txdetail" -> "activity"
            "addressbook" -> addressBookFrom
            else -> "home"
        }
    }
    BackHandler(enabled = route !in rootRoutes) { goBack() }

    // Document name, size and header reads can wait on a cloud provider, so they run on IO.
    suspend fun rejectBadDat(uri: Uri, kind: DatFileKind?, maxBytes: Long = 0L): Boolean {
        val problem = withContext(Dispatchers.IO) {
            val nameProblem = datNameProblem(documentDisplayName(context, uri))
            if (nameProblem != null) return@withContext nameProblem
            if (kind == null) return@withContext null
            val size = documentSize(context, uri)
            if (size != null && size == 0L) return@withContext "The file is empty"
            if (size != null && size > maxBytes) return@withContext "The .dat file is too large"
            val header = readDatHeader(context, uri)
            if (header == null) return@withContext "Unable to read the .dat file"
            datHeaderProblem(header, kind)
        }
        if (problem != null) {
            toast(context, problem)
            return true
        }
        return false
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (rejectBadDat(uri, DatFileKind.WALLET, MAX_IMPORT_BYTES)) return@launch
            busy = true
            val staged = File(context.cacheDir, "wallet-import-${System.currentTimeMillis()}.dat")
            try {
                runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            staged.outputStream().use { output ->
                                val buffer = ByteArray(128 * 1024)
                                var total = 0L
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    require(total <= MAX_IMPORT_BYTES) { "wallet.dat is too large" }
                                    output.write(buffer, 0, n)
                                }
                                output.fd.sync()
                            }
                        } ?: error("Unable to read wallet.dat")
                    }
                    val info = node.inspectWalletDat(staged)
                    // Place the migrated wallet where Core looks for it on this network: at the
                    // data dir root on mainnet, under testnet3/wallets on testnet (Core creates
                    // that subdir as the testnet walletdir on daemon start). A taken name gets a
                    // numbered suffix so more than one wallet can be imported.
                    val walletDir = RuntimeBackend.walletDirectory(context, node.network())
                    val destination = uniqueWalletDestination(walletDir, "migrated-wallet")
                    node.importWalletDat(staged, destination)
                    Toast.makeText(context, "Imported ${info.format} wallet.dat as ${destination.name}", Toast.LENGTH_LONG).show()
                    reloadWallets()
                    refreshWalletDetails()
                }.onFailure {
                    Toast.makeText(context, "Import failed: ${it.message ?: "wallet could not be migrated"} (${failureCause(it)})", Toast.LENGTH_LONG).show()
                }
            } finally {
                staged.delete()
                busy = false
            }
        }
    }

    // CreateDocument has already made the file when this callback runs, so a refused name or a
    // failed save deletes that empty document instead of leaving it behind.
    val backupExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DAT_FILE_MIME)) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (rejectBadDat(uri, kind = null)) {
                discardCreatedDocument(context, uri)
                return@launch
            }
            busy = true
            val exportChars = backupPassword.toCharArray()
            try {
                saveWalletBackupToUri(context, node, uri, exportChars)
                Toast.makeText(context, "Encrypted wallet backup saved", Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Toast.makeText(context, "Backup failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                exportChars.fill('\u0000')
                backupPassword = ""
                busy = false
            }
        }
    }

    val backupImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (rejectBadDat(uri, DatFileKind.BACKUP, MAX_BACKUP_BYTES)) return@launch
            // Capture the network at file selection, so the destination and the later restore
            // belong to one network even if a switch happens while the user decides.
            val network = node.network()
            val staged = File(context.cacheDir, "stohn-backup-import-${System.currentTimeMillis()}.dat")
            // Place the restored wallet where Core looks for it on this network: at the data dir
            // root on mainnet, under testnet3/wallets on testnet (Core creates that subdir as the
            // testnet walletdir on daemon start). A taken name gets a numbered suffix so more
            // than one wallet can be restored.
            val destination = uniqueWalletDestination(RuntimeBackend.walletDirectory(context, network), "restored-wallet")
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        staged.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= MAX_BACKUP_BYTES) { "Backup file is too large" }
                                output.write(buffer, 0, n)
                            }
                            output.fd.sync()
                        }
                    } ?: error("Unable to read the backup file")
                }
                require(backupPassword.isNotBlank()) { "Enter the backup password first" }
                require(!destination.exists()) { "A restored wallet already exists" }
                val verifyChars = backupPassword.toCharArray()
                try {
                    // Read the manifest before installing anything: the user sees which wallet this
                    // file says it holds, and can still walk away.
                    pendingRestore = PendingRestore(
                        staged,
                        node.verifyWalletBackup(staged, verifyChars),
                        destination,
                        network
                    )
                } finally {
                    verifyChars.fill('\u0000')
                }
            } catch (t: Throwable) {
                staged.delete()
                Toast.makeText(context, "Backup could not be checked: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    fun installPendingRestore(pending: PendingRestore) {
        scope.launch {
            // Use the destination checked when the backup was picked, so a network change in
            // between cannot silently move the wallet to a different path. A restore belongs to
            // the network selected with the file: refuse it if that network changed.
            val destination = pending.destination
            busy = true
            val restoreChars = backupPassword.toCharArray()
            try {
                require(node.network() == pending.network) {
                    "The active network changed after this backup was selected. Select the backup again."
                }
                require(!destination.exists()) { "A restored wallet already exists" }
                val restored = node.restoreWalletBackup(pending.file, restoreChars, destination, pending.network)
                reloadWallets()
                refreshWalletDetails()
                // The import is done either way, so a label failure must read as a finished
                // restore with one part missing: calling it a failure would invite a retry of a
                // wallet that is already installed.
                Toast.makeText(
                    context,
                    restoreToastMessage(
                        restored.walletLoaded,
                        restored.labelsRestored,
                        restored.receiveAddressesRestored
                    ),
                    Toast.LENGTH_LONG
                ).show()
                route = "home"
            } catch (t: Throwable) {
                Toast.makeText(context, "Restore failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                restoreChars.fill('\u0000')
                pending.file.delete()
                pendingRestore = null
                backupPassword = ""
                busy = false
            }
        }
    }

    pendingRestore?.let { pending ->
        val verification = pending.verification
        AlertDialog(
            onDismissRequest = { pending.file.delete(); pendingRestore = null; backupPassword = "" },
            title = { Text("Restore this wallet?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        verification.summary
                            ?: "This backup does not record wallet details.",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        "${verification.walletBytes} byte wallet \u00b7 SHA-256 ${verification.walletSha256.take(16)}\u2026",
                        color = DarkMuted,
                        fontSize = 11.sp
                    )
                    verification.notes.forEach { note ->
                        Text(note, color = Color(0xFFE9B455), fontSize = 11.sp)
                    }
                    Text(
                        "Restoring installs this wallet on this device. Nothing is replaced until the import succeeds.",
                        color = DarkMuted,
                        fontSize = 10.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { installPendingRestore(pending) }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { pending.file.delete(); pendingRestore = null; backupPassword = "" }) { Text("Cancel") }
            }
        )
    }

    val backupVerifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (rejectBadDat(uri, DatFileKind.BACKUP, MAX_BACKUP_BYTES)) return@launch
            val staged = BackupStagingCleanup.verificationStagingFile(context.cacheDir)
            busy = true
            val verifyChars = backupPassword.toCharArray()
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        staged.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= MAX_BACKUP_BYTES) { "Backup file is too large" }
                                output.write(buffer, 0, n)
                            }
                            output.flush()
                        }
                    } ?: error("Unable to read the backup file")
                }
                require(backupPassword.isNotBlank()) { "Enter the backup password first" }
                // Decrypts and unpacks in cache only; the live wallet is never opened or replaced.
                backupVerification = node.verifyWalletBackup(staged, verifyChars)
                backupVerifyError = null
                verifySource?.delete()
                verifySource = staged
            } catch (t: Throwable) {
                backupVerification = null
                backupVerifyError = "${t.message ?: "The backup could not be verified"} (${failureCause(t)})"
                verifySource?.delete()
                verifySource = null
                staged.delete()
            } finally {
                verifyChars.fill('\u0000')
                busy = false
            }
        }
    }

    // Writes the checked file back out as a current container, at a place the user picks. Only
    // offered when the file really is older, so this never produces a second copy of a v3 backup.
    val backupUpgradeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DAT_FILE_MIME)) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val source = verifySource
        if (source == null) {
            scope.launch { discardCreatedDocument(context, uri) }
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            if (rejectBadDat(uri, kind = null)) {
                discardCreatedDocument(context, uri)
                return@launch
            }
            val upgraded = File(context.cacheDir, "stohn-backup-upgraded-${System.currentTimeMillis()}.dat")
            busy = true
            val upgradeChars = backupPassword.toCharArray()
            try {
                val version = node.upgradeWalletBackup(source, upgraded, upgradeChars)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { output -> upgraded.inputStream().use { it.copyTo(output) } }
                        ?: error("Unable to write the upgraded backup")
                }
                backupVerification = backupVerification?.copy(containerVersion = version)
                Toast.makeText(context, "Upgraded backup saved", Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                discardCreatedDocument(context, uri)
                Toast.makeText(context, "Upgrade failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                upgradeChars.fill('\u0000')
                upgraded.delete()
                busy = false
            }
        }
    }

    LaunchedEffect(walletInfo?.encrypted, state.status) {
        unencryptedAcked = walletInfo?.encrypted == true
    }
    // The offer to set a passkey can be dismissed, but it comes back for each wallet until one is
    // set, and it never covers the setup steps that ask for the passkey themselves.
    val unencryptedDialogScope = activeWallet.orEmpty()
    if (walletInfo?.encrypted == false && setupMode == SETUP_OFF &&
        unencryptedDismissedFor != unencryptedDialogScope
    ) {
        UnencryptedWalletDialog(
            onSetPasskey = { route = "security" },
            onDismiss = { unencryptedDismissedFor = unencryptedDialogScope }
        )
    }
    // A PIN shorter than the current six-digit floor was set by an older release: offer an
    // upgrade after unlock. The old PIN keeps working, so this never locks the user out.
    if (showLegacyPinPrompt) {
        AlertDialog(
            onDismissRequest = { legacyPinPromptDismissed = true },
            title = { Text(if (legacyPinKnown) "Upgrade your PIN" else "Review your PIN") },
            text = {
                Text(
                    if (legacyPinKnown) {
                        "Your app-lock PIN was set by an older version and is shorter than six digits. " +
                            "Upgrade to a six-digit PIN to keep your wallet safe. Your current PIN still " +
                            "works until you change it, so you will not be locked out."
                    } else {
                        "Your app-lock PIN was set before the six-digit rule and has not been checked " +
                            "yet. It may be shorter than six digits. Review or upgrade it to a six-digit " +
                            "PIN to keep your wallet safe. Your current PIN still works until you change " +
                            "it, so you will not be locked out."
                    },
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    legacyPinPromptDismissed = true
                    openPinDialog = true
                    route = "security"
                }) { Text("Upgrade now") }
            },
            dismissButton = {
                TextButton(onClick = { legacyPinPromptDismissed = true }) { Text("Later") }
            }
        )
    }
    // A switch to a network with no wallet yet opens first-wallet setup. A network whose wallet
    // is already on disk closes it, because the node reuses that wallet instead.
    LaunchedEffect(activeNetwork) {
        if (activeNetwork.name == setupNetwork) return@LaunchedEffect
        setupNetwork = activeNetwork.name
        val needsSetup = runCatching { node.needsFirstWalletName() }.getOrDefault(false)
        walletLoadError = null
        when {
            needsSetup -> {
                setupSession++
                setupCreatedWallet = null
                setupMode = SETUP_FIRST_WALLET
            }
            setupMode != SETUP_OFF -> setupMode = SETUP_OFF
        }
    }
    LaunchedEffect(Unit) {
        // Auto-start on open, but a node the user stopped stays stopped across a rotation. The
        // first wallet waits for the setup screen to ask for its name; a restored new-wallet
        // setup still needs the node running so it can create or open that wallet.
        when (setupMode) {
            SETUP_NEW_WALLET -> node.start()
            SETUP_FIRST_WALLET -> Unit
            else -> node.startUnlessStopped()
        }
    }
    LaunchedEffect(state.status) {
        if (state.status == NodeController.Status.READY || state.status == NodeController.Status.SYNCING) {
            loadWalletDetails()
        }
    }
    // Switching wallets or networks clears every wallet-specific value before the new wallet
    // loads, so no old balance, address, transaction or pending payment stays on screen.
    LaunchedEffect(activeWallet, activeNetwork) {
        balance = 0L
        receiveAddresses = emptyList()
        transactions = emptyList()
        walletInfo = null
        walletInfoWallet = null
        walletLoadError = null
        pendingSends = emptyList()
        selectedTx = null
        feeBumpNotice = null
        sentReceipt = null
        pendingSendAddress = ""
        pendingSendInputs = emptyList()
        pendingSendAmount = ""
        pendingSendSubtractFee = false
        if (activeWallet == null) return@LaunchedEffect
        pendingSends = runCatching { node.pendingSends() }.getOrDefault(emptyList())
        val status = node.state.value.status
        if (status == NodeController.Status.READY || status == NodeController.Status.SYNCING) {
            loadWalletDetails()
        }
    }
    // Keep the wallet list current while the Wallets screen is open.
    LaunchedEffect(route, state.status, activeWallet, activeNetwork) {
        if (route == "wallets") reloadWallets()
    }
    // A tapped payment notification names one transaction and one wallet scope. Switch to that
    // wallet first, and never search a different wallet for the transaction.
    LaunchedEffect(openTxid, openScope, state.status, state.blocks, activeWallet, activeNetwork) {
        val txid = openTxid ?: return@LaunchedEffect
        if (state.status != NodeController.Status.READY && state.status != NodeController.Status.SYNCING) {
            return@LaunchedEffect
        }
        val scopeNetwork = openScope?.substringBefore(':', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }
        val scopeWallet = openScope?.substringAfter(':', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }
        if (scopeNetwork != null && scopeNetwork != activeNetwork.name) {
            toast(context, "This payment is on another network")
            onOpenTxidConsumed()
            return@LaunchedEffect
        }
        if (scopeWallet != null && scopeWallet != activeWallet) {
            if (!state.isRunning) return@LaunchedEffect
            val switched = runCatching { node.switchWallet(scopeWallet) }
            if (switched.isFailure) {
                toast(context, "Could not open wallet $scopeWallet: ${switched.exceptionOrNull()?.message}")
                onOpenTxidConsumed()
            }
            return@LaunchedEffect
        }
        val recent = runCatching { node.transactions(100) }.getOrNull()
        val match = recent?.firstOrNull { it.txid == txid }
        if (match != null) {
            feeBumpNotice = null
            selectedTx = match
            route = "txdetail"
            onOpenTxidConsumed()
        } else if (state.status == NodeController.Status.READY) {
            toast(context, "Transaction not found in this wallet")
            route = "activity"
            onOpenTxidConsumed()
        }
    }
    // Keyed on the route and on reaching READY, so the data directory is not walked every poll tick.
    LaunchedEffect(route, state.status == NodeController.Status.READY) {
        if (route == "node") {
            pruneMode = node.pruneMode()
            runCatching { chainUsage = node.chainUsage() }
            freeSpace = node.freeBytes()
        }
    }
    // The Receive page refreshes while it stays open, including after a saved-route restart.
    LaunchedEffect(route) {
        if (route != "receive") return@LaunchedEffect
        if (receiveAddresses.isEmpty()) {
            busy = true
            val loaded = runCatching { node.receiveAddresses() }
            if (loaded.isFailure) {
                Toast.makeText(context, "Unable to create a receiving address: ${loaded.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                route = "home"
                busy = false
                return@LaunchedEffect
            }
            receiveAddresses = loaded.getOrThrow()
            refreshWalletDetails()
            busy = false
        }
        while (true) {
            delay(RECEIVE_REFRESH_INTERVAL_MILLIS)
            val status = node.state.value.status
            if (status != NodeController.Status.READY && status != NodeController.Status.SYNCING) continue
            runCatching { receiveAddresses = node.receiveAddresses() }
            refreshWalletDetails()
        }
    }

    MaterialTheme(colorScheme = Appearance.scheme()) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF06101C), DarkBg, Color(0xFF02070D))))) {
            AnimatedBackdrop(true, Appearance.animationEnabled.value)
            Scaffold(
                containerColor = Color.Transparent,
                topBar = {
                    AppHeader(
                        route = route,
                        onBack = goBack,
                        onActivity = { route = "activity" }
                    )
                },
                bottomBar = {
                    if (route in rootRoutes) NavigationBar(
                        containerColor = Color(0xF207101A),
                        contentColor = DarkText,
                        tonalElevation = 0.dp
                    ) {
                        listOf(
                            Triple("home", "Home", Icons.Default.Home),
                            Triple("wallets", "Wallet", Icons.Default.AccountBalanceWallet),
                            Triple("activity", "Activity", Icons.Default.ShowChart),
                            Triple("settings", "Settings", Icons.Default.Settings)
                        ).forEach { (key, label, icon) ->
                            NavigationBarItem(
                                selected = route == key,
                                onClick = { route = key },
                                icon = { Icon(icon, null) },
                                label = { Text(label) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Electric,
                                    selectedTextColor = Electric,
                                    indicatorColor = Color(0xFF102B43),
                                    unselectedIconColor = DarkMuted,
                                    unselectedTextColor = DarkMuted
                                )
                            )
                        }
                    }
                }
            ) { padding ->
                Box(Modifier.padding(padding)) {
                    if (route == "appearance") {
                        AppearancePage()
                    } else {
                        when (route) {
                        "home" -> WalletHome(
                            node = node,
                            state = state,
                            reminder = backupReminder,
                            balance = balance,
                            transactions = transactions,
                            busy = busy,
                            pendingSends = pendingSends,
                            onBusy = { busy = it },
                            onPendingResolved = { pendingSends = it },
                            onTransaction = { tx -> feeBumpNotice = null; selectedTx = tx; route = "txdetail" },
                            onSend = { pendingSendAddress = ""; pendingSendInputs = emptyList(); route = "send" },
                            onReceive = {
                                scope.launch {
                                    busy = true
                                    val loaded = runCatching { node.receiveAddresses() }
                                    loaded.onSuccess { receiveAddresses = it }
                                        .onFailure { Toast.makeText(context, "Unable to create a receiving address: ${it.message}", Toast.LENGTH_LONG).show() }
                                    if (loaded.isSuccess) {
                                        refreshWalletDetails()
                                        route = "receive"
                                    }
                                    busy = false
                                }
                            },
                            onScan = { homeScanLauncher.launch(scanOptions("Scan a Stohn address")) },
                            onActivity = { route = "activity" },
                            onNode = { route = "node" },
                            onBackup = { backupFrom = "home"; route = "backup" },
                            skippedPeer = node.skippedPeer()
                        )
                        "wallets" -> WalletManagerPage(
                            balance = balance,
                            info = walletInfo,
                            wallets = wallets,
                            activeWalletName = activeWallet,
                            nodeRunning = state.isRunning,
                            onImport = { importLauncher.launch(arrayOf(DAT_FILE_MIME)) },
                            onSecurity = { route = "security" },
                            onCreate = {
                                setupSession++
                                setupCreatedWallet = null
                                walletLoadError = null
                                setupMode = SETUP_NEW_WALLET
                                // A stopped node must still let Create wallet work.
                                node.start()
                            },
                            onSwitch = { name ->
                                scope.launch {
                                    busy = true
                                    runCatching { node.switchWallet(name) }
                                        .onSuccess { Toast.makeText(context, "Switched to $name", Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "Could not switch wallet: ${it.message}", Toast.LENGTH_LONG).show() }
                                    reloadWallets()
                                    busy = false
                                }
                            },
                            onUnload = { name ->
                                scope.launch {
                                    busy = true
                                    runCatching { node.unloadWallet(name) }
                                        .onSuccess { Toast.makeText(context, "Unloaded $name from the node", Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "Could not unload wallet: ${it.message}", Toast.LENGTH_LONG).show() }
                                    reloadWallets()
                                    busy = false
                                }
                            },
                            onDelete = { name ->
                                scope.launch {
                                    if (!requestDeleteAuthorization(name)) return@launch
                                    busy = true
                                    runCatching { node.deleteWallet(name) }
                                        .onSuccess { result ->
                                            if (!result.deleted) {
                                                Toast.makeText(
                                                    context,
                                                    "Could not delete wallet $name: ${result.warning ?: "unknown error"}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } else {
                                                val message = deleteWalletToastMessage(
                                                    name,
                                                    result.appDataCleared,
                                                    result.activeWalletSwitched
                                                )
                                                val duration = if (result.appDataCleared && result.activeWalletSwitched) {
                                                    Toast.LENGTH_SHORT
                                                } else {
                                                    Toast.LENGTH_LONG
                                                }
                                                Toast.makeText(context, message, duration).show()
                                            }
                                        }
                                        .onFailure { Toast.makeText(context, "Could not delete wallet: ${it.message}", Toast.LENGTH_LONG).show() }
                                    reloadWallets()
                                    refreshWalletDetails()
                                    busy = false
                                }
                            },
                            onBackup = { name ->
                                scope.launch {
                                    busy = true
                                    openBackupForWallet(
                                        walletName = name,
                                        activeWallet = node.activeWallet.value,
                                        switchWallet = { node.switchWallet(it) },
                                        onSwitchFailed = { error ->
                                            Toast.makeText(
                                                context,
                                                walletBackupSwitchError(error),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        },
                                        openBackup = {
                                            backupPassword = ""
                                            backupVerification = null
                                            backupVerifyError = null
                                            backupFrom = "wallets"
                                            route = "backup"
                                        }
                                    )
                                    reloadWallets()
                                    busy = false
                                }
                            }
                        )
                        "activity" -> ActivityPage(
                            state = state,
                            txs = transactions,
                            onTransaction = { tx -> feeBumpNotice = null; selectedTx = tx; route = "txdetail" },
                            node = node,
                            onBusy = { busy = it },
                            // The damaged-record notice on this screen also offers the way back to
                            // the form it unblocks.
                            onSend = { pendingSendAddress = ""; pendingSendInputs = emptyList(); route = "send" }
                        )
                        "txdetail" -> TransactionDetailPage(
                            tx = selectedTx,
                            bumpGateway = node,
                            walletInfo = walletInfo,
                            feeBumpNotice = feeBumpNotice,
                            addressBookDir = addressBookDir,
                            onBumped = { quote, newTxid ->
                                scope.launch {
                                    var refreshed: List<WalletRpc.WalletTransaction> = emptyList()
                                    refreshWalletDetails { refreshed = it }
                                    val replacement = refreshed.firstOrNull { it.txid == newTxid }
                                    val updatedOld = refreshed.firstOrNull { it.txid == quote.txid }
                                    feeBumpNotice = FeeBumpNotice(
                                        oldTxid = quote.txid,
                                        newTxid = newTxid.ifBlank { replacement?.txid.orEmpty() },
                                        oldFeeSatoshis = quote.oldFeeSatoshis,
                                        newFeeSatoshis = quote.newFeeSatoshis
                                    )
                                    selectedTx = replacement ?: updatedOld ?: selectedTx
                                }
                            }
                        )
                        "settings" -> SettingsPage(
                            state = state,
                            info = walletInfo,
                            onSecurity = { route = "security" },
                            onImport = { importLauncher.launch(arrayOf(DAT_FILE_MIME)) },
                            onLock = {
                                scope.launch {
                                    runCatching { node.lockWallet() }
                                        .onSuccess { Toast.makeText(context, "Wallet locked", Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "Lock failed: ${it.message}", Toast.LENGTH_LONG).show() }
                                }
                            },
                            onNode = { route = "node" },
                            onWallets = { route = "wallets" },
                            onAddressBook = { addressBookFrom = "settings"; route = "addressbook" },
                            onCoins = { route = "coins" },
                            onDiagnostics = { route = "diagnostics" },
                            onAppearance = { route = "appearance" },
                            skippedPeer = node.skippedPeer()
                        )
                        "diagnostics" -> DiagnosticsPage(
                            network = node.network(),
                            customPeer = node.peer(),
                            skippedPeer = node.skippedPeer(),
                            running = state.isRunning
                        )
                        "addressbook" -> AddressBookPage(
                            addressBookDir = addressBookDir,
                            onSend = { addr -> pendingSendAddress = addr; pendingSendInputs = emptyList(); pendingSendAmount = ""; pendingSendSubtractFee = false; route = "send" }
                        )
                        "send" -> SendPage(
                            node = node,
                            info = walletInfo,
                            balance = balance,
                            busy = busy,
                            initialAddress = pendingSendAddress,
                            initialAmount = pendingSendAmount,
                            initialSubtractFee = pendingSendSubtractFee,
                            selectedInputs = pendingSendInputs,
                            walletEncryptionAcknowledged = unencryptedAcked,
                            addressBookDir = addressBookDir,
                            onAddressBook = { addressBookFrom = "send"; route = "addressbook" },
                            onBusy = { busy = it },
                            onTransactions = { route = "activity" },
                            onComplete = {
                                route = "home"
                                pendingSendInputs = emptyList()
                                pendingSendAmount = ""
                                pendingSendSubtractFee = false
                                scope.launch { refreshWalletDetails() }
                            },
                            onSent = { receipt ->
                                sentReceipt = receipt
                                pendingSendAddress = ""
                                pendingSendInputs = emptyList()
                                pendingSendAmount = ""
                                pendingSendSubtractFee = false
                                route = "sent"
                                scope.launch { refreshWalletDetails() }
                            }
                        )
                        "sent" -> SentSuccessPage(
                            receipt = sentReceipt,
                            onViewDetails = {
                                scope.launch {
                                    refreshWalletDetails()
                                    val txid = sentReceipt?.txid.orEmpty()
                                    val match = transactions.firstOrNull { it.txid == txid }
                                    sentReceipt = null
                                    if (match != null) {
                                        feeBumpNotice = null
                                        selectedTx = match
                                        route = "txdetail"
                                    } else {
                                        route = "activity"
                                    }
                                }
                            },
                            onDone = { sentReceipt = null; route = "home" }
                        )
                        "receive" -> ReceivePage(
                            addresses = receiveAddresses,
                            balanceSatoshis = balance,
                            busy = busy,
                            onCopy = { copy(context, it) },
                            onRegenerate = {
                                scope.launch {
                                    busy = true
                                    runCatching { receiveAddresses = node.receiveAddresses(regenerate = true) }
                                        .onFailure { Toast.makeText(context, "Unable to create a new receiving address: ${it.message}", Toast.LENGTH_LONG).show() }
                                    busy = false
                                }
                            }
                        )
                        "coins" -> CoinsPage(node = node, onSendSelected = { inputs, amount ->
                            pendingSendInputs = inputs
                            pendingSendAddress = ""
                            pendingSendAmount = amount
                            pendingSendSubtractFee = amount.isNotBlank()
                            route = "send"
                        })
                        "node" -> NodeStatusPage(
                            state = state,
                            runningForMillis = node.runningForMillis(),
                            target = NodeStatusTarget(
                                network = node.network(),
                                pruneMode = pruneMode,
                                testnetPeer = node.testnetPeer(),
                                mainnetPeer = node.mainnetPeer(),
                                skippedPeer = node.skippedPeer(),
                                pinnedPeers = node.pinnedPeers(),
                                allowInboundPeers = node.allowInboundPeers()
                            ),
                            storage = NodeStatusStorage(usage = chainUsage, freeBytes = freeSpace),
                            actions = NodeStatusActions(
                                onStart = { node.start() },
                                onStop = { node.stop() },
                                onPruneMode = { mode ->
                                    scope.launch {
                                        busy = true
                                        runCatching { node.applyPruneMode(mode) }
                                            .onSuccess {
                                                pruneMode = node.pruneMode()
                                                runCatching { chainUsage = node.chainUsage() }
                                                freeSpace = node.freeBytes()
                                                Toast.makeText(context, "Storage mode set to ${mode.label}", Toast.LENGTH_LONG).show()
                                            }
                                            .onFailure { Toast.makeText(context, "Storage mode unchanged: ${failureCause(it)}", Toast.LENGTH_LONG).show() }
                                        busy = false
                                    }
                                },
                                onNetwork = { network ->
                                    scope.launch {
                                        busy = true
                                        runCatching { node.applyNetwork(network) }
                                            .onSuccess { Toast.makeText(context, "Network set to ${network.label}", Toast.LENGTH_LONG).show() }
                                            .onFailure { Toast.makeText(context, "Network unchanged: ${failureCause(it)}", Toast.LENGTH_LONG).show() }
                                        busy = false
                                    }
                                },
                                onTestnetPeer = { peer ->
                                    scope.launch {
                                        busy = true
                                        runCatching { node.setTestnetPeer(peer) }
                                            .onSuccess { Toast.makeText(context, if (peer == null) "Testnet peer cleared" else "Testnet peer saved", Toast.LENGTH_LONG).show() }
                                            .onFailure { Toast.makeText(context, "Peer unchanged: ${it.message}", Toast.LENGTH_LONG).show() }
                                        busy = false
                                    }
                                },
                                onMainnetPeer = { peer ->
                                    scope.launch {
                                        busy = true
                                        runCatching { node.setMainnetPeer(peer) }
                                            .onSuccess { Toast.makeText(context, if (peer == null) "Mainnet peer cleared; using fixed peers" else "Mainnet peer saved", Toast.LENGTH_LONG).show() }
                                            .onFailure { Toast.makeText(context, "Peer unchanged: ${it.message}", Toast.LENGTH_LONG).show() }
                                        busy = false
                                    }
                                },
                                onDiagnostics = { route = "diagnostics" },
                                onAllowInboundPeers = { enabled ->
                                    scope.launch {
                                        busy = true
                                        runCatching { node.setAllowInboundPeers(enabled) }
                                            .onSuccess { Toast.makeText(context, if (enabled) "Inbound peers enabled" else "Outbound-only mode set", Toast.LENGTH_LONG).show() }
                                            .onFailure { Toast.makeText(context, "Peer setting unchanged: ${it.message}", Toast.LENGTH_LONG).show() }
                                        busy = false
                                    }
                                },
                                loadPeers = { runCatching { node.peers() }.getOrDefault(emptyList()) }
                            )
                        )
                        "security" -> SecurityPage(
                            info = walletInfo,
                            onBackup = { backupFrom = "security"; route = "backup" },
                            onChangePasskey = { dialog = DialogKind.Security },
                            onLock = {
                                scope.launch {
                                    runCatching { node.lockWallet() }
                                        .onSuccess { Toast.makeText(context, "Wallet locked", Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "Lock failed: ${it.message}", Toast.LENGTH_LONG).show() }
                                }
                            },
                            openPinDialogOnStart = openPinDialog,
                            onPinDialogOpened = { openPinDialog = false }
                        )
                        "backup" -> BackupPage(
                            password = backupPassword,
                            verification = backupVerification,
                            verifyError = backupVerifyError,
                            lastBackupSummary = BackupReminder.summary(backupReminder, System.currentTimeMillis()),
                            onPasswordChange = {
                                backupPassword = it
                                backupVerification = null
                                backupVerifyError = null
                                // A different password cannot upgrade the file the last one checked.
                                verifySource?.delete()
                                verifySource = null
                            },
                            onExport = { backupExportLauncher.launch("stohn-wallet-backup.dat") },
                            onRestore = { backupImportLauncher.launch(arrayOf(DAT_FILE_MIME)) },
                            onVerify = { backupVerifyLauncher.launch(arrayOf(DAT_FILE_MIME)) },
                            onUpgrade = { backupUpgradeLauncher.launch("stohn-wallet-backup.dat") }
                        )
                    }
                    }
                }
            }
            AnimatedVisibility(visible = busy, modifier = Modifier.align(Alignment.Center), enter = androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.fadeOut()) {
                Surface(shape = RoundedCornerShape(24.dp), color = DarkSurface2, tonalElevation = 8.dp) {
                    Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = if (route == "backup") Blue else Electric)
                        Text("Working…", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        when (dialog) {
            DialogKind.Security -> SecurityDialog(node, walletInfo, onDismiss = { dialog = null })
            null -> Unit
        }

        deleteAuthRequest?.let { request ->
            WalletDeleteAuthDialog(
                request = request,
                verifyPin = { AppAuthManager.submitPin(context, it) },
                verifyPasskey = { chars -> node.verifyWalletPassphrase(request.walletName, chars) },
                onDismiss = {
                    deleteAuthResult?.complete(false)
                    deleteAuthRequest = null
                },
                onAuthorized = {
                    deleteAuthResult?.complete(true)
                    deleteAuthRequest = null
                }
            )
        }

        if (setupMode != SETUP_OFF) {
            val setupWallet = activeWallet
            val walletInfoForSetup = walletInfo?.takeIf { walletInfoWallet == setupWallet }
            val setupWalletReady = when (setupMode) {
                SETUP_NEW_WALLET -> setupCreatedWallet != null &&
                    setupWallet == setupCreatedWallet && walletInfoForSetup != null
                else -> setupWallet != null && walletInfoForSetup != null
            }
            WalletSetupPage(
                node = node,
                // A new wallet has no name yet in both modes, so setup always starts at the name
                // step. Passing the active wallet's name here skipped creation and set up the
                // existing wallet instead.
                walletName = null,
                walletEncrypted = walletInfoForSetup?.encrypted == true,
                walletReady = setupWalletReady,
                sessionKey = setupSession,
                walletLoadError = walletLoadError,
                onRetryWallet = {
                    scope.launch {
                        walletInfo = null
                        walletInfoWallet = null
                        walletLoadError = null
                        loadWalletDetails()
                    }
                },
                onCreateWallet = { name ->
                    if (setupMode == SETUP_FIRST_WALLET) {
                        // The node creates this wallet on its first start. The user chose a name,
                        // so start even if the node was stopped before this setup opened.
                        node.setFirstWalletName(name)
                        node.start()
                    } else {
                        node.createWallet(name)
                        setupCreatedWallet = name
                        // Show the new wallet on the backup and passkey steps, and keep the
                        // wallet list in step with the active wallet. A failed load is kept so the
                        // setup screen can report it and let the user retry.
                        walletInfo = null
                        walletInfoWallet = null
                        walletLoadError = null
                        loadWalletDetails()
                        reloadWallets()
                    }
                },
                onFinished = {
                    val closesWithoutFirstWallet = setupMode != SETUP_FIRST_WALLET
                    setupMode = SETUP_OFF
                    setupCreatedWallet = null
                    walletLoadError = null
                    // First-wallet Cancel never starts Core or creates a default wallet. A new-wallet
                    // setup closes without dead-ending: start a stopped node so the wallet screen works.
                    if (closesWithoutFirstWallet) node.start()
                    scope.launch { refreshWalletDetails() }
                }
            )
        }
    }
}


private enum class DialogKind { Security }


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppHeader(route: String, onBack: () -> Unit, onActivity: () -> Unit) {
    val root = route in setOf("home", "wallets", "activity", "settings")
    val title = when (route) {
        "home" -> "Stohn"
        "wallets" -> "Wallets"
        "activity" -> "Transactions"
        "settings" -> "Settings"
        "send" -> "Send STOHN"
        "receive" -> "Receive STOHN"
        "coins" -> "Coins"
        "addressbook" -> "Address Book"
        "node" -> "Node Status"
        "diagnostics" -> "Node Diagnostics"
        "security" -> "Security"
        "appearance" -> "Appearance"
        "backup" -> "Backup Wallet"
        "txdetail" -> "Transaction"
        "sent" -> "Sent"
        else -> "Stohn"
    }
    CenterAlignedTopAppBar(
        navigationIcon = {
            if (root) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 14.dp)) {
                    Image(painterResource(R.drawable.stohn_logo), "Stohn", Modifier.size(34.dp), contentScale = ContentScale.Fit)
                    Spacer(Modifier.width(8.dp))
                    Text(title, fontWeight = FontWeight.Black, letterSpacing = 1.sp, fontSize = 21.sp)
                }
            } else IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back") }
        },
        title = { if (!root) Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        actions = {
            if (root) IconButton(onClick = onActivity) { Icon(Icons.Default.NotificationsNone, "Activity", tint = DarkText) }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = DarkText, navigationIconContentColor = DarkText)
    )
}


@Composable
// internal rather than private so the wallet-home tests can render the card that carries the
// skipped-peer warning; it is not part of the programmatic surface the app navigates by.
internal fun WalletHome(
    node: NodeController,
    state: NodeController.State,
    reminder: BackupReminder.State,
    balance: Long,
    transactions: List<WalletRpc.WalletTransaction>,
    busy: Boolean,
    onTransaction: (WalletRpc.WalletTransaction) -> Unit,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onScan: () -> Unit = onReceive,
    onActivity: () -> Unit,
    onNode: () -> Unit,
    onBackup: () -> Unit,
    onBusy: (Boolean) -> Unit = {},
    onPendingResolved: (List<PendingSend>) -> Unit = {},
    // The peer Core started without; shown on the Node Status card while Core is running, so 0
    // peers is explained here. A stopped node is skipping nothing, and the record left from the
    // last run must not read as news about a node that is down.
    skippedPeer: String? = null,
    // Payments whose outcome is unknown. Shown here too, so leaving the send screen does not hide
    // a payment that may already be on its way.
    pendingSends: List<PendingSend> = emptyList()
) {
    val scope = rememberCoroutineScope()
    var resolveTarget by remember { mutableStateOf<PendingSend?>(null) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 22.dp)) {
        item {
            Text("PEOPLE. POWER. DECENTRALIZED.", color = DarkMuted, fontSize = 9.sp, letterSpacing = 1.6.sp)
        }
        item {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(25.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101F2E)),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF24394E))
            ) {
                Column(Modifier.padding(20.dp)) {
                    val context = LocalContext.current
                    var hideBalance by remember { mutableStateOf(context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE).getBoolean("hideBalance", false)) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Total Balance", color = DarkMuted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Icon(
                            if (hideBalance) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (hideBalance) "Show balance" else "Hide balance",
                            tint = DarkMuted,
                            modifier = Modifier.size(17.dp).clickable {
                                hideBalance = !hideBalance
                                context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE).edit().putBoolean("hideBalance", hideBalance).apply()
                            }
                        )
                    }
                    Spacer(Modifier.height(7.dp))
                    Text(if (hideBalance) "••••••" else Amounts.format(balance), fontSize = 32.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text("STOHN", color = Electric, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text("Available in your Stohn wallet", color = DarkMuted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                    Spacer(Modifier.height(18.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        QuickAction("Send", Icons.Default.NorthEast, onSend)
                        QuickAction("Receive", Icons.Default.SouthWest, onReceive)
                        QuickAction("Scan", Icons.Default.QrCodeScanner, onScan)
                        // The screen this opens is titled "Transactions"; the warning names it too.
                        QuickAction("Transactions", Icons.Default.Schedule, onActivity)
                    }
                }
            }
        }
        if (pendingSends.isNotEmpty()) {
            item {
                Card(
                    onClick = onSend,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Electric)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Outcome unknown", color = Electric, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        pendingSends.forEach { intent ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${Amounts.formatFixed(intent.recipientSatoshis)} STOHN to ${intent.recipient}",
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { resolveTarget = intent }) {
                                    Text("Resolve", color = Electric, fontSize = 12.sp)
                                }
                            }
                        }
                        Text(
                            "Stohn Core did not confirm the broadcast, so the payment may already be on its way. Check Transactions before you send again; a second send could pay twice.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onActivity) {
                                Text("Open Transactions", color = Electric, fontSize = 12.sp)
                            }
                            TextButton(onClick = onSend) {
                                Text("Open Send", color = Electric, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        if (BackupReminder.shouldRemind(reminder, System.currentTimeMillis())) {
            item {
                Card(
                    onClick = onBackup,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A1B06)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF7A5A18))
                ) {
                    Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Backup, null, tint = Color(0xFFFFC24B), modifier = Modifier.size(21.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (reminder.hasBackup) "Your backup is out of date" else "No backup yet", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(
                                "${BackupReminder.summary(reminder, System.currentTimeMillis())}. Without a recent backup this wallet cannot be recovered.",
                                color = DarkMuted,
                                fontSize = 10.sp
                            )
                        }
                        Icon(Icons.Default.ChevronRight, null, tint = DarkMuted, modifier = Modifier.size(19.dp))
                    }
                }
            }
        }
        item {
            Card(
                onClick = onNode,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1824)),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF203448))
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Node Status", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(
                            "${if (state.status == NodeController.Status.READY) "●" else "●"} ${state.status.name.lowercase().replaceFirstChar { it.uppercase() }}",
                            color = if (state.status == NodeController.Status.ERROR) Danger else Success,
                            fontSize = 12.sp
                        )
                        Icon(Icons.Default.ChevronRight, null, tint = DarkMuted)
                    }
                    state.syncPercent?.let { percent ->
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                            color = Electric,
                            trackColor = Color(0xFF16293A)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column { Text("Block Height", fontSize = 10.sp, color = DarkMuted); Text("${state.blocks}", fontSize = 12.sp) }
                        Column { Text("Sync", fontSize = 10.sp, color = DarkMuted); Text(state.syncPercent?.let { "$it%" } ?: "—", fontSize = 12.sp) }
                        Column { Text("Peers", fontSize = 10.sp, color = DarkMuted); Text("${state.peers}", fontSize = 12.sp) }
                        Column { Text("Connection", fontSize = 10.sp, color = DarkMuted); Text("Local Node", fontSize = 12.sp) }
                    }
                    if (state.isRunning) skippedPeer?.let { peer -> IgnoredPeerWarning(peer) }
                    if (state.canStart) {
                        OutlinedButton(onClick = { runCatching { node.start() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Start node") }
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Recent Transactions", fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onActivity) { Text("View All", color = Electric) }
            }
        }
        if (transactions.isEmpty()) item { EmptyCard("Your recent transactions will appear here") }
        items(transactions.take(3), key = { it.txid + it.time }) { tx -> TransactionRow(tx) { onTransaction(tx) } }
    }

    resolveTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { resolveTarget = null },
            title = { Text("Resolve this payment?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${Amounts.formatFixed(target.recipientSatoshis)} STOHN to ${target.recipient}", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(
                        "The app asks the wallet once more. If the wallet lists this payment, the record is cleared; if it does not, the record stays. Nothing is cleared on a guess.",
                        color = DarkMuted,
                        fontSize = 10.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        onBusy(true)
                        val remaining = runCatching { node.resolvePendingSend(target) }.getOrDefault(pendingSends)
                        onPendingResolved(remaining)
                        resolveTarget = null
                        onBusy(false)
                    }
                }) { Text("Resolve") }
            },
            dismissButton = { TextButton(onClick = { resolveTarget = null }) { Text("Cancel") } }
        )
    }
}

/** First free wallet name in [directory], keeping the base name when it is unused. */
private fun uniqueWalletDestination(directory: File, baseName: String): File {
    var candidate = File(directory, baseName)
    var suffix = 2
    while (candidate.exists()) {
        candidate = File(directory, "$baseName-$suffix")
        suffix++
    }
    return candidate
}

private const val RECEIVE_REFRESH_INTERVAL_MILLIS = 5_000L

// Guided setup states: off, the first wallet on a fresh install, or a wallet added later.
private const val SETUP_OFF = 0
private const val SETUP_FIRST_WALLET = 1
private const val SETUP_NEW_WALLET = 2

/**
 * Opens the backup flow for [walletName]. A wallet that is not active is switched to first, so the
 * backup saves the wallet the user chose to delete. A failed switch reports the error and does not
 * open the backup flow.
 */
/** The error shown when the wallet cannot be switched to before a backup. */
internal fun walletBackupSwitchError(error: Throwable): String =
    "Could not open wallet for backup: ${error.message ?: "unknown error"}"

internal suspend fun openBackupForWallet(
    walletName: String,
    activeWallet: String?,
    switchWallet: suspend (String) -> Unit,
    onSwitchFailed: (Throwable) -> Unit,
    openBackup: () -> Unit
) {
    if (activeWallet != walletName) {
        val failure = runCatching { switchWallet(walletName) }.exceptionOrNull()
        if (failure != null) {
            onSwitchFailed(failure)
            return
        }
    }
    openBackup()
}

/**
 * The toast shown after a restore. Kept as a pure function so the three cases are
 * testable without driving the Compose UI.
 */
internal fun deleteWalletToastMessage(
    walletName: String,
    appDataCleared: Boolean,
    activeWalletSwitched: Boolean
): String {
    val warnings = buildList {
        if (!appDataCleared) add("its app data could not be cleared")
        if (!activeWalletSwitched) add("the active wallet could not be changed")
    }
    return if (warnings.isEmpty()) {
        "Deleted wallet $walletName"
    } else {
        "Wallet $walletName was deleted, but ${warnings.joinToString(" and ")}"
    }
}

internal fun restoreToastMessage(
    walletLoaded: Boolean,
    labelsRestored: Boolean,
    addressesRestored: Boolean = true
): String = when {
    !walletLoaded -> "Wallet restored, but the app could not open it. Restart the app to use it."
    !labelsRestored && !addressesRestored ->
        "Wallet restored. Your saved address labels and receive address list could not be restored."
    !labelsRestored -> "Wallet restored. Your saved address labels could not be restored."
    !addressesRestored -> "Wallet restored. Your saved receive address list could not be restored."
    else -> "Wallet restored successfully"
}
