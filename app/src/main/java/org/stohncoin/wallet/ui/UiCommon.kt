package org.stohncoin.wallet.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.content.Intent
import android.util.Log
import android.widget.Toast
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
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
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import org.stohncoin.wallet.R
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.security.AppAuthManager
import java.io.File

val DarkBg = Color(0xFF030A18)


val DarkSurface = Color(0xFF091522)


val DarkSurface2 = Color(0xFF102235)


val DarkText = Color(0xFFF4F8FF)


val DarkMuted = Color(0xFFB7C8DF)


val StohnBlue = Color(0xFF1687FF)
val StohnElectric = Color(0xFF62C8FF)

// Theme-aware accent colors: these read the selected theme during composition, so switching
// themes updates every screen that uses them without separate plumbing.
val Blue: Color get() = Appearance.scheme().primary
val Electric: Color get() = Appearance.scheme().secondary





val Success = Color(0xFF31D49A)


val Danger = Color(0xFFFF665F)


val DarkScheme = darkColorScheme(
    primary = StohnBlue,
    secondary = StohnElectric,
    background = DarkBg,
    surface = DarkSurface,
    onBackground = DarkText,
    onSurface = DarkText,
    onSurfaceVariant = DarkMuted
)

val MidnightScheme = darkColorScheme(
    primary = Color(0xFF9B7BFF),
    secondary = Color(0xFFBFA8FF),
    background = DarkBg,
    surface = DarkSurface,
    onBackground = DarkText,
    onSurface = DarkText,
    onSurfaceVariant = DarkMuted
)

val OceanScheme = darkColorScheme(
    primary = Color(0xFF00B4D8),
    secondary = Color(0xFF90E0EF),
    background = DarkBg,
    surface = DarkSurface,
    onBackground = DarkText,
    onSurface = DarkText,
    onSurfaceVariant = DarkMuted
)

val AmberScheme = darkColorScheme(
    primary = Color(0xFFFFB347),
    secondary = Color(0xFFFFD6A5),
    background = DarkBg,
    surface = DarkSurface,
    onBackground = DarkText,
    onSurface = DarkText,
    onSurfaceVariant = DarkMuted
)

/** App-wide appearance state, persisted in SharedPreferences and observed by Compose. */
object Appearance {
    data class Theme(val name: String, val scheme: androidx.compose.material3.ColorScheme)
    val themes: List<Theme> = listOf(
        Theme("Stohn Blue", DarkScheme),
        Theme("Midnight", MidnightScheme),
        Theme("Ocean", OceanScheme),
        Theme("Amber", AmberScheme)
    )
    val themeIndex = mutableStateOf(0)
    val animationEnabled = mutableStateOf(true)
    fun scheme(): androidx.compose.material3.ColorScheme = themes[themeIndex.value.coerceIn(themes.indices)].scheme
    fun load(context: android.content.Context) {
        val prefs = context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE)
        themeIndex.value = prefs.getInt("themeIndex", 0).coerceIn(themes.indices)
        animationEnabled.value = prefs.getBoolean("animationEnabled", true)
    }
    fun setTheme(context: android.content.Context, index: Int) {
        themeIndex.value = index.coerceIn(themes.indices)
        context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE).edit().putInt("themeIndex", themeIndex.value).apply()
    }
    fun setAnimation(context: android.content.Context, enabled: Boolean) {
        animationEnabled.value = enabled
        context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE).edit().putBoolean("animationEnabled", enabled).apply()
    }
}

/** Keeps only digits and caps the length, so a PIN field never feeds a bad PIN to the lock. */
internal fun filterPinInput(raw: String, maxLength: Int = AppAuthManager.MAX_PIN_LENGTH): String =
    raw.filter { it.isDigit() }.take(maxLength)

/**
 * Keeps printable characters, including spaces and symbols, for passkeys and backup passwords.
 * Control characters are dropped and the length is capped so a paste cannot grow without bound.
 */
internal const val MAX_PASSWORD_LENGTH = 256
internal fun filterPasswordInput(raw: String): String =
    raw.filter { !it.isISOControl() }.take(MAX_PASSWORD_LENGTH)

/** Minimum length accepted for a new backup password in the UI. */
internal const val MIN_BACKUP_PASSWORD_LENGTH = 10

/**
 * A strength hint for a backup password, or null when it looks strong enough. Length and a mix
 * of character kinds are checked; this warns, it does not block.
 */
internal fun backupPasswordWarning(password: String): String? {
    if (password.length < MIN_BACKUP_PASSWORD_LENGTH) {
        return "Use at least $MIN_BACKUP_PASSWORD_LENGTH characters."
    }
    val kinds = listOf(
        password.any { it.isLowerCase() },
        password.any { it.isUpperCase() },
        password.any { it.isDigit() },
        password.any { !it.isLetterOrDigit() }
    ).count { it }
    if (password.length < 16 || kinds < 3) {
        return "Weak password: use a longer random passphrase with mixed letters, digits and symbols."
    }
    return null
}

/** True when a backup password meets the UI minimum. */
internal fun isValidBackupPassword(password: String): Boolean =
    password.length >= MIN_BACKUP_PASSWORD_LENGTH

/** True when a new PIN has the right length, matches its confirmation and uses digits only. */
internal fun isValidPinSetup(pin: String, confirmPin: String): Boolean =
    pin.length in AppAuthManager.MIN_PIN_LENGTH..AppAuthManager.MAX_PIN_LENGTH &&
        pin == confirmPin && pin.all { it.isDigit() }

/** Message for a failed current-PIN check, or null when the PIN was accepted. */
internal fun pinCheckError(verdict: AppAuthManager.PinVerdict): String? = when (verdict) {
    AppAuthManager.PinVerdict.Success -> null
    AppAuthManager.PinVerdict.Incorrect -> "Incorrect current PIN"
    is AppAuthManager.PinVerdict.Blocked -> {
        val seconds = ((verdict.retryAfterMillis + 999L) / 1000L).coerceAtLeast(1L)
        "Too many attempts. Try again in $seconds seconds."
    }
    AppAuthManager.PinVerdict.Unavailable -> "PIN check is unavailable on this device"
}


@Composable
fun AnimatedBackdrop(dark: Boolean, animate: Boolean = Appearance.animationEnabled.value) {
    // Read the selected theme here so the backdrop recomposes and recolors when the theme changes,
    // on every theme rather than only the default one.
    val scheme = Appearance.scheme()
    val strength = if (dark) 1f else 0.45f
    // A visible breathing motion: the whole backdrop scales in and out. When animation is disabled
    // the pulse stays at 1 so the backdrop is fully static and saves battery on slower devices.
    val infinite = rememberInfiniteTransition(label = "backdrop")
    val pulse by infinite.animateFloat(
        initialValue = if (animate) 0.85f else 1f,
        targetValue = if (animate) 1.15f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (animate) 1500 else 1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    val t by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(7000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breath"
    )
    val breath = if (animate) t else 0f
    Canvas(Modifier.fillMaxSize().scale(pulse)) {
        val w = size.width
        val h = size.height
        val span = maxOf(w, h)
        val shift = (breath - 0.5f) * 0.06f
        drawRect(
            Brush.radialGradient(
                colors = listOf(
                    scheme.primary.copy(alpha = (0.42f + 0.08f * breath) * strength),
                    Color.Transparent
                ),
                center = Offset(w * (0.50f + shift), h * (0.30f + shift)),
                radius = span * (0.60f + 0.04f * breath)
            )
        )
        drawRect(
            Brush.radialGradient(
                colors = listOf(
                    scheme.secondary.copy(alpha = (0.28f + 0.06f * breath) * strength),
                    Color.Transparent
                ),
                center = Offset(w * (0.18f - shift), h * (0.16f + shift)),
                radius = span * (0.48f + 0.03f * breath)
            )
        )
        drawRect(
            Brush.radialGradient(
                colors = listOf(
                    scheme.tertiary.copy(alpha = (0.12f + 0.04f * breath) * strength),
                    Color.Transparent
                ),
                center = Offset(w * (0.74f + shift), h * (0.48f - shift)),
                radius = span * (0.34f + 0.02f * breath)
            )
        )
    }
}


@Composable
fun QuickAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 54.dp).clickable(onClick = onClick)) {
        Surface(shape = RoundedCornerShape(13.dp), color = Color(0xFF0D2A43), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1A5B91))) {
            Icon(icon, label, Modifier.padding(12.dp).size(22.dp), tint = Electric)
        }
        Text(label, fontSize = 10.sp, color = DarkText, modifier = Modifier.padding(top = 5.dp))
    }
}


@Composable
fun FuturisticButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, modifier: Modifier) {
    Button(onClick = onClick, modifier = modifier.height(48.dp), shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(horizontal = 6.dp)) {
        Icon(icon, null, Modifier.size(17.dp)); Spacer(Modifier.width(4.dp)); Text(text, fontSize = 12.sp, maxLines = 1)
    }
}


@Composable
fun StatusCard(title: String, value: String, modifier: Modifier) {
    Card(modifier, shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(12.dp)) { Text(value, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp) }
    }
}


/**
 * Names the saved custom peer Core started without. Every entry point into Node Status shows it, so
 * an ignored peer is visible before the user opens the screen that explains it.
 */
@Composable
fun IgnoredPeerWarning(peer: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Warning, null, Modifier.size(13.dp), tint = Color(0xFFE9B455))
        Spacer(Modifier.width(6.dp))
        Text(
            "Saved peer $peer is not a valid address, so Core started without it.",
            color = Color(0xFFE9B455),
            fontSize = 10.sp
        )
    }
}


@Composable
fun SettingCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    warning: String? = null
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))
    ) {
        Row(Modifier.padding(horizontal = 15.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = Electric)
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(subtitle, color = DarkMuted, fontSize = 10.sp)
                if (warning != null) {
                    Spacer(Modifier.height(3.dp))
                    IgnoredPeerWarning(warning)
                }
            }
            Icon(Icons.Default.ChevronRight, null, tint = DarkMuted, modifier = Modifier.size(19.dp))
        }
    }
}


@Composable
fun EmptyCard(text: String) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Text(text, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


/** Returns the clipboard service, or null when the device does not provide one. */
/** Returns a shareable content URI for [file], or null when the provider is unavailable. */
fun fileProviderUri(context: Context, file: java.io.File): Uri? =
    runCatching { androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file) }.getOrNull()

fun clipboardOrNull(context: Context): ClipboardManager? =
    runCatching { context.getSystemService(ClipboardManager::class.java) }.getOrNull()

/** Runs [action] on the main thread, catching any throw and reporting it via toast. */
fun runOnMainSafe(context: Context, action: () -> Unit, failurePrefix: String = "Could not complete action") {
    android.os.Handler(android.os.Looper.getMainLooper()).post {
        runCatching(action).onFailure { t ->
            android.util.Log.e("StohnWallet", "runOnMainSafe failed", t)
            toast(context, "$failurePrefix: ${failureCause(t)}", short = true)
        }
    }
}

fun copy(context: Context, text: String) {
    val clipboard = clipboardOrNull(context)
    if (clipboard == null) {
        // The lookup itself failed or returned nothing, so the copy cannot proceed. Recover the
        // original throw when there is one, otherwise report a missing clipboard service, and keep
        // the reason in diagnostics so it can be reported instead of disappearing.
        val failure = runCatching { context.getSystemService(ClipboardManager::class.java) }.exceptionOrNull()
            ?: IllegalStateException("clipboard unavailable")
        android.util.Log.e("StohnWallet", "copy failed", failure)
        NodeController.appendDiagnostic(context, "Copy", "copy failed", failure)
        runCatching { CrashLogCapture.append("copy failed: ${failureCause(failure)}") }
        runCatching { CrashLogCapture.appendException(failure) }
        toast(context, "Could not copy: ${failureCause(failure)}", short = true)
        return
    }
    runCatching {
        clipboard.setPrimaryClip(addressClip(text))
        // Drop the copied value from the clipboard shortly after, so it does not linger for other apps.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching {
                if (clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }, 30_000L)
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }.onFailure { t ->
        android.util.Log.e("StohnWallet", "copy failed", t)
        NodeController.appendDiagnostic(context, "Copy", "copy failed", t)
        runCatching { CrashLogCapture.append("copy failed: ${failureCause(t)}") }
        runCatching { CrashLogCapture.appendException(t) }
        toast(context, "Could not copy: ${failureCause(t)}", short = true)
    }
}


/**
 * Builds the clipboard entry for a copied address. On Android 13 and later the clip is marked
 * sensitive, so the system shows no preview of the address and no toast content to other apps.
 * Older releases ignore the extra flag, so the text is copied exactly as before.
 */
private fun addressClip(text: String): ClipData {
    val clip = ClipData.newPlainText("Stohn address", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}


fun qr(text: String, size: Int): android.graphics.Bitmap? = runCatching {
    val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    createBitmap(size, size).also { bitmap ->
        for (x in 0 until size) for (y in 0 until size) {
            bitmap[x, y] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
    }
}.getOrNull()


/** Shared scanner setup: QR codes only, portrait, quiet, with a clear prompt. */
fun scanOptions(prompt: String): ScanOptions = ScanOptions().apply {
    setDesiredBarcodeFormats(BarcodeFormat.QR_CODE.name)
    setPrompt(prompt)
    setBeepEnabled(false)
    setOrientationLocked(true)
    setBarcodeImageEnabled(false)
    setCaptureActivity(StohnScannerActivity::class.java)
}

/** Reads a scanned Stohn address or payment request, or returns null for an unrelated QR code. */
fun parseScannedPayment(raw: String): Amounts.PaymentRequest? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val schemeEnd = trimmed.indexOf(':')
    if (schemeEnd > 0) {
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != Amounts.URI_SCHEME && scheme != "stohncoin") return null
    }
    return Amounts.parseUri(trimmed)?.takeIf { request ->
        request.address.isNotBlank() && request.address.none { it.isWhitespace() }
    }
}


/** Writes the QR into the cache directory exposed by FileProvider so it can be shared as an image. */
fun shareableQrImage(context: Context, bitmap: android.graphics.Bitmap): File? = runCatching {
    val dir = File(context.cacheDir, "qr-share").apply { mkdirs() }
    val file = File(dir, "stohn-address-${System.currentTimeMillis()}.png")
    file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    file
}.getOrNull()


/**
 * Most text a share Intent may carry inline. Every Intent extra goes through Binder, whose
 * transaction buffer is about 1 MiB on Android; a multi-megabyte log in EXTRA_TEXT crashed the
 * app with TransactionTooLargeException when the chooser started.
 */
internal const val MAX_INLINE_SHARE_CHARS = 64 * 1024

/**
 * EXTRA_TEXT for a shared file: the text itself while it is small, and only a note naming the
 * attached file once it is larger. The file still goes along as EXTRA_STREAM, which has no size
 * limit, so the recipient gets every byte of a big log without the Intent exceeding Binder.
 */
internal fun shareInlineText(text: String, filename: String): String =
    if (text.length <= MAX_INLINE_SHARE_CHARS) text else "$filename is attached."

/** Writes a plain-text file into the cache share folder and launches a chooser to send it as text/plain. */
fun shareTextFile(
    context: Context,
    text: String,
    title: String,
    filename: String = "stohn-crash-log.txt"
) {
    // Sharing touches the file system, the content provider and the system share sheet, any of
    // which can throw when the node is down or the device has no share target. Keep a failure
    // here from crashing the app: log it and tell the user instead.
    runCatching {
        val dir = File(context.cacheDir, "qr-share").apply { mkdirs() }
        val file = File(dir, filename)
        file.outputStream().use { it.write(text.toByteArray(Charsets.UTF_8)) }
        val uri = fileProviderUri(context, file) ?: error("file provider unavailable")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, shareInlineText(text, filename))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
    }.onFailure { t ->
        android.util.Log.e("StohnWallet", "shareTextFile failed", t)
        NodeController.appendDiagnostic(context, "Share", "shareTextFile failed", t)
        runCatching { CrashLogCapture.append("shareTextFile failed: ${failureCause(t)}") }
        runCatching { CrashLogCapture.appendException(t) }
        toast(context, "Could not share: ${failureCause(t)}")
    }
}


/**
 * Shares a crash log built from the app-private ring buffer via the system share chooser.
 */
fun shareCrashLog(context: Context, chooserTitle: String) {
    runCatching {
        shareTextFile(context, redactDiagnostics(CrashLogCapture.buildLog()), chooserTitle, filename = "stohn-crash-log.txt")
    }.onFailure { t ->
        android.util.Log.e("StohnWallet", "shareCrashLog failed", t)
        NodeController.appendDiagnostic(context, "ShareCrashLog", "shareCrashLog failed", t)
        runCatching { CrashLogCapture.append("shareCrashLog failed: ${failureCause(t)}") }
        runCatching { CrashLogCapture.appendException(t) }
        toast(context, "Could not share crash log: ${failureCause(t)}")
    }
}

/** Masks addresses, transaction ids and other sensitive values before a log is shared. */
fun redactDiagnostics(text: String): String {
    var out = text
    out = out.replace(Regex("\\b[0-9a-fA-F]{32,}\\b"), "[redacted-hex]")
    out = out.replace(Regex("Stoh[A-Za-z0-9]{8,}"), "Stoh…[redacted]")
    return out
}

/** Alias for [redactDiagnostics]. */
fun redact(text: String): String = redactDiagnostics(text)

/** Alias for [redactDiagnostics]. */
fun redactLogs(text: String): String = redactDiagnostics(text)

/** Alias for [redactDiagnostics]. */
fun redactForSharing(text: String): String = redactDiagnostics(text)


/** Contents of the persistent node/crash diagnostics plus Core output, including rotated files. */
fun readNodeDiagnostics(context: Context, maxBytes: Int? = null): String = runCatching {
    val node = readRotatedLog(context, "node_diagnostics.log", "node_diagnostics.log.1", maxBytes)
    val core = readRotatedLog(context, "core_output.log", "core_output.log.1", maxBytes)
    if (core.isBlank()) node else "$node\n\n=== Core output ===\n$core"
}.getOrDefault("")


/** Recent Core stdout/stderr, including the rotated file. */
fun readCoreOutput(context: Context, maxBytes: Int? = null): String = runCatching {
    readRotatedLog(context, "core_output.log", "core_output.log.1", maxBytes)
}.getOrDefault("")


private fun readRotatedLog(context: Context, currentName: String, rotatedName: String, maxBytes: Int?): String {
    val current = File(context.filesDir, currentName)
    val rotated = File(context.filesDir, rotatedName)
    return if (maxBytes == null) {
        buildString {
            if (rotated.isFile) append(rotated.readText())
            if (current.isFile) append(current.readText())
        }
    } else {
        val currentLength = if (current.isFile) current.length() else 0L
        val fromCurrent = minOf(maxBytes.toLong(), currentLength)
        val fromRotated = maxBytes - fromCurrent
        val older = if (fromRotated > 0L) readFileTail(rotated, fromRotated) else ByteArray(0)
        val newer = if (fromCurrent > 0L) readFileTail(current, fromCurrent) else ByteArray(0)
        String(older + newer, Charsets.UTF_8)
    }
}


private fun readFileTail(file: File, maxBytes: Long): ByteArray {
    if (!file.isFile || maxBytes <= 0L) return ByteArray(0)
    val length = file.length()
    val start = (length - maxBytes).coerceAtLeast(0L)
    val size = (length - start).toInt()
    return java.io.RandomAccessFile(file, "r").use { reader ->
        reader.seek(start)
        ByteArray(size).also { reader.readFully(it) }
    }
}


/** Removes the current and rotated diagnostics logs. */
fun clearNodeDiagnostics(context: Context) {
    runCatching {
        File(context.filesDir, "node_diagnostics.log").delete()
        File(context.filesDir, "node_diagnostics.log.1").delete()
        File(context.filesDir, "core_output.log").delete()
        File(context.filesDir, "core_output.log.1").delete()
    }
}


/** Shares the persistent `node_diagnostics.log`, or says so when nothing has been recorded yet. */
fun shareNodeDiagnostics(context: Context, chooserTitle: String) {
    val text = readNodeDiagnostics(context).ifBlank { "No node diagnostics have been recorded yet." }
    shareTextFile(context, redactDiagnostics(text), chooserTitle, filename = "node-diagnostics.txt")
}


/** App-private ring buffer that captures recent app log lines plus the last captured exception. */
object CrashLogCapture {
    private val ring = ArrayDeque<String>(2000)
    private var lastException: String? = null

    @JvmName("appendLogLine")
    fun append(line: String) {
        ring.addLast(line)
        while (ring.size > 2000) ring.removeFirst()
    }

    @JvmName("appendLogLines")
    fun append(lines: Iterable<String>) {
        for (line in lines) append(line)
    }

    fun appendException(t: Throwable) {
        lastException = Log.getStackTraceString(t)
            .replace(Regex("\n+"), "\n")
            .trim()
    }

    fun buildLog(): String = buildString {
        appendLine("Stohn Wallet crash log")
        appendLine("Captured ${java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).format(java.util.Date())}")
        if (!lastException.isNullOrBlank()) {
            appendLine()
            appendLine("=== Last exception ===")
            appendLine(lastException)
        }
        appendLine()
        appendLine("=== Recent app log lines ===")
        appendLine()
        for (line in ring) appendLine(line)
    }
}


const val MAX_IMPORT_BYTES = 256L * 1024 * 1024

/** MIME type sent to document pickers; Android cannot filter on the `.dat` extension itself. */
const val DAT_FILE_MIME = "application/octet-stream"

/** True for a file name that ends in `.dat`, ignoring case. */
fun isDatFileName(name: String?): Boolean =
    name != null && name.length > 4 && name.endsWith(".dat", ignoreCase = true)

/** What the selected `.dat` file must contain. */
enum class DatFileKind { WALLET, BACKUP }

private val WINDOWS_RESERVED_NAMES = setOf("CON", "PRN", "AUX", "NUL")

private val EXECUTABLE_SIGNATURES = listOf(
    byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
    byteArrayOf('M'.code.toByte(), 'Z'.code.toByte()),
    byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFA.toByte(), 0xCE.toByte()),
    byteArrayOf(0xCE.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte()),
    byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()),
    byteArrayOf(0xBE.toByte(), 0xBA.toByte(), 0xFE.toByte(), 0xCA.toByte())
)

private val ARCHIVE_SIGNATURES = listOf(
    byteArrayOf(0x50, 0x4B, 0x03, 0x04),
    byteArrayOf(0x50, 0x4B, 0x05, 0x06),
    byteArrayOf(0x50, 0x4B, 0x07, 0x08),
    byteArrayOf(0x1F, 0x8B.toByte()),
    byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07),
    byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
)

/**
 * Why a `.dat` name is suspicious, or null when it is acceptable.
 *
 * The extension alone is not enough: a provider can return a name with a path, a hidden file, a
 * control or bidirectional character that spoofs the extension, or a Windows device name. The
 * user sees a specific reason instead of a file that later fails in a confusing way.
 */
fun datNameProblem(name: String?): String? {
    if (!isDatFileName(name)) return "The file name must end in .dat"
    val fileName = name!!
    if (fileName != fileName.trim()) return "The file name has spaces at the ends"
    val stem = fileName.dropLast(4)
    if (stem.startsWith(".")) return "Hidden .dat files are not accepted"
    if (fileName.any { it == '/' || it == '\\' }) return "The file name must not contain a path"
    if (fileName.any { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
        return "The file name contains hidden or control characters"
    }
    if (fileName.any { it in "<>:\"|?*" }) return "The file name contains characters that are not allowed"
    if (".." in fileName) return "The file name is not valid"
    if (fileName.toByteArray(Charsets.UTF_8).size > 255) return "The file name is too long"
    val reserved = stem.uppercase(Locale.US)
    if (reserved in WINDOWS_RESERVED_NAMES || reserved.matches(Regex("(COM|LPT)[1-9]"))) {
        return "The file name is reserved by Windows"
    }
    return null
}

/**
 * Why the first bytes of a `.dat` file are suspicious, or null when the header looks acceptable.
 *
 * A wallet import must be a binary database, so executables, archives and text are refused before
 * Core is asked. A backup must start with a Stohn backup magic, so a renamed executable or document
 * is refused before it is copied. Core and [org.stohncoin.wallet.wallet.BackupCrypto] still make the
 * final decision; this check only stops obvious wrong files early.
 */
fun datHeaderProblem(header: ByteArray, kind: DatFileKind): String? {
    if (header.isEmpty()) return "The file is empty"
    if (kind == DatFileKind.BACKUP) {
        return if (org.stohncoin.wallet.wallet.BackupCrypto.hasBackupMagic(header)) null
        else "That file is not a Stohn backup"
    }
    if (org.stohncoin.wallet.wallet.BackupCrypto.hasBackupMagic(header)) {
        return "That is an encrypted backup, not a wallet.dat file"
    }
    if (EXECUTABLE_SIGNATURES.any { header.startsWith(it) }) {
        return "That file looks like an executable, not a wallet.dat file"
    }
    if (ARCHIVE_SIGNATURES.any { header.startsWith(it) }) {
        return "That file looks like an archive, not a wallet.dat file"
    }
    if (looksLikeText(header)) return "That file looks like text, not a wallet database"
    return null
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun looksLikeText(header: ByteArray): Boolean {
    if (header.isEmpty()) return false
    if (header.size >= 3 && header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte()) return true
    if (header.size >= 2 && ((header[0] == 0xFF.toByte() && header[1] == 0xFE.toByte()) ||
            (header[0] == 0xFE.toByte() && header[1] == 0xFF.toByte()))) return true
    if (looksLikeUtf16TextWithoutBom(header)) return true
    return isPrintableUtf8Text(header)
}

/**
 * True only when the whole header is printable ASCII text stored as UTF-16 without a byte-order
 * mark. Every code unit must have a zero high byte and a printable low byte, so a binary header
 * with stray high bytes does not match.
 */
private fun looksLikeUtf16TextWithoutBom(header: ByteArray): Boolean {
    if (header.size < 4 || header.size % 2 != 0) return false
    return isPrintableAsciiUtf16(header, littleEndian = true) ||
        isPrintableAsciiUtf16(header, littleEndian = false)
}

private fun isPrintableAsciiUtf16(header: ByteArray, littleEndian: Boolean): Boolean {
    var i = 0
    while (i < header.size) {
        val low = header[if (littleEndian) i else i + 1].toInt() and 0xFF
        val high = header[if (littleEndian) i + 1 else i].toInt() and 0xFF
        if (high != 0) return false
        if (low != '\t'.code && low != '\n'.code && low != '\r'.code && low !in 0x20..0x7E) return false
        i += 2
    }
    return true
}

/**
 * True only when the whole header is valid UTF-8 and every character is printable text. A stray
 * byte above 0x7E in a binary header is not valid UTF-8 text, so it does not make a valid wallet
 * database look like text and does not cause the import to refuse it.
 */
private fun isPrintableUtf8Text(header: ByteArray): Boolean {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val text = try {
        decoder.decode(ByteBuffer.wrap(header)).toString()
    } catch (_: CharacterCodingException) {
        return false
    }
    if (text.isEmpty()) return false
    var i = 0
    while (i < text.length) {
        val codePoint = text.codePointAt(i)
        val type = Character.getType(codePoint)
        val printable = codePoint == '\t'.code || codePoint == '\n'.code || codePoint == '\r'.code ||
            (!Character.isISOControl(codePoint) && type != Character.UNASSIGNED.toInt() &&
                type != Character.SURROGATE.toInt() && type != Character.PRIVATE_USE.toInt())
        if (!printable) return false
        i += Character.charCount(codePoint)
    }
    return true
}

/** Size of a picked document, or null when the provider does not report one. */
fun documentSize(context: Context, uri: Uri): Long? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
    }
}.getOrNull()

/** First [maxBytes] of a picked document, or null when it cannot be read. */
fun readDatHeader(context: Context, uri: Uri, maxBytes: Int = 64): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        buffer.copyOf(total)
    }
}.getOrNull()

/** Display name of a document URI, or null when the provider does not report one. */
fun documentDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()


/** App-private directory that holds address-book labels. */
const val ADDRESS_BOOK_DIR = "addressbook"


const val MAX_BACKUP_BYTES = 600L * 1024 * 1024

/**
 * Shows a message on the main looper.
 *
 * `Toast` requires a thread with a Looper, and the send and backup flows show their result from a
 * coroutine that can resume on another thread; posting keeps a result message from replacing the
 * outcome with a crash.
 */
/** True when [t] (or one of its causes) means the node is not running. */
fun Throwable.isNodeDownFailure(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        val message = current.message?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (message.contains("node is not running") ||
            message.contains("full mode node") ||
            message.contains("node is down") ||
            message.contains("node is stopped") ||
            message.contains("node not running")
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

/** Says whether [t] is due to the node being down or a device issue. */
fun failureCause(t: Throwable?): String =
    if (t?.isNodeDownFailure() == true) "due to the node being down" else "due to a device issue"

fun toast(context: Context, message: String, short: Boolean = false) {
    val duration = if (short) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
    Handler(Looper.getMainLooper()).post {
        Toast.makeText(context.applicationContext, message, duration).show()
    }
}
