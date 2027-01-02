package org.stohncoin.wallet.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.text.input.TextFieldState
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.stohncoin.wallet.R
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.PendingSend
import org.stohncoin.wallet.core.PendingSendStateCorruptException
import org.stohncoin.wallet.core.PendingSendUnresolvedException
import org.stohncoin.wallet.core.SendGateway
import org.stohncoin.wallet.wallet.AddressBook
import org.stohncoin.wallet.wallet.AddressBookLoadState
import org.stohncoin.wallet.wallet.AddressBookLabel
import org.stohncoin.wallet.wallet.AddressPoisoning
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.PaymentAlreadyKnownException
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.wallet.isAmbiguousBroadcast
import org.stohncoin.wallet.wallet.isPaymentAlreadyKnown
import org.stohncoin.wallet.security.AddressBookKey
import org.stohncoin.wallet.security.AppAuthManager
import java.io.File

private fun pendingRecordError(t: Throwable): String =
    t.message?.takeIf { it.isNotBlank() }
        ?: "Could not read the record of earlier payments; storage may be full. Try again."

@Suppress("UnusedParameter")
@Composable
fun SendPage(
    node: SendGateway,
    info: WalletRpc.WalletInfoSnapshot?,
    balance: Long,
    busy: Boolean,
    initialAddress: String = "",
    initialAmount: String = "",
    initialSubtractFee: Boolean = false,
    onAddressBook: () -> Unit,
    onBusy: (Boolean) -> Unit,
    onComplete: () -> Unit,
    // The in-app receipt shown after a successful send. When null, the screen keeps the older
    // toast-and-return flow used by tests and simple callers.
    onSent: ((SentReceipt) -> Unit)? = null,
    // The screen that lists payments. The warning tells the user to check it, so it needs a way
    // there from this screen.
    onTransactions: () -> Unit = {},
    selectedInputs: List<WalletRpc.Utxo> = emptyList(),
    // False until the user has accepted that an unencrypted wallet is not protected by the app PIN.
    walletEncryptionAcknowledged: Boolean = true,
    // Per-wallet address-book directory; null keeps the older shared directory for tests.
    addressBookDir: File? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(initialAddress) }
    var amountText by rememberSaveable { mutableStateOf(initialAmount) }
    var subtractFee by rememberSaveable { mutableStateOf(initialSubtractFee) }
    var label by rememberSaveable { mutableStateOf("") }
    val bookDir = addressBookDir ?: remember { File(context.filesDir, ADDRESS_BOOK_DIR) }
    val addressBookKey = remember { AddressBookKey.get() }
    // A saved contact this address imitates. Null when the address is saved itself or is close to
    // nothing, so the warning below only fires when there is something to say.
    var lookalike by remember { mutableStateOf<AddressBookLabel?>(null) }
    var showLookalike by remember { mutableStateOf(false) }
    // All saved names, kept so the confirmation can say whether the address exactly matches one.
    var savedBook by remember { mutableStateOf<AddressBook?>(null) }
    // Non-null when saved labels exist but could not be read: the checks below are then
    // unavailable, and the screen must say so instead of looking like an empty address book.
    var addressBookIssue by remember { mutableStateOf<String?>(null) }
    // The label field always follows the address being paid to, so a saved name shows up as soon
    // as the recipient is entered or scanned.
    LaunchedEffect(address, bookDir) {
        val trimmed = address.trim()
        val state = withContext(Dispatchers.IO) {
            runCatching { AddressBook.loadState(bookDir, addressBookKey) }.getOrNull()
        }
        val book = (state as? AddressBookLoadState.Loaded)?.book
        addressBookIssue = addressBookStateProblem(state)
        savedBook = book
        label = book?.labelFor(trimmed) ?: ""
        lookalike = book?.let { AddressPoisoning.nearest(trimmed, it.labels) }
    }
    // The passkey must never be persisted into saved state (it would outlive the process and
    // leak into the Activity's saved-state bundle), so it lives in a plain remember holder.
    val passphraseState = remember { TextFieldState() }
    var estimate by remember { mutableStateOf<WalletRpc.FeeEstimate?>(null) }
    var feePreset by rememberSaveable { mutableStateOf(FeePreset.Automatic.name) }
    var customFeeText by rememberSaveable { mutableStateOf("") }
    var showConfirm by remember { mutableStateOf(false) }
    // Payments Core may have accepted without a reply. Loaded once per visit; a send refreshes it.
    var pending by remember { mutableStateOf<List<PendingSend>>(emptyList()) }
    // Payments retired by older builds. They do not block a send, so they are shown until the
    // user dismisses them: the payment may still be on its way.
    var retired by remember { mutableStateOf<List<PendingSend>>(emptyList()) }
    // The one payment the user is about to resolve. Held so the confirmation can name it exactly.
    var resolveTarget by remember { mutableStateOf<PendingSend?>(null) }
    // True while the stored record of earlier payments cannot be read at all. Nothing can be sent
    // in that state, so the screen shows why and offers the one way out: the user checks
    // Transactions and then clears the damaged record.
    var corrupt by remember { mutableStateOf(false) }
    var showClearDamaged by remember { mutableStateOf(false) }
    // A storage failure while reading the pending record must not crash the screen, and must not
    // look like a healthy empty list either: keep the safe error and show it until a read works.
    var pendingError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        pendingError = null
        pending = runCatching { node.pendingSends() }
            .onFailure { pendingError = pendingRecordError(it) }
            .getOrDefault(emptyList())
        retired = runCatching { node.retiredSends() }
            .onFailure { pendingError = pendingRecordError(it) }
            .getOrDefault(emptyList())
        corrupt = runCatching { node.isPendingSendsCorrupt() }
            .onFailure { pendingError = pendingRecordError(it) }
            .getOrDefault(false)
    }
    val preset = FeePreset.of(feePreset)
    val customFeeRateSatPerKb = if (preset == FeePreset.Custom) Amounts.parse(customFeeText) else null
    val customFeeProblem = if (preset == FeePreset.Custom && customFeeText.isNotBlank() && customFeeRateSatPerKb == null) {
        "Enter a fee rate in STOHN per kB"
    } else null
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim().orEmpty()
        if (raw.isEmpty()) return@rememberLauncherForActivityResult
        val request = parseScannedPayment(raw)
        if (request == null) {
            toast(context, "That QR code is not a Stohn payment request")
            return@rememberLauncherForActivityResult
        }
        address = request.address
        request.satoshis?.let { amountText = Amounts.format(it) }
        estimate = null
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(15.dp), contentPadding = PaddingValues(bottom = 22.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Send STOHN", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text("Send from your local Stohn wallet", color = DarkMuted, fontSize = 12.sp)
                }
                TextButton(onClick = onAddressBook) {
                    Icon(Icons.Default.Person, null, Modifier.size(16.dp), tint = Electric)
                    Spacer(Modifier.width(6.dp))
                    Text("Address book", color = Electric, fontSize = 12.sp)
                }
            }
        }
        if (addressBookIssue != null) item {
            Text(
                addressBookIssue!!,
                color = Color(0xFFE9B455),
                fontSize = 11.sp
            )
        }
        if (corrupt) {
            item {
                Card(
                    shape = RoundedCornerShape(15.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Danger)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Payment record damaged", color = Danger, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Text(
                            "The record of an earlier payment cannot be read, so its outcome is unknown " +
                                "and sending stays blocked. Check Transactions first: if this payment " +
                                "went out, it may not be listed while the record is damaged, so compare " +
                                "the balance and the address before you clear it.",
                            fontSize = 11.sp
                        )
                        Text(
                            "Clearing keeps a copy of the damaged text under its own key and asks the wallet once more. If the wallet cannot answer, the record stays.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onTransactions) {
                                Text("Open Transactions", color = Electric, fontSize = 12.sp)
                            }
                            TextButton(onClick = { showClearDamaged = true }) {
                                Text("Clear the damaged record", color = Danger, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        pendingError?.let { message ->
            item {
                Card(
                    shape = RoundedCornerShape(15.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Danger)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Payment record error", color = Danger, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Text(message, fontSize = 11.sp)
                        Text(
                            "Sending still checks the record before it broadcasts. Free storage or try again.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
        if (retired.isNotEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(15.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Electric)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Earlier payment retired", color = Electric, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        retired.forEach { intent ->
                            Text(
                                "${Amounts.formatFixed(intent.recipientSatoshis)} STOHN to ${intent.recipient}",
                                fontSize = 12.sp
                            )
                        }
                        Text(
                            "Core never confirmed this payment. It may still be on its way, so check Transactions before you send again: a second send could pay twice.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onTransactions) {
                                Text("Open Transactions", color = Electric, fontSize = 12.sp)
                            }
                            TextButton(
                                onClick = {
                                    runCatching { node.dismissRetiredSends() }
                                        .onSuccess { retired = emptyList() }
                                        .onFailure {
                                            val message = pendingRecordError(it)
                                            pendingError = message
                                            toast(context, message)
                                        }
                                }
                            ) { Text("Dismiss", color = Electric, fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
        if (pending.isNotEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(15.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Electric)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Outcome unknown", color = Electric, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        pending.forEach { intent ->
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
                        Text(
                            "This record stays until the wallet reports the exact transaction or you resolve it. Time alone does not prove the payment failed.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        onBusy(true)
                                        var failed = false
                                        pending = runCatching { node.pendingSends() }
                                            .onFailure {
                                                failed = true
                                                pendingError = pendingRecordError(it)
                                            }
                                            .getOrDefault(pending)
                                        // Refresh the retired list too, so it stays current.
                                        retired = runCatching { node.retiredSends() }
                                            .onFailure {
                                                failed = true
                                                pendingError = pendingRecordError(it)
                                            }
                                            .getOrDefault(retired)
                                        if (!failed) pendingError = null
                                        onBusy(false)
                                    }
                                }
                            ) { Text("Check again", color = Electric, fontSize = 12.sp) }
                            TextButton(onClick = onTransactions) {
                                Text("Open Transactions", color = Electric, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        if (selectedInputs.isNotEmpty()) {
            item {
                Text(
                    "Coin control: sending from ${selectedInputs.size} selected output(s) totalling ${Amounts.formatFixed(selectedInputs.sumOf { it.amountSatoshis })} STOHN",
                    color = Electric,
                    fontSize = 12.sp
                )
            }
        }
        item {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it; estimate = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("To") },
                placeholder = { Text("Enter address or scan QR") },
                singleLine = true,
                shape = RoundedCornerShape(15.dp),
                trailingIcon = {
                    IconButton(onClick = {
                        scanLauncher.launch(scanOptions("Scan a Stohn address"))
                    }) {
                        Icon(Icons.Default.QrCodeScanner, "Scan QR", tint = Electric)
                    }
                }
            )
        }
        item {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Label") },
                placeholder = { Text("Name this address (optional)") },
                singleLine = true,
                shape = RoundedCornerShape(15.dp)
            )
        }
        item {
            OutlinedTextField(
                value = amountText,
                onValueChange = { amountText = it.filter { ch -> ch.isDigit() || ch == '.' }; estimate = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Amount") },
                placeholder = { Text("STOHN") },
                singleLine = true,
                shape = RoundedCornerShape(15.dp),
                trailingIcon = { TextButton(onClick = { if (balance > 0L) amountText = Amounts.format(balance); estimate = null }) { Text("Max", color = Electric) } }
            )
        }
        item { Text("Available: ${Amounts.formatFixed(balance)} STOHN", color = DarkMuted, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp)) }
        item {
            Card(shape = RoundedCornerShape(15.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Tune, null, tint = Electric)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) { Text("Network Fee", fontWeight = FontWeight.SemiBold, fontSize = 12.sp); Text(preset.label, color = DarkMuted, fontSize = 10.sp) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeePreset.entries.forEach { option ->
                            FilterChip(
                                selected = feePreset == option.name,
                                onClick = { feePreset = option.name; estimate = null },
                                label = { Text(option.name, fontSize = 11.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    if (preset == FeePreset.Custom) {
                        OutlinedTextField(
                            value = customFeeText,
                            onValueChange = { customFeeText = it.filter { ch -> ch.isDigit() || ch == '.' }; estimate = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Custom fee rate") },
                            placeholder = { Text("STOHN per kB") },
                            singleLine = true,
                            isError = customFeeProblem != null,
                            supportingText = {
                                Text(
                                    customFeeProblem ?: "Example: 0.001 STOHN per kB",
                                    color = if (customFeeProblem != null) Danger else DarkMuted,
                                    fontSize = 10.sp
                                )
                            },
                            shape = RoundedCornerShape(15.dp)
                        )
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = subtractFee, onCheckedChange = { subtractFee = it; estimate = null }, colors = CheckboxDefaults.colors(checkedColor = Blue))
                Text("Subtract fee from amount", color = DarkMuted, fontSize = 12.sp)
            }
        }
        if (info?.encrypted == false) item {
            Text(
                "This wallet has no passkey, so its file stays unencrypted: anyone who gets the file can read its keys. Sending is allowed, but set a wallet passkey in Security to protect it.",
                color = Danger,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (info?.encrypted == true) item {
            val passInputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                val raw = toString()
                val filtered = filterPasswordInput(raw)
                if (filtered != raw) replace(0, length, filtered)
            }
            OutlinedSecureTextField(
                state = passphraseState,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Wallet passkey") },
                inputTransformation = passInputTransformation,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None
                ),
                shape = RoundedCornerShape(15.dp)
            )
        }
        item {
            OutlinedButton(
                onClick = {
                    val amount = Amounts.parse(amountText)
                    if (amount == null || amount <= 0L || address.isBlank()) return@OutlinedButton
                    scope.launch {
                        onBusy(true)
                        runCatching { estimate = node.estimateFee(address, amount, subtractFee, null, selectedInputs, customFeeRateSatPerKb) }
                            .onFailure { toast(context, "Fee estimate failed: ${failureCause(it)}") }
                        onBusy(false)
                    }
                },
                enabled = !busy && address.isNotBlank() && (Amounts.parse(amountText) ?: 0L) > 0L &&
                    (preset != FeePreset.Custom || customFeeRateSatPerKb != null),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp)
            ) { Text(if (estimate == null) "Estimate Fee" else "Update Fee Estimate") }
        }
        estimate?.let { fee -> item { FeeSummary(fee, subtractFee) } }
        item {
            Button(
                onClick = {
                    // A lookalike is warned about before the confirmation, so the review step cannot
                    // be reached without the user seeing which saved contact it copies.
                    if (lookalike != null) showLookalike = true else showConfirm = true
                },
                enabled = !busy && pending.isEmpty() && !corrupt && estimate != null &&
                    address.isNotBlank() && (Amounts.parse(amountText) ?: 0L) > 0L &&
                    (info?.encrypted != true || passphraseState.text.isNotEmpty()),
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) { Text("Review & Send", fontWeight = FontWeight.Bold) }
        }
        if (pending.isNotEmpty()) item {
            Text(
                "A payment's outcome is unknown. Check Transactions before you send again.",
                color = Danger,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item { Text("Only send STOHN to a STOHN address. Transactions cannot be reversed.", color = DarkMuted, fontSize = 10.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) }
    }

    // A new address that imitates a saved contact is the shape of an address-poisoning attack: the
    // attacker sends a dust payment from the lookalike so it lands in the history, and a later copy
    // from that list pays the attacker. The book is the only list this app knows is right, so the
    // warning names the contact and shows both addresses in full.
    if (showLookalike) {
        val saved = lookalike
        if (saved == null) {
            showLookalike = false
        } else {
            AlertDialog(
                onDismissRequest = { showLookalike = false },
                title = { Text("Address looks like a saved contact", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "This is not the address saved as \"${saved.label}\". It is very close to it and may be an imitation.",
                            fontSize = 12.sp
                        )
                        Text("Saved: ${saved.raw}", fontSize = 11.sp, color = Electric)
                        Text("Entered: ${address.trim()}", fontSize = 11.sp, color = Danger)
                        Text(
                            "Address poisoning copies characters of an address you trust, so a payment sent to it goes to someone else. Compare the whole address before you continue.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showLookalike = false }) { Text("Go back") }
                },
                dismissButton = {
                    TextButton(onClick = { showLookalike = false; showConfirm = true }) {
                        Text("Review anyway", color = Danger)
                    }
                }
            )
        }
    }

    if (showConfirm) {
        val confirmAmount = Amounts.parse(amountText) ?: 0L
        val trimmedRecipient = address.trim()
        val savedContact = savedBook?.labels?.firstOrNull { it.raw.trim() == trimmedRecipient }
        val hasSavedContacts = !savedBook?.labels.isNullOrEmpty()
        val highFee = estimate?.let { isHighFee(it.feeSatoshis, it.recipientSatoshis) } == true
        var highFeeAck by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showConfirm = false; passphraseState.edit { replace(0, length, "") } },
            title = { Text("Confirm transaction", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("RECIPIENT", color = DarkMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    // Full destination address, never shortened, so the sender can check all of it.
                    Text(trimmedRecipient, fontSize = 12.sp)
                    if (savedContact != null) {
                        Text("Matches saved contact: ${savedContact.label}", fontSize = 11.sp, color = Success, fontWeight = FontWeight.SemiBold)
                    } else if (hasSavedContacts) {
                        Text("This address is not in your saved contacts. Compare the whole address.", fontSize = 11.sp, color = Danger, fontWeight = FontWeight.SemiBold)
                    }
                    if (label.isNotBlank()) Text(label, fontSize = 12.sp, color = Electric, fontWeight = FontWeight.SemiBold)
                    HorizontalDivider(color = Color(0xFF1D2F3E))
                    DetailRow("Amount", Amounts.formatFixed(confirmAmount) + " STOHN")
                    DetailRow("Network fee", estimate?.let { Amounts.formatFixed(it.feeSatoshis) + " STOHN" } ?: "Estimated above")
                    DetailRow("Wallet total", estimate?.let { Amounts.formatFixed(it.totalSatoshis) + " STOHN" } ?: "—")
                    DetailRow("Fee mode", preset.name)
                    if (preset == FeePreset.Custom) {
                        customFeeRateSatPerKb?.let { DetailRow("Custom fee rate", Amounts.format(it) + " STOHN/kB") }
                    }
                    DetailRow("Replaceable", "Yes (RBF): an unconfirmed payment can be replaced with a higher fee")
                    if (highFee) {
                        Text(
                            "This network fee is unusually high compared with the amount sent.",
                            color = Danger,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = highFeeAck, onCheckedChange = { highFeeAck = it }, colors = CheckboxDefaults.colors(checkedColor = Blue))
                            Text("I understand this fee is unusually high", color = Danger, fontSize = 11.sp)
                        }
                    }
                    Text("Check the whole recipient address. Transactions cannot be reversed.", color = DarkMuted, fontSize = 10.sp)
                }
            },
            confirmButton = {
                Button(enabled = !highFee || highFeeAck, onClick = {
                    // The quote the dialog showed is the transaction that gets signed: it is
                    // never rebuilt from the fields, so its fee and recipient cannot drift.
                    val confirmed = estimate ?: return@Button
                    showConfirm = false
                    scope.launch {
                        onBusy(true)
                        val passChars = if (info?.encrypted == true) passphraseState.text.toString().toCharArray() else null
                        // The writable copy now owns the passkey; dropping the text-field String
                        // here means the immutable copy is collectable before the RPC even starts.
                        passphraseState.edit { replace(0, length, "") }
                        try {
                            val txid = node.send(confirmed, passChars)
                            runCatching { withContext(Dispatchers.IO) { persistLabel(bookDir, address.trim(), label, addressBookKey) } }
                            passphraseState.edit { replace(0, length, "") }
                            if (onSent != null) {
                                onSent(SentReceipt(txid, confirmed.recipientSatoshis, address.trim()))
                            } else {
                                toast(context, "Transaction sent")
                                onComplete()
                            }
                        } catch (t: Throwable) {
                            // The whole cause chain decides this, not the top exception: an unknown
                            // outcome or an already-known refusal can arrive wrapped, and calling
                            // either a plain failure is what invites a second payment. The gateway
                            // already recorded the intent; if that store turned out empty, echo the
                            // attempt so the warning still names the payment at risk.
                            when {
                                t.isPaymentAlreadyKnown() -> {
                                    // Core already holds this transaction, so the payment exists. It is
                                    // not a failure, and a retry is not needed: show it as sent and refresh.
                                    // Core holds it, but it may not be one of this wallet's own transactions, so
                                    // the home screen and Transactions may not list it after the refresh below.
                                    passphraseState.edit { replace(0, length, "") }
                                    if (onSent != null) {
                                        onSent(SentReceipt("", confirmed.recipientSatoshis, address.trim()))
                                    } else {
                                        toast(context, "Core already holds this payment; it may not appear in Transactions.")
                                        onComplete()
                                    }
                                }
                                t is PendingSendStateCorruptException -> {
                                    // Nothing was broadcast. The record of an earlier payment cannot be
                                    // read, so its outcome is unknown and the form stays blocked.
                                    toast(context, "The record of earlier payments is damaged. Check Transactions before you send again.")
                                }
                                t is PendingSendUnresolvedException -> {
                                    // The controller refused before broadcasting: an earlier payment may
                                    // exist, so show its record and keep the form blocked.
                                    toast(context, "An earlier payment's outcome is unknown. Check Transactions before you send again.")
                                    pending = t.pending
                                }
                                t.isAmbiguousBroadcast() -> {
                                    toast(context, "Outcome unknown. Check Transactions before you send again.")
                                val reported = runCatching { node.pendingSends() }.getOrDefault(emptyList())
                                pending = reported.ifEmpty {
                                    listOf(
                                        PendingSend(
                                            recipient = confirmed.address,
                                            recipientSatoshis = confirmed.recipientSatoshis,
                                            feeSatoshis = confirmed.feeSatoshis,
                                            createdAtMillis = System.currentTimeMillis()
                                        )
                                    )
                                }
                                }
                            else -> {
                                // Core refused it, so nothing left the app and the reason is true.
                                toast(context, "Payment not sent: ${t.message}")
                            }
                            }
                        } finally {
                            passChars?.fill('\u0000')
                            passphraseState.edit { replace(0, length, "") }
                            onBusy(false)
                        }
                    }
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { showConfirm = false; passphraseState.edit { replace(0, length, "") } }) { Text("Cancel") } }
        )
    }

    // A damaged record cannot be named, so the confirmation says what clearing means instead: the
    // contents were unreadable, a copy is kept, and the wallet must answer before it goes.
    if (showClearDamaged) {
        AlertDialog(
            onDismissRequest = { showClearDamaged = false },
            title = { Text("Clear the damaged record?", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "The record of earlier payments cannot be read, so the app cannot tell you what it held. Its outcome may be unknown.",
                        fontSize = 12.sp
                    )
                    Text(
                        "Check Transactions first. Clearing unblocks sending, and a payment that already went out could pay twice if you send again without checking.",
                        color = DarkMuted,
                        fontSize = 10.sp
                    )
                    Text(
                        "A copy of the damaged text is kept in app storage. The wallet is asked once more before the record goes.",
                        color = DarkMuted,
                        fontSize = 10.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            onBusy(true)
                            val cleared = runCatching { node.discardCorruptPendingSends() }
                                .onFailure { pendingError = pendingRecordError(it) }
                                .getOrDefault(false)
                            corrupt = runCatching { node.isPendingSendsCorrupt() }
                                .onFailure { pendingError = pendingRecordError(it) }
                                .getOrDefault(corrupt)
                            onBusy(false)
                            showClearDamaged = false
                            toast(
                                context,
                                if (cleared) "Damaged record cleared. Check Transactions before you send."
                                else "Could not check the wallet. The record stays."
                            )
                        }
                    }
                ) { Text("Clear the record", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { showClearDamaged = false }) { Text("Cancel") } }
        )
    }

    // One record at a time, and only after the user confirms the payment this dialog names. The
    // wallet is asked once more before the record goes, so a node that cannot answer keeps it.
    resolveTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { resolveTarget = null },
            title = { Text("Resolve this payment?", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${Amounts.formatFixed(target.recipientSatoshis)} STOHN to ${target.recipient}",
                        fontSize = 12.sp
                    )
                    Text(
                        "The wallet is asked once more. If it answers, this record is dropped and any other pending payment stays listed. A second send could still pay twice if the first one reached the network.",
                        color = DarkMuted,
                        fontSize = 10.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            onBusy(true)
                            val resolved = runCatching { node.resolvePendingSend(target) }
                            resolved.exceptionOrNull()?.let { pendingError = pendingRecordError(it) }
                            val remaining = resolved.getOrDefault(pending)
                            pending = remaining
                            onBusy(false)
                            resolveTarget = null
                            toast(
                                context,
                                if (remaining.any { it == target }) "Could not check the wallet. The payment stays listed."
                                else "Payment resolved"
                            )
                        }
                    }
                ) { Text("Check and resolve") }
            },
            dismissButton = { TextButton(onClick = { resolveTarget = null }) { Text("Cancel") } }
        )
    }
}


/**
 * Searchable address book backed by the same `labels.json` the send screen writes, so everything
 * here travels inside the encrypted backup container.
 */
@Composable
fun AddressBookPage(onSend: (String) -> Unit, addressBookDir: File? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bookDir = addressBookDir ?: remember { File(context.filesDir, ADDRESS_BOOK_DIR) }
    val addressBookKey = remember { AddressBookKey.get() }
    var query by rememberSaveable { mutableStateOf("") }
    val initialBook = remember(bookDir) { AddressBook.loadState(bookDir, addressBookKey) }
    var entries by remember(bookDir) {
        mutableStateOf((initialBook as? AddressBookLoadState.Loaded)?.book?.labels ?: emptyList())
    }
    var bookProblem by remember(bookDir) { mutableStateOf(addressBookStateProblem(initialBook)) }
    var draftAddress by rememberSaveable { mutableStateOf("") }
    var draftLabel by rememberSaveable { mutableStateOf("") }
    var editingRaw by rememberSaveable { mutableStateOf("") }
    var showEditor by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<AddressBookLabel?>(null) }

    fun write(next: List<AddressBookLabel>) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { AddressBook.save(bookDir, next, addressBookKey) } }
            saved.onFailure { toast(context, "Could not save the address book", short = true) }
            val state = withContext(Dispatchers.IO) { runCatching { AddressBook.loadState(bookDir, addressBookKey) }.getOrNull() }
            bookProblem = addressBookStateProblem(state)
            entries = (state as? AddressBookLoadState.Loaded)?.book?.labels ?: entries
        }
    }

    val visible = remember(entries, query) {
        val needle = query.trim().lowercase()
        entries
            .filter { needle.isEmpty() || it.label.lowercase().contains(needle) || it.raw.lowercase().contains(needle) }
            .sortedBy { it.label.lowercase() }
    }
    val renaming = showEditor && editingRaw.isNotEmpty()

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Search") },
            placeholder = { Text("Name or address") },
            singleLine = true,
            shape = RoundedCornerShape(15.dp),
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear search", tint = DarkMuted) }
            }
        )
        bookProblem?.let { problem ->
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                border = androidx.compose.foundation.BorderStroke(1.dp, Electric),
                modifier = Modifier.padding(top = 8.dp)
            ) {
                Text(problem, Modifier.padding(12.dp), color = Color(0xFFE9B455), fontSize = 11.sp)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("${visible.size} saved", color = DarkMuted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { editingRaw = ""; draftAddress = ""; draftLabel = ""; showEditor = true }) {
                Icon(Icons.Default.Add, null, Modifier.size(16.dp), tint = Electric)
                Spacer(Modifier.width(4.dp))
                Text("Add", color = Electric, fontSize = 12.sp)
            }
        }
        when {
            visible.isEmpty() && entries.isEmpty() -> EmptyCard("No saved names yet. A name is saved when you send, or add one here.")
            visible.isEmpty() -> EmptyCard("Nothing matches \"${query.trim()}\"")
            else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
                items(visible, key = { it.raw }) { entry ->
                    AddressBookRow(
                        entry = entry,
                        onSend = { onSend(entry.raw) },
                        onRename = {
                            draftAddress = entry.raw
                            draftLabel = entry.label
                            editingRaw = entry.raw
                            showEditor = true
                        },
                        onDelete = { pendingDelete = entry }
                    )
                }
            }
        }
    }

    if (showEditor) {
        AlertDialog(
            onDismissRequest = { showEditor = false },
            containerColor = DarkSurface2,
            title = { Text(if (renaming) "Rename contact" else "Add contact", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!renaming) OutlinedTextField(
                        value = draftAddress,
                        onValueChange = { draftAddress = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Address") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                    OutlinedTextField(
                        value = draftLabel,
                        onValueChange = { draftLabel = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Name") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val addr = draftAddress.trim()
                    val name = draftLabel.trim()
                    when {
                        name.isEmpty() -> toast(context, "Enter a name for this address", short = true)
                        renaming -> {
                            val raw = editingRaw
                            write(entries.map { if (it.raw == raw) AddressBookLabel(raw, name) else it })
                            showEditor = false
                        }
                        addr.isEmpty() -> toast(context, "Enter an address", short = true)
                        else -> {
                            write(entries.filter { it.raw != addr } + AddressBookLabel(addr, name))
                            showEditor = false
                        }
                    }
                }) { Text("Save", color = Electric) }
            },
            dismissButton = { TextButton(onClick = { showEditor = false }) { Text("Cancel") } }
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = DarkSurface2,
            title = { Text("Remove ${target.label}?", fontWeight = FontWeight.Bold) },
            text = { Text("${target.raw} is removed from your address book only. Wallet and coins are untouched.", fontSize = 12.sp, color = DarkMuted) },
            confirmButton = {
                TextButton(onClick = { write(entries.filterNot { it.raw == target.raw }); pendingDelete = null }) { Text("Remove", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }
}


@Composable
private fun AddressBookRow(entry: AddressBookLabel, onSend: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(entry.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(entry.raw, color = DarkMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
            IconButton(onClick = onSend, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.NorthEast, "Send to ${entry.label}", tint = Electric, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { copy(context, entry.raw) }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.ContentCopy, "Copy address", tint = DarkMuted, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onRename, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Edit, "Rename", tint = DarkMuted, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.DeleteOutline, "Remove", tint = Danger, modifier = Modifier.size(18.dp))
            }
        }
    }
}


/** Explains why saved labels are unavailable, or null when they loaded or none exist. */
internal fun addressBookStateProblem(state: AddressBookLoadState?): String? = when (state) {
    AddressBookLoadState.KeystoreUnavailable ->
        "Saved address labels could not be read because the device key is unavailable. Saved-contact checks are off, and the existing book is not overwritten."
    AddressBookLoadState.Corrupted ->
        "Saved address labels are damaged and could not be read. Saved-contact checks are off, and the damaged book is not overwritten."
    AddressBookLoadState.DecryptionFailed ->
        "Saved address labels could not be decrypted. Saved-contact checks are off, and the existing book is not overwritten."
    else -> null
}

/** Fee above this percent of the amount counts as unusually high and needs a second acknowledgement. */
internal const val HIGH_FEE_PERCENT = 10L

internal fun isHighFee(feeSatoshis: Long, recipientSatoshis: Long): Boolean =
    feeSatoshis > 0L && recipientSatoshis > 0L && feeSatoshis * 100L > recipientSatoshis * HIGH_FEE_PERCENT

/** Saves the label typed on the send screen; clearing the field removes the saved entry. */
private fun persistLabel(dir: File, address: String, label: String, key: javax.crypto.SecretKey? = null) {
    if (address.isBlank()) return
    val trimmed = label.trim()
    // Only a readable or empty book may be edited. An unreadable book is preserved as it is, so a
    // save never replaces labels that could not be loaded.
    val others = when (val state = AddressBook.loadState(dir, key)) {
        is AddressBookLoadState.Loaded -> state.book.labels
        AddressBookLoadState.Empty -> emptyList()
        else -> return
    }.filter { it.raw != address }
    val updated = if (trimmed.isEmpty()) others else others + AddressBookLabel(address, trimmed)
    AddressBook.save(dir, updated, key)
}


/** Network fee choice: let Core estimate it, or set a custom rate in STOHN per kilobyte. */
enum class FeePreset(val label: String) {
    Automatic("Automatic · estimated by your node"),
    Custom("Custom · set your own fee rate");

    companion object {
        fun of(name: String): FeePreset = entries.firstOrNull { it.name == name } ?: Automatic
    }
}


/**
 * One Receive action: icon above its label so the text stays on one line even when three buttons
 * share a narrow phone width. A side-by-side icon used to squeeze labels into stacked letters.
 */
@Composable
private fun ReceiveAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 64.dp),
        shape = RoundedCornerShape(13.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(icon, null, Modifier.size(18.dp))
            Text(
                label,
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center
            )
        }
    }
}


/** What the success screen needs to show after Core accepts a payment. */
data class SentReceipt(
    val txid: String,
    val amountSatoshis: Long,
    val recipient: String
)


@Composable
fun SentSuccessPage(
    receipt: SentReceipt?,
    onViewDetails: () -> Unit,
    onDone: () -> Unit
) {
    if (receipt == null) {
        LaunchedEffect(Unit) { onDone() }
        return
    }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            onClick = onViewDetails,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(44.dp),
            color = Color(0xFF101B24),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF203548))
        ) {
            Row(
                Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Surface(shape = RoundedCornerShape(50), color = Success, modifier = Modifier.size(58.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = "Payment sent",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text("Sent!", fontWeight = FontWeight.Bold, fontSize = 24.sp, color = DarkText)
                    Text(
                        "${Amounts.format(receipt.amountSatoshis)} STOHN",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = DarkMuted
                    )
                }
                Icon(Icons.Default.ChevronRight, null, tint = DarkMuted)
            }
        }
        Spacer(Modifier.height(26.dp))
        Text(
            "You have sent ${Amounts.format(receipt.amountSatoshis)} STOHN to",
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = DarkText,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            receipt.recipient,
            fontSize = 14.sp,
            color = Electric,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onViewDetails,
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.White,
                contentColor = Color(0xFF0B1724)
            ),
            contentPadding = PaddingValues(horizontal = 26.dp, vertical = 14.dp)
        ) {
            Text("View Details", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Default.ChevronRight, null, modifier = Modifier.size(18.dp), tint = Color(0xFF0B1724))
        }
        Spacer(Modifier.height(10.dp))
        TextButton(onClick = onDone) { Text("Back to home", color = DarkMuted) }
    }
}


@Composable
fun ReceivePage(
    addresses: List<NodeController.ReceiveAddressSummary>,
    balanceSatoshis: Long,
    busy: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit
) {
    val context = LocalContext.current
    val currentAddress = addresses.firstOrNull { it.current }?.address ?: addresses.lastOrNull()?.address.orEmpty()
    val bitmap = remember(currentAddress) { currentAddress.takeIf { it.isNotBlank() }?.let { qr(it, 720) } }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Receive STOHN", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Share this address to receive funds", color = DarkMuted, fontSize = 12.sp)
        Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1824)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF203548))) {
            Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                bitmap?.let { Image(it.asImageBitmap(), "Stohn receive QR code", Modifier.size(238.dp)) }
                Text(currentAddress, fontSize = 12.sp, color = DarkText, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ReceiveAction(
                        label = "Copy",
                        icon = Icons.Default.ContentCopy,
                        onClick = { onCopy(currentAddress) },
                        modifier = Modifier.weight(1f)
                    )
                    ReceiveAction(
                        label = "Share",
                        icon = Icons.Default.Share,
                                                    onClick = {
                            runCatching {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, currentAddress)
                                }
                                context.startActivity(Intent.createChooser(intent, "Share Stohn address"))
                            }.onFailure { t ->
                                android.util.Log.e("StohnWallet", "share address failed", t)
                                NodeController.appendDiagnostic(context, "ShareAddress", "share address failed", t)
                                runCatching { CrashLogCapture.append("share address failed: ${failureCause(t)}") }
                                toast(context, "Could not share address: ${failureCause(t)}", short = true)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ReceiveAction(
                        label = "QR Image",
                        icon = Icons.Default.QrCode2,
                                                    onClick = {
                            runCatching {
                                val png = bitmap?.let { b -> shareableQrImage(context, b) }
                                if (png == null) {
                                    toast(context, "Unable to build the QR image", short = true)
                                    return@runCatching
                                }
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    context, context.packageName + ".fileprovider", png
                                )
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/png"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, "Share Stohn QR code"))
                            }.onFailure { t ->
                                android.util.Log.e("StohnWallet", "share QR failed", t)
                                NodeController.appendDiagnostic(context, "ShareQr", "share QR failed", t)
                                runCatching { CrashLogCapture.append("share QR failed: ${failureCause(t)}") }
                                toast(context, "Could not share QR code: ${failureCause(t)}", short = true)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        Text("Use the current address for STOHN. Check the address before sharing.", color = DarkMuted, fontSize = 10.sp, textAlign = TextAlign.Center)
        OutlinedButton(
            onClick = onRegenerate,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (busy) "Creating new address…" else "Regenerate New Address")
        }
        Text("A new address is used for new payments. Every earlier address stays active in this wallet.", color = DarkMuted, fontSize = 10.sp, textAlign = TextAlign.Center)
        if (addresses.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1824)),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF203548))
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Wallet Address Aggregation", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text("Combined wallet balance: ${Amounts.formatFixed(balanceSatoshis)} STOHN", color = Electric, fontSize = 12.sp)
                    Text("Balance from all receiving addresses is combined. Earlier addresses stay active.", color = DarkMuted, fontSize = 10.sp)
                    addresses.asReversed().forEach { entry ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (entry.current) {
                                        Text("Current", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text("Received ${Amounts.formatFixed(entry.receivedSatoshis)} STOHN", color = DarkMuted, fontSize = 10.sp)
                                }
                                Text(entry.address, fontSize = 11.sp, color = DarkText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = { onCopy(entry.address) }) { Text("Copy", color = Electric, fontSize = 11.sp) }
                        }
                    }
                }
            }
        }
    }
}


@Composable
fun FeeSummary(fee: WalletRpc.FeeEstimate, subtract: Boolean) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Estimated transaction fee", fontWeight = FontWeight.Bold)
            Text("Fee: ${Amounts.formatFixed(fee.feeSatoshis)} STOHN")
            Text("Recipient receives: ${Amounts.formatFixed(fee.recipientSatoshis)} STOHN")
            Text("Wallet deducted: ${Amounts.formatFixed(fee.totalSatoshis)} STOHN")
            Text(if (subtract) "Fee is taken from the entered amount." else "Fee is added to the wallet deduction.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
        }
    }
}
