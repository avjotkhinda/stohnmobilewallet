package org.stohncoin.wallet.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import org.stohncoin.wallet.R
import org.stohncoin.wallet.core.FeeBumpGateway
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.wallet.AddressBook
import org.stohncoin.wallet.wallet.AddressBookLoadState
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.wallet.isAmbiguousBroadcast
import org.stohncoin.wallet.wallet.isPaymentAlreadyKnown
import org.stohncoin.wallet.security.AppAuthManager
import java.io.File

@Composable
fun TransactionRow(tx: WalletRpc.WalletTransaction, onClick: () -> Unit) {
    val received = tx.amountSatoshis >= 0
    val timestamp = remember(tx.time) {
        runCatching { java.text.SimpleDateFormat("dd MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(tx.time * 1000)) }.getOrDefault("")
    }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(19.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF091722)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D3040))
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(50), color = if (received) Color(0xFF0C332D) else Color(0xFF3A2427)) {
                Icon(if (received) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward, null, Modifier.padding(9.dp).size(18.dp), tint = if (received) Success else Danger)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(if (received) "Received" else "Sent", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(timestamp.ifBlank { tx.txid.take(12) + "…" }, color = DarkMuted, fontSize = 10.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text((if (received) "+" else "") + Amounts.format(tx.amountSatoshis) + " STOHN", color = if (received) Success else Danger, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                Text("${tx.confirmations} confirmations", color = DarkMuted, fontSize = 9.sp)
            }
        }
    }
}


@Composable
fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = DarkMuted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(value, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}


/** What a successful fee bump changed, so the refreshed details can show old and new together. */
data class FeeBumpNotice(
    val oldTxid: String,
    val newTxid: String,
    val oldFeeSatoshis: Long,
    val newFeeSatoshis: Long
)

@Composable
fun TransactionDetailPage(
    tx: WalletRpc.WalletTransaction?,
    bumpGateway: FeeBumpGateway? = null,
    walletInfo: WalletRpc.WalletInfoSnapshot? = null,
    feeBumpNotice: FeeBumpNotice? = null,
    onBumped: (WalletRpc.FeeBumpQuote, String) -> Unit = { _, _ -> },
    addressBookDir: java.io.File? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (tx == null) {
        Column(Modifier.fillMaxSize().padding(18.dp)) { EmptyCard("Transaction not found") }
        return
    }
    val received = tx.amountSatoshis >= 0
    val bumpNotice = feeBumpNotice?.takeIf { it.newTxid == tx.txid || it.oldTxid == tx.txid }
    val isReplacement = bumpNotice != null && bumpNotice.newTxid == tx.txid
    val isReplacedOld = bumpNotice != null && bumpNotice.oldTxid == tx.txid
    val canIncreaseFee = !received && tx.confirmations == 0 && !tx.conflictedOrAbandoned &&
        tx.replaceable == true && bumpGateway != null && bumpNotice == null
    var bumpOpen by remember { mutableStateOf(false) }
    var bumpQuote by remember { mutableStateOf<WalletRpc.FeeBumpQuote?>(null) }
    var bumpError by remember { mutableStateOf<String?>(null) }
    var bumpBusy by remember { mutableStateOf(false) }
    val bumpPassphraseState = remember { TextFieldState() }
    var bumpAttempt by remember { mutableIntStateOf(0) }
    var bumpCustom by remember { mutableStateOf(false) }
    var bumpFeeText by remember { mutableStateOf("") }
    var bumpQueryRate by remember { mutableStateOf<Long?>(null) }
    var bumpQueryReady by remember { mutableStateOf(false) }
    val needsPasskey = walletInfo?.encrypted == true
    val bumpRateSatPerKb = if (bumpCustom) Amounts.parse(bumpFeeText) else null
    val bumpFeeProblem = if (bumpCustom && bumpFeeText.isNotBlank() && bumpRateSatPerKb == null) {
        "Enter a fee rate in STOHN per kB"
    } else null
    val bumpCanPreview = !bumpBusy && (!bumpCustom || bumpRateSatPerKb != null) &&
        (!needsPasskey || bumpPassphraseState.text.isNotEmpty())
    LaunchedEffect(bumpOpen, bumpAttempt) {
        if (!bumpOpen || !bumpQueryReady) return@LaunchedEffect
        val gateway = bumpGateway ?: return@LaunchedEffect
        bumpBusy = true
        bumpError = null
        val passChars = if (needsPasskey) bumpPassphraseState.text.toString().toCharArray() else null
        try {
            runCatching { gateway.prepareFeeBump(tx.txid, bumpQueryRate, passChars) }
                .onSuccess { bumpQuote = it }
                .onFailure { bumpError = "Could not build the higher fee: ${failureCause(it)}" }
        } finally {
            passChars?.fill('\u0000')
            bumpBusy = false
        }
    }
    val timestamp = remember(tx.time) {
        runCatching {
            java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(tx.time * 1000))
        }.getOrDefault("Unknown")
    }
    // Labels live in this wallet's address book, outside the wallet database, so look them up by address.
    val bookDir = addressBookDir ?: File(context.filesDir, org.stohncoin.wallet.ui.ADDRESS_BOOK_DIR)
    val savedLabel = remember(tx.address, bookDir) {
        val state = runCatching {
            AddressBook.loadState(bookDir, org.stohncoin.wallet.security.AddressBookKey.get())
        }.getOrNull()
        (state as? AddressBookLoadState.Loaded)?.book?.labelFor(tx.address)
    }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1824)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF203548))) {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (received) "Received" else "Sent", color = DarkMuted, fontSize = 12.sp)
                    Text((if (received) "+" else "") + Amounts.format(tx.amountSatoshis) + " STOHN", color = if (received) Success else Danger, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text(timestamp, color = DarkMuted, fontSize = 11.sp)
                }
            }
        }
        item {
            DetailCard(
                "Status",
                when {
                    tx.abandoned -> "Abandoned (replaced or conflicted)"
                    isReplacement -> if (tx.confirmations > 0) "Replacement transaction · ${tx.confirmations} confirmations" else "Replacement transaction · Unconfirmed"
                    isReplacedOld -> "Replaced by the higher-fee transaction"
                    tx.conflictedOrAbandoned -> "Conflicted or replaced (RBF)"
                    tx.confirmations > 0 -> "Confirmed · ${tx.confirmations} confirmations"
                    else -> "Unconfirmed"
                }
            )
        }
        if (bumpNotice != null) item {
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Fee increased", color = Success, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Text(
                        if (isReplacement) "This is the replacement transaction. The earlier transaction is replaced and will not confirm."
                        else "The replacement transaction is on the network. This earlier transaction is replaced and will not confirm.",
                        color = DarkMuted,
                        fontSize = 11.sp
                    )
                    DetailRow("Previous fee", Amounts.formatFixed(bumpNotice.oldFeeSatoshis) + " STOHN")
                    DetailRow("New fee", Amounts.formatFixed(bumpNotice.newFeeSatoshis) + " STOHN")
                    DetailRow("Increase", Amounts.formatFixed(bumpNotice.newFeeSatoshis - bumpNotice.oldFeeSatoshis) + " STOHN")
                    if (isReplacement && bumpNotice.oldTxid.isNotBlank()) {
                        DetailRow("Replaced transaction", bumpNotice.oldTxid)
                    } else if (!isReplacement && bumpNotice.newTxid.isNotBlank()) {
                        DetailRow("Replacement transaction", bumpNotice.newTxid)
                    }
                }
            }
        }
        if (tx.conflicts.isNotEmpty() && bumpNotice == null) item {
            DetailCard("Conflicting transactions", tx.conflicts.joinToString("\n"))
        }
        if (!received && tx.confirmations == 0 && !tx.conflictedOrAbandoned && bumpNotice == null) item {
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Stuck in pending?", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    when {
                        canIncreaseFee -> {
                            Text(
                                "Replace this payment with the same recipient and amount, plus a higher network fee.",
                                color = DarkMuted,
                                fontSize = 11.sp
                            )
                            Button(
                                onClick = {
                                    bumpOpen = true
                                    bumpQuote = null
                                    bumpError = null
                                    bumpPassphraseState.edit { replace(0, length, "") }
                                    bumpCustom = false
                                    bumpFeeText = ""
                                    bumpQueryRate = null
                                    bumpQueryReady = !needsPasskey
                                    if (!needsPasskey) bumpAttempt++
                                },
                                modifier = Modifier.fillMaxWidth().height(46.dp),
                                shape = RoundedCornerShape(13.dp)
                            ) { Text("Increase fee") }
                        }
                        tx.replaceable == false -> Text(
                            "This transaction is not marked replaceable, so its fee cannot be increased from here.",
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                        else -> Text(
                            "This wallet cannot increase the fee of this transaction.",
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
        item { DetailCard("Amount", Amounts.formatFixed(tx.amountSatoshis) + " STOHN") }
        item { DetailCard("Fee", if (tx.feeSatoshis == 0L) "Included in transaction" else Amounts.formatFixed(kotlin.math.abs(tx.feeSatoshis)) + " STOHN") }
        if (tx.address.isNotBlank()) item { DetailCard("Address", tx.address) }
        if (tx.category == "send" || tx.replaceable != null) item {
            DetailCard(
                "Replaceable (RBF)",
                when (tx.replaceable) {
                    true -> "Yes: an unconfirmed payment can be replaced with a higher fee"
                    false -> "No"
                    null -> "Not reported by Core"
                }
            )
        }
        if (savedLabel != null) item { DetailCard("Label", savedLabel) }
        item { DetailCard("Type", tx.category) }
        item { DetailCard("Transaction ID", tx.txid) }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { copy(context, tx.txid) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp)); Spacer(Modifier.width(8.dp)); Text("Copy txid")
                }
                if (tx.address.isNotBlank()) OutlinedButton(onClick = { copy(context, tx.address) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp)); Spacer(Modifier.width(8.dp)); Text("Copy address")
                }
            }
        }
    }
    if (bumpOpen) {
        val quote = bumpQuote
        val closeDialog = {
            if (!bumpBusy) {
                bumpOpen = false
                bumpPassphraseState.edit { replace(0, length, "") }
            }
        }
        AlertDialog(
            onDismissRequest = { closeDialog() },
            title = { Text("Increase transaction fee", fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(false to "Automatic", true to "Custom").forEach { (custom, label) ->
                            FilterChip(
                                selected = bumpCustom == custom,
                                onClick = {
                                    if (bumpCustom != custom && !bumpBusy) {
                                        bumpCustom = custom
                                        bumpQuote = null
                                        bumpError = null
                                        bumpQueryRate = null
                                        if (custom) {
                                            bumpQueryReady = false
                                        } else {
                                            bumpQueryReady = !needsPasskey || bumpPassphraseState.text.isNotEmpty()
                                            if (bumpQueryReady) bumpAttempt++
                                        }
                                    }
                                },
                                label = { Text(label, fontSize = 11.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    if (bumpCustom) {
                        Text(
                            "Set the fee rate for the replacement transaction in STOHN per kilobyte.",
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                        OutlinedTextField(
                            value = bumpFeeText,
                            onValueChange = {
                                bumpFeeText = it.filter { ch -> ch.isDigit() || ch == '.' }
                                bumpQuote = null
                                bumpError = null
                                bumpQueryReady = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Custom fee rate") },
                            placeholder = { Text("STOHN per kB") },
                            singleLine = true,
                            isError = bumpFeeProblem != null,
                            supportingText = {
                                Text(
                                    bumpFeeProblem ?: "Example: 0.001 STOHN per kB",
                                    color = if (bumpFeeProblem != null) Danger else DarkMuted,
                                    fontSize = 10.sp
                                )
                            },
                            shape = RoundedCornerShape(15.dp)
                        )
                    } else {
                        Text("Core chooses the higher fee from its own estimate.", color = DarkMuted, fontSize = 11.sp)
                    }
                    if (needsPasskey) {
                        OutlinedSecureTextField(
                            state = bumpPassphraseState,
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Wallet passkey") },
                            inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                                if (bumpError != null) bumpError = null
                                val raw = toString()
                                val filtered = filterPasswordInput(raw)
                                if (filtered != raw) replace(0, length, filtered)
                            },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                autoCorrectEnabled = false,
                                capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None
                            ),
                            shape = RoundedCornerShape(15.dp)
                        )
                    }
                    if (bumpCustom || needsPasskey) {
                        OutlinedButton(
                            onClick = {
                                val rate = if (bumpCustom) bumpRateSatPerKb ?: return@OutlinedButton else null
                                bumpQuote = null
                                bumpError = null
                                bumpQueryRate = rate
                                bumpQueryReady = true
                                bumpAttempt++
                            },
                            enabled = bumpCanPreview,
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                            shape = RoundedCornerShape(13.dp)
                        ) { Text(if (quote == null) "Preview fee" else "Update fee") }
                    }
                    if (bumpBusy && quote == null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Checking the higher fee…", fontSize = 12.sp)
                        }
                    }
                    bumpError?.let { Text(it, color = Danger, fontSize = 12.sp) }
                    if (quote != null) {
                        Text(
                            "The recipient and amount stay the same. A replacement transaction with a higher fee takes the place of the pending one.",
                            fontSize = 12.sp
                        )
                        HorizontalDivider(color = Color(0xFF1D2F3E))
                        bumpQueryRate?.let { DetailRow("Fee rate", Amounts.format(it) + " STOHN/kB") }
                        DetailRow("Current fee", Amounts.formatFixed(quote.oldFeeSatoshis) + " STOHN")
                        DetailRow("New fee", Amounts.formatFixed(quote.newFeeSatoshis) + " STOHN")
                        DetailRow("Increase", Amounts.formatFixed(quote.newFeeSatoshis - quote.oldFeeSatoshis) + " STOHN")
                        Text(
                            "The extra fee comes from the change output, or from other coins in your wallet if the change is not enough.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                    }
                }
            },
            confirmButton = {
                if (quote == null) {
                    if (bumpError != null && !bumpBusy) {
                        TextButton(onClick = { bumpError = null; bumpAttempt++ }) { Text("Try again") }
                    }
                } else {
                    Button(
                        enabled = !bumpBusy && (!needsPasskey || bumpPassphraseState.text.isNotEmpty()),
                        onClick = {
                            val gateway = bumpGateway ?: return@Button
                            scope.launch {
                                bumpBusy = true
                                bumpError = null
                                val passChars = if (needsPasskey) bumpPassphraseState.text.toString().toCharArray() else null
                                bumpPassphraseState.edit { replace(0, length, "") }
                                var newTxid: String? = null
                                try {
                                    newTxid = gateway.sendFeeBump(quote, passChars)
                                    bumpOpen = false
                                    bumpQuote = null
                                    toast(context, "Fee increased. Replacement transaction sent.")
                                    onBumped(quote, newTxid.orEmpty())
                                } catch (t: Throwable) {
                                    when {
                                        t.isPaymentAlreadyKnown() -> {
                                            bumpOpen = false
                                            bumpQuote = null
                                            toast(context, "The replacement transaction is already on the network.")
                                            onBumped(quote, newTxid.orEmpty())
                                        }
                                        t.isAmbiguousBroadcast() -> {
                                            bumpError = "Outcome unknown. Check Transactions before you try again (${failureCause(t)})."
                                        }
                                        else -> bumpError = "Could not increase the fee: ${t.message ?: failureCause(t)}"
                                    }
                                } finally {
                                    passChars?.fill('\u0000')
                                    bumpBusy = false
                                }
                            }
                        }
                    ) { Text(if (bumpBusy) "Increasing…" else "Send higher fee") }
                }
            },
            dismissButton = { TextButton(onClick = { closeDialog() }) { Text("Cancel") } }
        )
    }
}


@Composable
fun DetailCard(label: String, value: String) {
    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF091722)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D3040))) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Text(label, color = DarkMuted, fontSize = 10.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
            Text(value, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp), overflow = TextOverflow.Ellipsis)
        }
    }
}
