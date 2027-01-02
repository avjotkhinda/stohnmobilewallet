package org.stohncoin.wallet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.stohncoin.wallet.security.AppAuthManager

/** How the user proves they may delete a wallet. */
internal enum class WalletDeleteAuthMode { PIN, PASSKEY }

internal data class WalletDeleteAuthRequest(
    val walletName: String,
    val mode: WalletDeleteAuthMode
)

/** What the delete flow must do before it can continue. */
internal sealed interface WalletDeleteAuthDecision {
    data class Authenticate(val request: WalletDeleteAuthRequest) : WalletDeleteAuthDecision
    data class Blocked(val message: String) : WalletDeleteAuthDecision
}

/** Picks the PIN, the wallet passkey, or a refusal from the wallet's protection state. */
internal fun decideWalletDeleteAuth(
    walletName: String,
    hasPin: Boolean,
    nodeRunning: Boolean,
    walletEncrypted: Boolean?
): WalletDeleteAuthDecision = when {
    hasPin -> WalletDeleteAuthDecision.Authenticate(WalletDeleteAuthRequest(walletName, WalletDeleteAuthMode.PIN))
    walletEncrypted == true -> WalletDeleteAuthDecision.Authenticate(
        WalletDeleteAuthRequest(walletName, WalletDeleteAuthMode.PASSKEY)
    )
    !nodeRunning -> WalletDeleteAuthDecision.Blocked(
        "Set an app-lock PIN before deleting a wallet whose protection cannot be checked while the node is stopped."
    )
    walletEncrypted == false -> WalletDeleteAuthDecision.Blocked(
        "Set an app-lock PIN before deleting an unencrypted wallet."
    )
    else -> WalletDeleteAuthDecision.Blocked(
        "Could not check the wallet protection. Set an app-lock PIN and try again."
    )
}

/** Asks for the app-lock PIN or the wallet passkey before a permanent wallet delete. */
@Composable
internal fun WalletDeleteAuthDialog(
    request: WalletDeleteAuthRequest,
    verifyPin: (String) -> AppAuthManager.PinVerdict,
    verifyPasskey: suspend (CharArray) -> Boolean,
    onDismiss: () -> Unit,
    onAuthorized: () -> Unit
) {
    var secret by remember(request.walletName, request.mode) { mutableStateOf("") }
    var error by remember(request.walletName, request.mode) { mutableStateOf<String?>(null) }
    var working by remember(request.walletName, request.mode) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val isPin = request.mode == WalletDeleteAuthMode.PIN

    fun reject(message: String) {
        error = message
        working = false
    }

    AlertDialog(
        onDismissRequest = { if (!working) { secret = ""; onDismiss() } },
        title = { Text("Confirm wallet deletion", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (isPin) "Enter your app-lock PIN to delete wallet '${request.walletName}'."
                    else "Enter the wallet passkey for '${request.walletName}' to delete it.",
                    fontSize = 12.sp
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { raw ->
                        secret = if (isPin) filterPinInput(raw) else filterPasswordInput(raw)
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (isPin) "App-lock PIN" else "Wallet passkey") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = if (isPin) {
                        KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                    } else {
                        KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
                    },
                    enabled = !working
                )
                error?.let { Text(it, color = Danger, fontSize = 11.sp) }
            }
        },
        confirmButton = {
            Button(
                enabled = !working && secret.isNotEmpty(),
                onClick = {
                    if (isPin) {
                        when (val verdict = verifyPin(secret)) {
                            AppAuthManager.PinVerdict.Success -> {
                                secret = ""
                                onAuthorized()
                            }
                            AppAuthManager.PinVerdict.Incorrect -> reject("Incorrect PIN")
                            is AppAuthManager.PinVerdict.Blocked -> {
                                secret = ""
                                val seconds = (verdict.retryAfterMillis / 1000L).coerceAtLeast(1L)
                                reject("Too many attempts. Try again in $seconds s")
                            }
                            AppAuthManager.PinVerdict.Unavailable -> reject("PIN check is unavailable on this device")
                        }
                    } else {
                        working = true
                        val chars = secret.toCharArray()
                        secret = ""
                        scope.launch {
                            val ok = runCatching { verifyPasskey(chars) }.getOrDefault(false)
                            chars.fill('\u0000')
                            if (ok) onAuthorized() else reject("Incorrect wallet passkey")
                        }
                    }
                }
            ) { Text(if (working) "Checking…" else "Delete") }
        },
        dismissButton = {
            TextButton(
                onClick = { secret = ""; onDismiss() },
                enabled = !working
            ) { Text("Cancel") }
        }
    )
}
