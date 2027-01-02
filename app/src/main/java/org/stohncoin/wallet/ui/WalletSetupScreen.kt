@file:Suppress("MatchingDeclarationName")

package org.stohncoin.wallet.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.core.NodeController
import java.io.File
import org.stohncoin.wallet.security.AppAuthManager
import org.stohncoin.wallet.wallet.BackupStagingCleanup
import org.stohncoin.wallet.wallet.BackupVerification

/**
 * The steps of the guided wallet setup. The order is fixed: the wallet must exist before it can be
 * backed up or given a passkey, and the app lock comes last so its PIN is the final thing the user
 * sets.
 */
@Suppress("MatchingDeclarationName")
internal object WalletSetupSteps {
    const val NAME = 0
    const val BACKUP = 1
    const val PASSKEY = 2
    const val APP_LOCK = 3
    const val DONE = 4

    /** How many steps the user is shown; the summary is not counted. */
    const val COUNT = 4

    fun label(step: Int): String = when (step) {
        NAME -> "1 of 4 · Wallet name"
        BACKUP -> "2 of 4 · Backup"
        PASSKEY -> "3 of 4 · Wallet passkey"
        APP_LOCK -> "4 of 4 · App security"
        else -> "Setup complete"
    }
}

/** A step the user can leave. Every security step is optional, but each one says why it is advised. */
private const val SETUP_RECOMMENDATION =
    "Recommended. This step makes the wallet harder to lose or to open without you."

/**
 * Guided setup for a new wallet: name it, save a backup, set a wallet passkey and turn on the app
 * lock.
 *
 * The wallet is created by [onCreateWallet] when the name step is confirmed, so a fresh install
 * never starts with a name the user did not choose. Every security step can be skipped: the screen
 * says what skipping costs, and Settings keeps the same options afterwards.
 */
@Composable
fun WalletSetupPage(
    node: NodeController,
    walletName: String?,
    walletEncrypted: Boolean,
    walletReady: Boolean,
    onCreateWallet: suspend (String) -> Unit,
    onFinished: () -> Unit,
    writeBackup: (suspend (Context, Uri, CharArray) -> Unit)? = null,
    sessionKey: Int = 0,
    walletLoadError: String? = null,
    onRetryWallet: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable(sessionKey) {
        mutableIntStateOf(if (walletName == null) WalletSetupSteps.NAME else WalletSetupSteps.BACKUP)
    }
    var working by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    LaunchedEffect(step) { scrollState.scrollTo(0) }

    // Name
    var name by rememberSaveable(sessionKey) { mutableStateOf(walletName.orEmpty()) }
    var nameError by remember { mutableStateOf<String?>(null) }
    var createdName by rememberSaveable(sessionKey) { mutableStateOf(walletName) }

    // Backup
    val backupPasswordState = remember { TextFieldState() }
    var backupSaved by remember { mutableStateOf(false) }
    var backupError by remember { mutableStateOf<String?>(null) }
    var backupUri by remember { mutableStateOf<Uri?>(null) }
    var backupVerification by remember { mutableStateOf<BackupVerification?>(null) }
    var backupVerifyError by remember { mutableStateOf<String?>(null) }
    var verifyingBackup by remember { mutableStateOf(false) }

    // Wallet passkey
    val passkeyState = remember { TextFieldState() }
    val passkeyConfirmState = remember { TextFieldState() }
    var passkeyError by remember { mutableStateOf<String?>(null) }
    // Tracked separately from the wallet's encrypted flag, which is re-read on every
    // composition below, so a wallet that becomes encrypted elsewhere is not missed.
    var passkeySetLocally by rememberSaveable(sessionKey) { mutableStateOf(false) }

    // App security
    val pinState = remember { TextFieldState() }
    val pinConfirmState = remember { TextFieldState() }
    var pinError by remember { mutableStateOf<String?>(null) }
    var appLockSet by remember { mutableStateOf(runCatching { AppAuthManager.hasPin(context) }.getOrDefault(false)) }
    val passkeyLength = 8
    // The flag from the host is read on every composition, so a wallet that is encrypted elsewhere
    // is not shown as "skipped" after this screen opened.
    val walletHasPasskey = walletEncrypted || passkeySetLocally

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DAT_FILE_MIME)
    ) { uri: Uri? ->
        if (uri == null) {
            working = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            working = true
            val passChars = backupPasswordState.text.toString().toCharArray()
            try {
                if (writeBackup != null) writeBackup(context, uri, passChars)
                else saveWalletBackupToUri(context, node, uri, passChars)
                backupUri = uri
                backupSaved = true
                backupError = null
                backupVerification = null
                backupVerifyError = null
                toast(context, "Encrypted wallet backup saved")
            } catch (t: Throwable) {
                backupError = t.message ?: "The backup could not be saved"
            } finally {
                passChars.fill('\u0000')
                working = false
            }
        }
    }

    BackHandler(enabled = !working) {
        when {
            // The wallet already exists by the backup step. Going back to the name step would
            // ask to create it again, so close setup and keep the created wallet active.
            step == WalletSetupSteps.BACKUP -> {
                backupPasswordState.edit { replace(0, length, "") }
                onFinished()
            }
            step == WalletSetupSteps.PASSKEY -> {
                backupPasswordState.edit { replace(0, length, "") }
                step = WalletSetupSteps.BACKUP
            }
            step == WalletSetupSteps.APP_LOCK || step == WalletSetupSteps.DONE -> onFinished()
            // The name step keeps the flow: a wallet with no name cannot be created.
        }
    }

    fun advance(from: Int) {
        if (working) return
        step = (from + 1).coerceAtMost(WalletSetupSteps.DONE)
    }

    MaterialTheme(colorScheme = Appearance.scheme()) {
        Surface(Modifier.fillMaxSize(), color = DarkBg) {
            Column(
                Modifier
                    .fillMaxSize()
                    // Keep content below the status bar and above the keyboard, so the
                    // Continue button is reachable when a text field is focused.
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(scrollState)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Set up your wallet", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Four short steps. Each security step is optional, and each one makes this wallet safer.",
                    color = DarkMuted,
                    fontSize = 12.sp
                )
                Text(
                    WalletSetupSteps.label(step),
                    color = if (step == WalletSetupSteps.BACKUP) Blue else Electric,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )

                when (step) {
                    WalletSetupSteps.NAME -> {
                        Text("Name your wallet", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            "This name shows on the Wallet screen and identifies this wallet on this device.",
                            color = DarkMuted,
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it; nameError = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Wallet name") },
                            singleLine = true,
                            enabled = createdName == null,
                            isError = nameError != null,
                            shape = RoundedCornerShape(14.dp)
                        )
                        Text(
                            "Use letters, digits, dots, dashes and underscores. Start with a letter or digit.",
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                        nameError?.let { Text(it, color = Danger, fontSize = 11.sp) }
                        Button(
                            onClick = {
                                if (createdName != null) {
                                    // Coming back from a later step must not create the same wallet again.
                                    advance(WalletSetupSteps.NAME)
                                } else {
                                    val checked = runCatching { node.validateWalletName(name) }
                                    val walletNameValue = checked.getOrNull()
                                    if (walletNameValue == null) {
                                        nameError = checked.exceptionOrNull()?.message ?: "Enter a wallet name"
                                    } else {
                                        scope.launch {
                                            working = true
                                            val outcome = runCatching { onCreateWallet(walletNameValue) }
                                            // Clear the busy flag first so advance() does not ignore the
                                            // successful step change.
                                            working = false
                                            outcome
                                                .onSuccess {
                                                    createdName = walletNameValue
                                                    name = walletNameValue
                                                    advance(WalletSetupSteps.NAME)
                                                }
                                                .onFailure {
                                                    nameError = it.message ?: "The wallet could not be created"
                                                }
                                        }
                                    }
                                }
                            },
                            enabled = !working,
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            shape = RoundedCornerShape(15.dp)
                        ) { Text(if (working) "Creating…" else "Continue") }
                        TextButton(onClick = { onFinished() }) {
                            Text("Cancel setup", color = DarkMuted, fontSize = 12.sp)
                        }
                    }

                    WalletSetupSteps.BACKUP -> {
                        RecommendationCard(SETUP_RECOMMENDATION, Blue)
                        Text("Save a backup", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            "The backup is an encrypted file of this wallet. Without one, a lost or broken " +
                                "phone loses the wallet for good.",
                            color = DarkMuted,
                            fontSize = 12.sp
                        )
                        if (!walletReady) {
                            WalletLoadStatus(walletLoadError, onRetryWallet, enabled = !working, accent = Blue)
                        }
                        OutlinedSecureTextField(
                            state = backupPasswordState,
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Backup password") },
                            inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                backupError = null
                                val raw = toString()
                                val filtered = filterPasswordInput(raw)
                                if (filtered != raw) replace(0, length, filtered)
                            },
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                            shape = RoundedCornerShape(14.dp)
                        )
                        Text(
                            "Use at least $MIN_BACKUP_PASSWORD_LENGTH characters. This password is separate " +
                                "from your wallet passkey, and it cannot be recovered.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        backupPasswordWarning(backupPasswordState.text.toString())?.let { warning ->
                            Text(warning, color = Color(0xFFE9B455), fontSize = 10.sp)
                        }
                        Button(
                            onClick = {
                                working = true
                                backupLauncher.launch("stohn-wallet-backup.dat")
                            },
                            enabled = walletReady && !working && !backupSaved &&
                                isValidBackupPassword(backupPasswordState.text.toString()),
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            shape = RoundedCornerShape(15.dp)
                        ) { Text(if (working) "Saving…" else "Choose location and save backup") }
                        Text(
                            "Android opens a file picker, so you choose the folder or drive for the backup.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        if (backupSaved) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, null, tint = Success, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    "Backup " + backupStatusText(true, backupVerification != null)
                                        .replaceFirstChar { it.lowercase() },
                                    color = Success,
                                    fontSize = 12.sp
                                )
                            }
                            Text(
                                "Saving is not proof of recovery. Verify the file you just saved, or use Test Backup in Settings, before you rely on it.",
                                color = DarkMuted,
                                fontSize = 10.sp
                            )
                            OutlinedButton(
                                onClick = {
                                    val uri = backupUri ?: return@OutlinedButton
                                    scope.launch {
                                        verifyingBackup = true
                                        val chars = backupPasswordState.text.toString().toCharArray()
                                        try {
                                            val verification = verifySavedBackup(context, node, uri, chars)
                                            backupVerification = verification
                                            backupVerifyError = null
                                            backupPasswordState.edit { replace(0, length, "") }
                                            toast(context, "Backup verified")
                                        } catch (t: Throwable) {
                                            backupVerification = null
                                            backupVerifyError = "${t.message ?: "The backup could not be verified"} (${failureCause(t)})"
                                        } finally {
                                            chars.fill('\u0000')
                                            verifyingBackup = false
                                        }
                                    }
                                },
                                enabled = backupUri != null && !verifyingBackup && !working &&
                                    isValidBackupPassword(backupPasswordState.text.toString()),
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text(if (verifyingBackup) "Verifying…" else "Verify backup") }
                            backupVerification?.let { v ->
                                Text(
                                    "Backup verified: ${v.walletBytes} bytes · SHA-256 ${v.walletSha256.take(12)}…",
                                    color = Success,
                                    fontSize = 11.sp
                                )
                            }
                            backupVerifyError?.let { Text("Verification failed: $it", color = Danger, fontSize = 11.sp) }
                        }
                        backupError?.let { Text("Backup failed: $it", color = Danger, fontSize = 11.sp) }
                        Button(
                            onClick = { backupPasswordState.edit { replace(0, length, "") }; advance(WalletSetupSteps.BACKUP) },
                            enabled = walletReady && !working,
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            shape = RoundedCornerShape(15.dp)
                        ) { Text("Continue") }
                        TextButton(
                            onClick = { backupPasswordState.edit { replace(0, length, "") }; advance(WalletSetupSteps.BACKUP) },
                            enabled = walletReady && !working
                        ) {
                            Text("Skip this step for now", color = DarkMuted, fontSize = 12.sp)
                        }
                    }

                    WalletSetupSteps.PASSKEY -> {
                        RecommendationCard(SETUP_RECOMMENDATION)
                        Text("Set a wallet passkey", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        if (walletHasPasskey) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, null, tint = Success, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("This wallet has a passkey", color = Success, fontSize = 12.sp)
                            }
                            Button(
                                onClick = { advance(WalletSetupSteps.PASSKEY) },
                                enabled = !working,
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text("Continue") }
                        } else {
                            Text(
                                "The passkey encrypts the wallet file on this device. Without one, anyone who " +
                                    "copies the file can read its keys.",
                                color = DarkMuted,
                                fontSize = 12.sp
                            )
                            SendingNeedsPasskeyNote()
                            if (!walletReady) {
                                WalletLoadStatus(walletLoadError, onRetryWallet, enabled = !working)
                            }
                            OutlinedSecureTextField(
                                state = passkeyState,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Passkey") },
                                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                    passkeyError = null
                                    val raw = toString()
                                    val filtered = filterPasswordInput(raw)
                                    if (filtered != raw) replace(0, length, filtered)
                                },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                                shape = RoundedCornerShape(14.dp)
                            )
                            OutlinedSecureTextField(
                                state = passkeyConfirmState,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Confirm passkey") },
                                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                    passkeyError = null
                                    val raw = toString()
                                    val filtered = filterPasswordInput(raw)
                                    if (filtered != raw) replace(0, length, filtered)
                                },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                                shape = RoundedCornerShape(14.dp)
                            )
                            Text(
                                "Use at least $passkeyLength characters. Letters, digits, spaces and symbols " +
                                    "are allowed.",
                                color = DarkMuted,
                                fontSize = 10.sp
                            )
                            passkeyError?.let { Text(it, color = Danger, fontSize = 11.sp) }
                            Button(
                                onClick = {
                                    when {
                                        passkeyState.text.length < passkeyLength ->
                                            passkeyError = "Use at least $passkeyLength characters"
                                        passkeyState.text.toString() != passkeyConfirmState.text.toString() ->
                                            passkeyError = "The passkeys do not match"
                                        else -> scope.launch {
                                            working = true
                                            val chars = passkeyState.text.toString().toCharArray()
                                            try {
                                                node.setWalletPassphrase(chars)
                                                passkeySetLocally = true
                                                passkeyState.edit { replace(0, length, "") }
                                                passkeyConfirmState.edit { replace(0, length, "") }
                                                passkeyError = null
                                                toast(context, "Wallet passkey set")
                                            } catch (t: Throwable) {
                                                passkeyError = t.message ?: "The passkey could not be set"
                                            } finally {
                                                chars.fill('\u0000')
                                                working = false
                                            }
                                        }
                                    }
                                },
                                enabled = !working && walletReady && passkeyState.text.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text(if (working) "Setting…" else "Set wallet passkey") }
                            // Skipping is allowed: the wallet can receive and show funds. It only keeps
                            // the send block, which the note above already names.
                            TextButton(
                                onClick = { advance(WalletSetupSteps.PASSKEY) },
                                enabled = walletReady && !working
                            ) {
                                Text("Skip for now (sending stays possible, but the file stays unencrypted)", color = DarkMuted, fontSize = 12.sp)
                            }
                        }
                    }

                    WalletSetupSteps.APP_LOCK -> {
                        RecommendationCard(SETUP_RECOMMENDATION)
                        Text("Protect the app", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        if (appLockSet) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, null, tint = Success, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("App lock is already on", color = Success, fontSize = 12.sp)
                            }
                            Button(
                                onClick = { advance(WalletSetupSteps.APP_LOCK) },
                                enabled = !working,
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text("Continue") }
                        } else {
                            Text(
                                "A ${AppAuthManager.pinLengthText()}-digit PIN opens the app. The PIN does not " +
                                    "encrypt the wallet file, so it is a second lock, not a replacement for the passkey.",
                                color = DarkMuted,
                                fontSize = 12.sp
                            )
                            OutlinedSecureTextField(
                                state = pinState,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("PIN (${AppAuthManager.pinLengthText()} digits)") },
                                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                    pinError = null
                                    val raw = toString()
                                    val filtered = filterPinInput(raw)
                                    if (filtered != raw) replace(0, length, filtered)
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = RoundedCornerShape(14.dp)
                            )
                            OutlinedSecureTextField(
                                state = pinConfirmState,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Confirm PIN") },
                                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                    pinError = null
                                    val raw = toString()
                                    val filtered = filterPinInput(raw)
                                    if (filtered != raw) replace(0, length, filtered)
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = RoundedCornerShape(14.dp)
                            )
                            Text(
                                "Fingerprint or face unlock can be turned on later in Settings, then Security.",
                                color = DarkMuted,
                                fontSize = 10.sp
                            )
                            pinError?.let { Text(it, color = Danger, fontSize = 11.sp) }
                            Button(
                                onClick = {
                                    val pinValue = pinState.text.toString()
                                    val pinConfirmValue = pinConfirmState.text.toString()
                                    if (!isValidPinSetup(pinValue, pinConfirmValue)) {
                                        pinError =
                                            "The PINs must match and be ${AppAuthManager.pinLengthText()} digits"
                                    } else {
                                        runCatching {
                                            AppAuthManager.setPin(context, pinValue)
                                        }
                                            .onSuccess { saved ->
                                                if (saved) {
                                                    pinState.edit { replace(0, length, "") }
                                                    pinConfirmState.edit { replace(0, length, "") }
                                                    pinError = null
                                                    appLockSet = true
                                                    toast(context, "App lock is on")
                                                } else {
                                                    pinError = "The PIN could not be saved. Try again."
                                                }
                                            }
                                            .onFailure {
                                                pinError = it.message ?: "The PIN could not be saved"
                                            }
                                    }
                                },
                                enabled = !working && pinState.text.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text("Turn on app lock") }
                            TextButton(
                                onClick = { advance(WalletSetupSteps.APP_LOCK) },
                                enabled = !working
                            ) {
                                Text("Skip this step for now", color = DarkMuted, fontSize = 12.sp)
                            }
                        }
                    }

                    else -> {
                        SetupCompletionScreen(
                            backupSaved = backupSaved,
                            backupVerified = backupVerification != null,
                            walletHasPasskey = walletHasPasskey,
                            appLockSet = appLockSet,
                            createdName = createdName,
                            onFinished = onFinished
                        )
                    }
                }
            }
        }
    }
}

/** The one wording both the backup step and the completion summary use for the backup state. */
internal fun backupStatusText(saved: Boolean, verified: Boolean): String = when {
    !saved -> "Skipped"
    verified -> "Saved and verified"
    else -> "Saved, not verified"
}

/**
 * The final setup summary. It states plainly whether the backup was saved and verified, so the
 * completion screen cannot claim more than the backup step proved.
 */
@Composable
internal fun SetupCompletionScreen(
    backupSaved: Boolean,
    backupVerified: Boolean,
    walletHasPasskey: Boolean,
    appLockSet: Boolean,
    createdName: String?,
    onFinished: () -> Unit
) {
    Text("Your wallet is ready", fontWeight = FontWeight.Bold, fontSize = 17.sp)
    createdName?.let { set ->
        Text("Wallet name · $set", color = DarkMuted, fontSize = 12.sp)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (backupSaved) Icons.Default.CheckCircle else Icons.Default.Info,
            null,
            tint = if (backupSaved) Success else DarkMuted,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text("Backup", fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(
            backupStatusText(backupSaved, backupVerified),
            color = if (backupSaved) Success else DarkMuted,
            fontSize = 11.sp
        )
    }
    SetupSummaryRow("Wallet passkey", walletHasPasskey)
    SetupSummaryRow("App lock", appLockSet)
    if (!backupSaved) {
        Text(
            "No backup was saved. A lost or broken phone loses this wallet for good. Save one later in Settings, then Security.",
            color = Danger,
            fontSize = 11.sp
        )
    }
    // The setup text and the send rule must tell the same story: a wallet with no passkey can
    // receive and send, but its file stays unencrypted.
    if (!walletHasPasskey) SendingNeedsPasskeyNote()
    Text(
        "You can change any of these later. Open Settings, then Security.",
        color = DarkMuted,
        fontSize = 11.sp
    )
    Button(
        onClick = onFinished,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(15.dp)
    ) { Text("Open my wallet") }
}

/**
 * Reopens the backup the user just saved, copies it into app-private cache and proves it decrypts
 * and unpacks. The live wallet is never touched. Throws on a wrong password or a bad container.
 */
internal suspend fun verifySavedBackup(
    context: Context,
    node: NodeController,
    uri: Uri,
    password: CharArray
): BackupVerification {
    val staged = BackupStagingCleanup.verificationStagingFile(context.cacheDir)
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
        return node.verifyWalletBackup(staged, password)
    } finally {
        if (!staged.delete() && staged.exists()) {
            Log.w("WalletSetupScreen", "verification staging cleanup failed")
        }
        password.fill('\u0000')
    }
}

/**
 * States the rule the node controller enforces: a wallet with no passkey can receive and show
 * funds, and it can still send, but its file stays unencrypted.
 */
@Composable
private fun SendingNeedsPasskeyNote() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2A1114)),
        border = BorderStroke(1.dp, Danger)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("No wallet passkey", color = Danger, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            Text(
                "Without a passkey this wallet can still receive and send coins, but its file stays " +
                    "unencrypted, so anyone who gets it can read its keys. Set a passkey in Settings, " +
                    "then Security, to protect it.",
                color = DarkMuted,
                fontSize = 11.sp
            )
        }
    }
}

/** A recommendation the user may ignore, said once and then left alone. */
@Composable
private fun RecommendationCard(message: String, accent: Color = Electric) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
        border = BorderStroke(1.dp, accent)
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Info, null, tint = accent, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(message, color = accent, fontSize = 11.sp)
        }
    }
}

@Composable
private fun WorkingRow(message: String, accent: Color = Electric) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
        Spacer(Modifier.width(8.dp))
        Text(message, color = DarkMuted, fontSize = 11.sp)
    }
}

/** Shows why the wallet could not be opened and offers Retry instead of waiting forever. */
@Composable
private fun WalletLoadStatus(error: String?, onRetry: (() -> Unit)?, enabled: Boolean, accent: Color = Electric) {
    if (error != null) {
        Text("Could not open your wallet: $error", color = Danger, fontSize = 11.sp)
        if (onRetry != null) {
            OutlinedButton(
                onClick = onRetry,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(15.dp)
            ) { Text("Retry") }
        }
    } else {
        WorkingRow("Waiting for your wallet to open…", accent)
    }
}

@Composable
private fun SetupSummaryRow(label: String, done: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (done) Icons.Default.CheckCircle else Icons.Default.Info,
            null,
            tint = if (done) Success else DarkMuted,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(if (done) "Done" else "Skipped", color = if (done) Success else DarkMuted, fontSize = 11.sp)
    }
}
