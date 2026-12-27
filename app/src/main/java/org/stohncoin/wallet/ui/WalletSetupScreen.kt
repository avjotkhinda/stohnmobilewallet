package org.stohncoin.wallet.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.security.AppAuthManager
import java.io.File

/**
 * The steps of the guided wallet setup. The order is fixed: the wallet must exist before it can be
 * backed up or given a passkey, and the app lock comes last so its PIN is the final thing the user
 * sets.
 */
private object WalletSetupSteps {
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
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable {
        mutableIntStateOf(if (walletName == null) WalletSetupSteps.NAME else WalletSetupSteps.BACKUP)
    }
    var working by remember { mutableStateOf(false) }

    // Name
    var name by rememberSaveable { mutableStateOf(walletName.orEmpty()) }
    var nameError by remember { mutableStateOf<String?>(null) }
    var createdName by rememberSaveable { mutableStateOf(walletName) }

    // Backup
    var backupPassword by remember { mutableStateOf("") }
    var backupSaved by remember { mutableStateOf(false) }
    var backupError by remember { mutableStateOf<String?>(null) }

    // Wallet passkey
    var passkey by remember { mutableStateOf("") }
    var passkeyConfirm by remember { mutableStateOf("") }
    var passkeyError by remember { mutableStateOf<String?>(null) }
    var passkeySet by remember { mutableStateOf(walletEncrypted) }

    // App security
    var pin by remember { mutableStateOf("") }
    var pinConfirm by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var wantBiometric by remember { mutableStateOf(false) }
    var appLockSet by remember { mutableStateOf(runCatching { AppAuthManager.hasPin(context) }.getOrDefault(false)) }
    val biometricAvailable = remember(context) {
        runCatching {
            BiometricManager.from(context)
                .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                BiometricManager.BIOMETRIC_SUCCESS
        }.getOrDefault(false)
    }
    val passkeyLength = 8

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DAT_FILE_MIME)
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val password = backupPassword
        val encryptedFile = File(context.cacheDir, "stohn-setup-backup-${System.currentTimeMillis()}.dat")
        val passChars = password.toCharArray()
        scope.launch {
            working = true
            try {
                node.createWalletBackup(encryptedFile, passChars)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { output ->
                        encryptedFile.inputStream().use { it.copyTo(output) }
                    } ?: error("Unable to write the backup file")
                }
                backupSaved = true
                backupError = null
                backupPassword = ""
                toast(context, "Encrypted wallet backup saved")
            } catch (t: Throwable) {
                discardCreatedDocument(context, uri)
                backupError = t.message ?: "The backup could not be saved"
            } finally {
                passChars.fill('\u0000')
                encryptedFile.delete()
                working = false
            }
        }
    }

    BackHandler(enabled = true) {
        when {
            step in WalletSetupSteps.BACKUP until WalletSetupSteps.APP_LOCK -> step--
            step == WalletSetupSteps.APP_LOCK || step == WalletSetupSteps.DONE -> onFinished()
            // The name step keeps the flow: a wallet with no name cannot be created.
        }
    }

    fun advance(from: Int) {
        step = (from + 1).coerceAtMost(WalletSetupSteps.DONE)
    }

    MaterialTheme(colorScheme = DarkScheme) {
        Surface(Modifier.fillMaxSize(), color = DarkBg) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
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
                    color = Electric,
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
                                val checked = runCatching { node.validateWalletName(name) }
                                val walletNameValue = checked.getOrNull()
                                if (walletNameValue == null) {
                                    nameError = checked.exceptionOrNull()?.message ?: "Enter a wallet name"
                                } else {
                                    scope.launch {
                                        working = true
                                        runCatching { onCreateWallet(walletNameValue) }
                                            .onSuccess {
                                                createdName = walletNameValue
                                                name = walletNameValue
                                                advance(WalletSetupSteps.NAME)
                                            }
                                            .onFailure {
                                                nameError = it.message ?: "The wallet could not be created"
                                            }
                                        working = false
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
                        RecommendationCard(SETUP_RECOMMENDATION)
                        Text("Save a backup", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            "The backup is an encrypted file of this wallet. Without one, a lost or broken " +
                                "phone loses the wallet for good.",
                            color = DarkMuted,
                            fontSize = 12.sp
                        )
                        if (!walletReady) {
                            WorkingRow("Waiting for your wallet to open…")
                        }
                        OutlinedTextField(
                            value = backupPassword,
                            onValueChange = { backupPassword = filterPasswordInput(it); backupError = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Backup password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(autoCorrect = false),
                            shape = RoundedCornerShape(14.dp)
                        )
                        Text(
                            "Use at least $MIN_BACKUP_PASSWORD_LENGTH characters. This password is separate " +
                                "from your wallet passkey, and it cannot be recovered.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        backupPasswordWarning(backupPassword)?.let { warning ->
                            Text(warning, color = Color(0xFFE9B455), fontSize = 10.sp)
                        }
                        Button(
                            onClick = { backupLauncher.launch("stohn-wallet-backup.dat") },
                            enabled = walletReady && !working && !backupSaved &&
                                isValidBackupPassword(backupPassword),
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
                                Text("Backup saved", color = Success, fontSize = 12.sp)
                            }
                        }
                        backupError?.let { Text("Backup failed: $it", color = Danger, fontSize = 11.sp) }
                        Button(
                            onClick = { advance(WalletSetupSteps.BACKUP) },
                            enabled = !working && (backupSaved || !walletReady),
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            shape = RoundedCornerShape(15.dp)
                        ) { Text("Continue") }
                        TextButton(onClick = { advance(WalletSetupSteps.BACKUP) }) {
                            Text("Skip this step for now", color = DarkMuted, fontSize = 12.sp)
                        }
                    }

                    WalletSetupSteps.PASSKEY -> {
                        RecommendationCard(SETUP_RECOMMENDATION)
                        Text("Set a wallet passkey", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        if (passkeySet) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, null, tint = Success, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("This wallet has a passkey", color = Success, fontSize = 12.sp)
                            }
                            Button(
                                onClick = { advance(WalletSetupSteps.PASSKEY) },
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text("Continue") }
                        } else {
                            Text(
                                "The passkey encrypts the wallet file on this device. Without it, anyone who " +
                                    "copies the file can read its keys, and this app will not send from the wallet.",
                                color = DarkMuted,
                                fontSize = 12.sp
                            )
                            if (!walletReady) WorkingRow("Waiting for your wallet to open…")
                            OutlinedTextField(
                                value = passkey,
                                onValueChange = { passkey = filterPasswordInput(it); passkeyError = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Passkey") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(autoCorrect = false),
                                shape = RoundedCornerShape(14.dp)
                            )
                            OutlinedTextField(
                                value = passkeyConfirm,
                                onValueChange = { passkeyConfirm = filterPasswordInput(it); passkeyError = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Confirm passkey") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(autoCorrect = false),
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
                                        passkey.length < passkeyLength ->
                                            passkeyError = "Use at least $passkeyLength characters"
                                        passkey != passkeyConfirm ->
                                            passkeyError = "The passkeys do not match"
                                        else -> scope.launch {
                                            working = true
                                            val chars = passkey.toCharArray()
                                            try {
                                                node.setWalletPassphrase(chars)
                                                passkeySet = true
                                                passkey = ""
                                                passkeyConfirm = ""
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
                                enabled = !working && walletReady && passkey.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text(if (working) "Setting…" else "Set wallet passkey") }
                            TextButton(onClick = { advance(WalletSetupSteps.PASSKEY) }) {
                                Text("Skip this step for now", color = DarkMuted, fontSize = 12.sp)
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
                            OutlinedTextField(
                                value = pin,
                                onValueChange = { pin = filterPinInput(it); pinError = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("PIN (${AppAuthManager.pinLengthText()} digits)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = RoundedCornerShape(14.dp)
                            )
                            OutlinedTextField(
                                value = pinConfirm,
                                onValueChange = { pinConfirm = filterPinInput(it); pinError = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Confirm PIN") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = RoundedCornerShape(14.dp)
                            )
                            if (biometricAvailable) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = wantBiometric,
                                        onCheckedChange = { wantBiometric = it },
                                        colors = CheckboxDefaults.colors(checkedColor = Blue)
                                    )
                                    Text("Also unlock with my fingerprint or face", fontSize = 12.sp)
                                }
                            }
                            pinError?.let { Text(it, color = Danger, fontSize = 11.sp) }
                            Button(
                                onClick = {
                                    if (!isValidPinSetup(pin, pinConfirm)) {
                                        pinError =
                                            "The PINs must match and be ${AppAuthManager.pinLengthText()} digits"
                                    } else {
                                        runCatching {
                                            AppAuthManager.setPin(context, pin)
                                            if (wantBiometric) {
                                                AppAuthManager.setBiometricEnabled(context, true)
                                            }
                                        }
                                            .onSuccess {
                                                pin = ""
                                                pinConfirm = ""
                                                pinError = null
                                                appLockSet = true
                                                toast(context, "App lock is on")
                                            }
                                            .onFailure {
                                                pinError = it.message ?: "The PIN could not be saved"
                                            }
                                    }
                                },
                                enabled = !working && pin.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().height(50.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) { Text("Turn on app lock") }
                            TextButton(onClick = { advance(WalletSetupSteps.APP_LOCK) }) {
                                Text("Skip this step for now", color = DarkMuted, fontSize = 12.sp)
                            }
                        }
                    }

                    else -> {
                        Text("Your wallet is ready", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        createdName?.let { set ->
                            Text("Wallet name · $set", color = DarkMuted, fontSize = 12.sp)
                        }
                        SetupSummaryRow("Backup saved", backupSaved)
                        SetupSummaryRow("Wallet passkey", passkeySet)
                        SetupSummaryRow("App lock", appLockSet)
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
                }
            }
        }
    }
}

/** A recommendation the user may ignore, said once and then left alone. */
@Composable
private fun RecommendationCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
        border = BorderStroke(1.dp, Electric)
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Info, null, tint = Electric, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(message, color = Electric, fontSize = 11.sp)
        }
    }
}

@Composable
private fun WorkingRow(message: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Electric)
        Spacer(Modifier.width(8.dp))
        Text(message, color = DarkMuted, fontSize = 11.sp)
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

/** Removes the empty document a save picker created when the save does not finish. */
internal suspend fun discardCreatedDocument(context: Context, uri: Uri) {
    withContext(Dispatchers.IO) {
        val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            .getOrDefault(false)
        if (!deleted) runCatching { context.contentResolver.delete(uri, null, null) }
    }
}
