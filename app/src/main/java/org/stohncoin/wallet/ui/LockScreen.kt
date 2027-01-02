package org.stohncoin.wallet.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.delay
import org.stohncoin.wallet.security.AppAuthManager
import org.stohncoin.wallet.security.BiometricKey

/** Shown when a biometric attempt failed in a way that needs the user to set it up again. */
internal const val BIOMETRIC_RESET_MESSAGE =
    "Biometric unlock failed and was turned off. Set it up again in Security."

/** Shown when the failed biometric setting could not be saved, so state stays unchanged. */
internal const val BIOMETRIC_RESET_SAVE_FAILED_MESSAGE =
    "Biometric unlock failed and the setting could not be saved. Use your PIN."

/**
 * Handles a failed biometric cipher: turns the preference off, deletes the unusable key and
 * returns the message for the lock screen. When the preference save fails, neither the stored
 * preference nor the key is changed. The actions are parameters so a JVM test can pin the order
 * and the message without an Android Keystore.
 */
internal fun recoverBiometricAfterFailure(turnOff: () -> Boolean, deleteKey: () -> Unit): String {
    if (!turnOff()) return BIOMETRIC_RESET_SAVE_FAILED_MESSAGE
    deleteKey()
    return BIOMETRIC_RESET_MESSAGE
}

/**
 * Gate shown on cold start and after the app returns from a background period longer than the
 * configured grace. PIN entry is throttled; biometric is only offered when a PIN backs it up.
 */
@Composable
fun LockScreen(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val pinState = rememberTextFieldState()
    var error by remember { mutableStateOf<String?>(null) }
    var blockedMillis by remember { mutableLongStateOf(0L) }
    // Read once: false means the keystore could not hand over the encrypted store at all. The
    // lock then cannot be satisfied, so the screen says so instead of showing a PIN pad that
    // could never succeed. Retrying re-attempts the keystore, because the failure can be
    // transient - a device that has not been unlocked since boot, for instance.
    var storeAvailable by remember { mutableStateOf(AppAuthManager.isStoreAvailable(context)) }
    val hasPin = remember(storeAvailable) { AppAuthManager.hasPin(context) }
    var biometricEnabled by remember(storeAvailable) { mutableStateOf(AppAuthManager.isBiometricEnabled(context)) }

    fun resetBiometricAfterFailure() {
        val turnedOff = AppAuthManager.setBiometricEnabled(context, false)
        error = recoverBiometricAfterFailure(
            turnOff = { turnedOff },
            deleteKey = BiometricKey::delete
        )
        if (turnedOff) biometricEnabled = false
    }

    fun showBiometric() {
        if (!hasPin) return
        val activity = context as? FragmentActivity ?: return
        val executor = ContextCompat.getMainExecutor(context)
        // A CryptoObject needs a strong (Class 3) biometric; device credentials cannot carry one.
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
        if (BiometricManager.from(context).canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // Device credential alone cannot carry a CryptoObject, so it cannot gate access. Tell
            // the user instead of failing silently.
            if (BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS) {
                toast(context, "Biometric unlock requires a fingerprint or face unlock. Use your PIN.")
            }
            return
        }
        // The key is created on first use, so a user who enabled biometric on an older release
        // needs no extra setup; a key invalidated by an enrollment change is replaced here.
        val cipher = BiometricKey.createCipher() ?: run {
            resetBiometricAfterFailure()
            return
        }
        val prompt = BiometricPrompt(activity, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                // Gate access on the cipher the prompt returned: the Keystore completes the
                // operation only after a strong biometric authenticated this key.
                if (BiometricKey.complete(result.cryptoObject?.cipher)) {
                    blockedMillis = 0L
                    error = null
                    onUnlocked()
                } else {
                    // The prompt succeeded but the Keystore could not complete the cipher (for
                    // example, the key was invalidated again). Retrying would fail the same way,
                    // so turn biometric off and ask the user to set it up again.
                    resetBiometricAfterFailure()
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                // Cancelling the system prompt falls back to the PIN field; never unlock on error.
                if (errorCode != BiometricPrompt.ERROR_USER_CANCELED && errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                    error = errString.toString()
                }
            }
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Stohn Wallet")
                .setSubtitle("Authenticate to access your wallet")
                .setAllowedAuthenticators(authenticators)
                .build(),
            BiometricPrompt.CryptoObject(cipher)
        )
    }

    LaunchedEffect(Unit) {
        if (biometricEnabled) showBiometric()
    }
    LaunchedEffect(blockedMillis) {
        while (blockedMillis > 0L) {
            delay(1000)
            blockedMillis = (blockedMillis - 1000L).coerceAtLeast(0L)
        }
    }

    LockScreenContent(
        hasPin = hasPin,
        biometricEnabled = biometricEnabled,
        pinState = pinState,
        onPinChange = { error = null },
        error = error,
        blockedMillis = blockedMillis,
        onUnlock = {
            when (val verdict = AppAuthManager.submitPin(context, pinState.text.toString())) {
                is AppAuthManager.PinVerdict.Success -> {
                    pinState.edit { replace(0, length, "") }
                    error = null
                    blockedMillis = 0L
                    onUnlocked()
                }
                is AppAuthManager.PinVerdict.Incorrect -> {
                    pinState.edit { replace(0, length, "") }
                    error = "Incorrect PIN"
                }
                is AppAuthManager.PinVerdict.Blocked -> {
                    pinState.edit { replace(0, length, "") }
                    blockedMillis = verdict.retryAfterMillis
                    error = "Too many attempts"
                }
                is AppAuthManager.PinVerdict.Unavailable -> {
                    // The store went away between composition and submission: refuse, never grant.
                    pinState.edit { replace(0, length, "") }
                    error = null
                    storeAvailable = false
                }
            }
        },
        onBiometric = { showBiometric() },
        storeAvailable = storeAvailable,
        onRetryStore = { storeAvailable = AppAuthManager.isStoreAvailable(context) }
    )
}

/**
 * The lock gate as a pure function of its state.
 *
 * Split out of [LockScreen] so it can be rendered and asserted on in a JVM test: [LockScreen]
 * reads the AppAuthManager store, which needs the Android keystore and therefore a device.
 */
@Composable
internal fun LockScreenContent(
    hasPin: Boolean,
    biometricEnabled: Boolean,
    pinState: TextFieldState,
    error: String?,
    blockedMillis: Long,
    onUnlock: () -> Unit,
    onBiometric: () -> Unit,
    storeAvailable: Boolean = true,
    onRetryStore: () -> Unit = {},
    onPinChange: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF02070D))
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Default.Lock, contentDescription = null, tint = Color(0xFF4F9BFF), modifier = Modifier.height(64.dp))
        Spacer(modifier = Modifier.height(24.dp))
        Text("Stohn Wallet Locked", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(modifier = Modifier.height(8.dp))
        Text("Authenticate to unlock", fontSize = 14.sp, color = Color(0xFF9CA3AF))
        Spacer(modifier = Modifier.height(32.dp))

        if (storeAvailable && hasPin) {
            val pinInputTransformation = InputTransformation {
                val wasEdit = originalText.toString() != toString()
                val filtered = filterPinInput(toString())
                if (filtered != toString()) {
                    replace(0, length, filtered)
                }
                if (wasEdit) {
                    onPinChange()
                }
            }
            OutlinedSecureTextField(
                state = pinState,
                label = { Text("Enter PIN") },
                inputTransformation = pinInputTransformation,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false, capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                isError = error != null,
                enabled = blockedMillis == 0L
            )
            error?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(it, color = Color(0xFFFF665F), fontSize = 12.sp)
            }
            if (blockedMillis > 0L) {
                Text(
                    "Try again in ${(blockedMillis / 1000L) + 1L}s",
                    color = Color(0xFF9CA3AF),
                    fontSize = 12.sp
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = onUnlock,
                modifier = Modifier.fillMaxWidth(),
                // Any non-empty PIN can be submitted: a new PIN must be six digits, but a shorter
                // PIN set by an earlier release still verifies in AppAuthManager.submitPin.
                enabled = pinState.text.isNotEmpty() && blockedMillis == 0L
            ) {
                Text("Unlock")
            }
        }

        if (storeAvailable && biometricEnabled) {
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(
                onClick = onBiometric,
                modifier = Modifier.fillMaxWidth(),
                enabled = blockedMillis == 0L
            ) {
                Icon(Icons.Default.Fingerprint, contentDescription = null)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Use Biometric/Device Unlock")
            }
        }

        if (!storeAvailable) {
            Text(
                "This device cannot open the app lock's encrypted storage, so the wallet stays locked.",
                color = Color(0xFFFF665F),
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(onClick = onRetryStore, modifier = Modifier.fillMaxWidth()) {
                Text("Try again")
            }
        }
    }
}
