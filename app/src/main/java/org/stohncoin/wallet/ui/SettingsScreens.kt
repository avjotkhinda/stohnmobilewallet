package org.stohncoin.wallet.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.PaymentNotifier
import org.stohncoin.wallet.core.SendGateway
import org.stohncoin.wallet.core.SeedConnectionSelfTest
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.BackupVerification
import org.stohncoin.wallet.wallet.WalletRpc
import org.stohncoin.wallet.security.AppAuthManager
import org.stohncoin.wallet.security.BiometricKey

@Composable
fun WalletManagerPage(
    balance: Long,
    info: WalletRpc.WalletInfoSnapshot?,
    wallets: List<NodeController.WalletSummary>,
    activeWalletName: String?,
    nodeRunning: Boolean,
    onImport: () -> Unit,
    onSecurity: () -> Unit,
    // The name, backup, passkey and app-lock questions are asked by the setup screen.
    onCreate: () -> Unit,
    onSwitch: (String) -> Unit,
    onUnload: (String) -> Unit,
    onDelete: (String) -> Unit = {},
    onBackup: (String) -> Unit = {}
) {
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
        item { Text("Your wallets", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Manage the wallets on this device", color = DarkMuted, fontSize = 12.sp) }
        if (wallets.isEmpty()) {
            item {
                Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0E2030)), border = androidx.compose.foundation.BorderStroke(1.dp, Blue)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(15.dp), color = Color(0xFF0B3154)) { Icon(Icons.Default.AccountBalanceWallet, null, Modifier.padding(13.dp), tint = Electric) }
                        Spacer(Modifier.width(13.dp))
                        Column(Modifier.weight(1f)) {
                            Text(activeWalletName ?: "Wallet is loading", fontWeight = FontWeight.Bold)
                            Text(if (nodeRunning) "Loading wallet details…" else "Start the node to load the wallet", color = DarkMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        items(wallets, key = { it.name }) { wallet ->
            Card(
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E2030)),
                border = androidx.compose.foundation.BorderStroke(1.dp, if (wallet.active) Blue else Color(0xFF1D2F3E))
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(15.dp), color = Color(0xFF0B3154)) { Icon(Icons.Default.AccountBalanceWallet, null, Modifier.padding(13.dp), tint = Electric) }
                        Spacer(Modifier.width(13.dp))
                        Column(Modifier.weight(1f)) {
                            Text(wallet.name, fontWeight = FontWeight.Bold)
                            Text(
                                when {
                                    wallet.active -> "${Amounts.format(balance)} STOHN"
                                    wallet.loaded -> "Open in the node"
                                    else -> "On disk"
                                },
                                color = DarkMuted, fontSize = 12.sp
                            )
                        }
                        if (wallet.active) {
                            Surface(shape = RoundedCornerShape(20.dp), color = Color(0xFF0D3833)) {
                                Text(
                                    "ACTIVE",
                                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    color = Success,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (nodeRunning && !wallet.active) {
                            TextButton(onClick = { onSwitch(wallet.name) }) { Text("Switch", color = Electric, fontSize = 12.sp) }
                            if (wallet.loaded) {
                                TextButton(onClick = { onUnload(wallet.name) }) { Text("Unload", color = Danger, fontSize = 12.sp) }
                            }
                        }
                        TextButton(onClick = { pendingDelete = wallet.name }) { Text("Delete", color = Danger, fontSize = 12.sp) }
                    }
                }
            }
        }
        if (!nodeRunning) {
            item { Text("Start the node to create, switch or unload wallets. You can delete wallets while the node is stopped.", color = Electric, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp)) }
        }
        if (nodeRunning) {
            item {
                SettingCard("Create wallet", "Add a new wallet on this network", Icons.Default.Add, onCreate)
            }
        }
        item { SettingCard("Wallet protection", if (info?.encrypted == true) "Encrypted with a passkey" else "Add a passkey to protect spending", Icons.Default.Shield, onSecurity) }
        item { SettingCard("Import wallet.dat", "Recover or migrate a Stohn Core wallet", Icons.Default.FileOpen, onImport) }
        item {
            Text(
                "Each wallet has its own balance, addresses and transactions. Unload closes a wallet " +
                    "in the running node but keeps its file on this device. Switching loads the wallet " +
                    "in the running node. Delete permanently removes the wallet file from this device.",
                color = DarkMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
    pendingDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete wallet '$name'?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This permanently deletes the wallet file from this device. If you have no backup, " +
                        "the funds in this wallet cannot be recovered. If this is the active wallet, " +
                        "the app switches to another wallet on this network first." +
                        if (nodeRunning) " You can create an encrypted backup first." else "",
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDelete(name)
                }) { Text("Delete", color = Danger) }
            },
            dismissButton = {
                Row {
                    if (nodeRunning) {
                        TextButton(onClick = {
                            pendingDelete = null
                            onBackup(name)
                        }) { Text("Back up first", color = Electric) }
                    }
                    TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
                }
            }
        )
    }
}


@Composable
fun ActivityPage(
    state: NodeController.State,
    txs: List<WalletRpc.WalletTransaction>,
    onTransaction: (WalletRpc.WalletTransaction) -> Unit,
    // The same seam the send screen uses: this screen also needs to know whether the pending
    // record is damaged, and to clear it once the user has checked the payments here.
    node: SendGateway,
    onBusy: (Boolean) -> Unit = {},
    onSend: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var filter by rememberSaveable { mutableStateOf("All") }
    // True while the stored record of earlier payments cannot be read. Sending is blocked in that
    // state, so the list offers the same way out the send screen does: check the payments here,
    // then clear the damaged record, and only when the wallet answers once more.
    var corrupt by remember { mutableStateOf(false) }
    var showClearDamaged by remember { mutableStateOf(false) }
    LaunchedEffect(node) {
        corrupt = runCatching { node.isPendingSendsCorrupt() }.getOrDefault(false)
    }
    val visible = txs.filter { filter == "All" || (filter == "Received" && it.amountSatoshis >= 0) || (filter == "Sent" && it.amountSatoshis < 0) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 18.dp)) {
        item { Text("Transactions", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("${state.peers} peers connected to your node", color = DarkMuted, fontSize = 12.sp) }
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
                                "and sending stays blocked. This is the list to check: if this payment went " +
                                "out, it may not be shown while the record is damaged, so compare the " +
                                "balance and the address before you clear it.",
                            fontSize = 11.sp
                        )
                        Text(
                            "Clearing keeps a copy of the damaged text under its own key and asks the wallet once more. If the wallet cannot answer, the record stays.",
                            color = DarkMuted,
                            fontSize = 10.sp
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onSend) {
                                Text("Open Send", color = Electric, fontSize = 12.sp)
                            }
                            TextButton(onClick = { showClearDamaged = true }) {
                                Text("Clear the damaged record", color = Danger, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("All", "Received", "Sent").forEach { option ->
                    FilterChip(selected = filter == option, onClick = { filter = option }, label = { Text(option) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Blue, selectedLabelColor = Color.White))
                }
            }
        }
        if (visible.isEmpty()) item { EmptyCard(if (txs.isEmpty()) "No transactions yet" else "No ${filter.lowercase()} transactions") }
        items(visible, key = { it.txid + it.time }) { tx -> TransactionRow(tx) { onTransaction(tx) } }
    }

    // The same confirmation the send screen shows: the damaged text cannot be named, so the user
    // confirms what clearing means, and the wallet is asked once more before the record goes.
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
                        "You are on Transactions, so check the payments below before you clear. Clearing unblocks sending, and a payment that already went out could pay twice if you send again without checking.",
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
                            val cleared = runCatching { node.discardCorruptPendingSends() }.getOrDefault(false)
                            corrupt = runCatching { node.isPendingSendsCorrupt() }.getOrDefault(corrupt)
                            onBusy(false)
                            showClearDamaged = false
                            Toast.makeText(
                                context,
                                if (cleared) "Damaged record cleared. Check Transactions before you send."
                                else "Could not check the wallet. The record stays.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                ) { Text("Clear the record", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { showClearDamaged = false }) { Text("Cancel") } }
        )
    }
}


@Composable
fun NodeFact(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(label, color = DarkMuted, fontSize = 12.sp, modifier = Modifier.weight(1f)); Text(value, fontSize = 12.sp, fontWeight = FontWeight.Medium) }
}


@Composable
fun SettingsPage(
    state: NodeController.State,
    info: WalletRpc.WalletInfoSnapshot?,
    onSecurity: () -> Unit,
    onImport: () -> Unit,
    onLock: () -> Unit,
    onNode: () -> Unit,
    onWallets: () -> Unit,
    onAddressBook: () -> Unit,
    onCoins: () -> Unit = {},
    onDiagnostics: () -> Unit = {},
    onAppearance: () -> Unit = {},
    // The peer Core started without, so the row that opens Node Status says so too.
    skippedPeer: String? = null
) {
    val context = LocalContext.current
    var paymentNotificationsEnabled by remember { mutableStateOf(PaymentNotifier.isEnabled(context)) }
    var notificationPrivacy by remember { mutableStateOf(PaymentNotifier.isPrivacyEnabled(context)) }
    var notificationPermissionOn by remember { mutableStateOf(PaymentNotifier.notificationsAvailable(context)) }
    var batteryOptimizationIgnored by remember { mutableStateOf(NodeController.isIgnoringBatteryOptimizations(context)) }
    var batteryBackgroundRestricted by remember { mutableStateOf(NodeController.isBackgroundRestricted(context)) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        notificationPermissionOn = PaymentNotifier.notificationsAvailable(context)
        if (!notificationPermissionOn) {
            toast(context, "Android notifications are still off for this app", short = true)
        }
    }
    // Refresh the Android permission state when the user returns from system settings.
    LifecycleResumeEffect(Unit) {
        notificationPermissionOn = PaymentNotifier.notificationsAvailable(context)
        batteryOptimizationIgnored = NodeController.isIgnoringBatteryOptimizations(context)
        batteryBackgroundRestricted = NodeController.isBackgroundRestricted(context)
        onPauseOrDispose { }
    }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
        item { Text("Settings", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Wallet and node preferences", color = DarkMuted, fontSize = 12.sp) }
        item { Text("PREFERENCES", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, modifier = Modifier.padding(top = 8.dp)) }
        item {
            SettingToggleCard(
                title = "Payment notifications",
                subtitle = when {
                    !paymentNotificationsEnabled -> "Off"
                    !notificationPermissionOn -> "On · Android notifications are off"
                    else -> "On · Sent and received payments"
                },
                icon = Icons.Default.Notifications,
                checked = paymentNotificationsEnabled,
                onCheckedChange = { enabled ->
                    runCatching { PaymentNotifier.setEnabled(context, enabled) }
                        .onSuccess {
                            paymentNotificationsEnabled = enabled
                            if (enabled) {
                                notificationPermissionOn = PaymentNotifier.notificationsAvailable(context)
                                if (!notificationPermissionOn && Build.VERSION.SDK_INT >= 33) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        }
                        .onFailure {
                            toast(context, "${it.message ?: "Could not save the payment notification setting"} (${failureCause(it)})", short = false)
                        }
                }
            )
        }
        if (!notificationPermissionOn) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(17.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2410)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Electric)
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, null, tint = Electric, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Android notifications are off", color = Electric, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        Text(
                            "Android does not allow Stohn Wallet to show notifications, so payment alerts cannot appear.",
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                        OutlinedButton(onClick = {
                            val intent = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                            }
                            runCatching { context.startActivity(intent) }
                        }) { Text("Open notification settings", color = Electric) }
                    }
                }
            }
        }
        item { SettingCard("Security", "PIN, passkey and wallet protection", Icons.Default.Lock, onSecurity) }
        // The same gate Node Status and Diagnostics put on the controller's record: only a Core
        // being started without the peer right now may name it. A stopped node is skipping nothing,
        // and the value left from the last run would otherwise read as news about a node that is down.
        item { SettingCard("Node Status", "${state.status} · ${state.peers} peers", Icons.Default.Dns, onNode, warning = if (state.isRunning) skippedPeer else null) }
        item {
            SettingToggleCard(
                title = "Hide amounts in notifications",
                subtitle = if (notificationPrivacy) "On · Amounts and addresses are hidden" else "Off · Full payment details shown",
                icon = Icons.Default.Lock,
                checked = notificationPrivacy,
                onCheckedChange = { enabled ->
                    runCatching { PaymentNotifier.setPrivacyEnabled(context, enabled) }
                        .onSuccess { notificationPrivacy = enabled }
                        .onFailure {
                            toast(context, "${it.message ?: "Could not save the notification privacy setting"} (${failureCause(it)})", short = false)
                        }
                }
            )
        }
        item { SettingCard("Wallet", if (info?.encrypted == true) "Encrypted wallet · Manage keys" else "Manage wallet and keys", Icons.Default.AccountBalanceWallet, onWallets) }
        item { SettingCard("Address Book", "Saved names for people you pay", Icons.Default.Person, onAddressBook) }
        item { SettingCard("Coins", "View unspent outputs (coin control)", Icons.Default.Payments, onCoins) }
        item { SettingCard("Import wallet.dat", "Migrate with official Core tooling", Icons.Default.FileOpen, onImport) }
        item { SettingCard("Lock Wallet", "Remove the decryption key from memory", Icons.Default.Lock, onLock) }
        item { SettingCard("Appearance", "Theme and motion", Icons.Default.Palette, onAppearance) }
        item {
            SettingCard(
                "Battery optimization",
                when {
                    batteryOptimizationIgnored -> "Allowed · Tap to change in Android settings"
                    batteryBackgroundRestricted -> "Restricted · Tap to allow"
                    else -> "Optimized · Tap to allow"
                },
                Icons.Default.BatteryFull,
                onClick = { NodeController.openBatteryOptimizationSettings(context) }
            )
        }
        item { SettingCard("About Stohn", "Full node · Local RPC", Icons.Default.Info, {}) }
        item {
            SettingCard(
                "Node diagnostics",
                "View or share the persistent node/crash log",
                Icons.Default.BugReport,
                onClick = onDiagnostics
            )
        }
        item {
            SettingCard(
                "Share crash log",
                "Copy or send the latest runtime log",
                Icons.Default.BugReport,
                onClick = { shareCrashLog(context, "Stohn Wallet crash log") }
            )
        }
    }
}


@Composable
fun AppearancePage() {
    val context = LocalContext.current
    var themeIndex by remember { mutableStateOf(Appearance.themeIndex.value) }
    var animationEnabled by remember { mutableStateOf(Appearance.animationEnabled.value) }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
        item { Text("Appearance", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Theme and motion", color = DarkMuted, fontSize = 12.sp) }
        item { Text("THEME", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, modifier = Modifier.padding(top = 8.dp)) }
        items(Appearance.themes.size) { index ->
            val theme = Appearance.themes[index]
            Card(
                onClick = {
                    themeIndex = index
                    Appearance.setTheme(context, index)
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(17.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)),
                border = androidx.compose.foundation.BorderStroke(1.dp, if (themeIndex == index) Blue else Color(0xFF1D2F3E))
            ) {
                Row(Modifier.padding(horizontal = 15.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(13.dp), color = theme.scheme.primary.copy(alpha = 0.2f), border = androidx.compose.foundation.BorderStroke(1.dp, theme.scheme.primary)) {
                        Box(Modifier.size(22.dp)) {}
                    }
                    Spacer(Modifier.width(13.dp))
                    Column(Modifier.weight(1f)) {
                        Text(theme.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                    if (themeIndex == index) {
                        Icon(Icons.Default.Check, null, tint = Blue, modifier = Modifier.size(19.dp))
                    }
                }
            }
        }
        item { Text("MOTION", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, modifier = Modifier.padding(top = 8.dp)) }
        item {
            SettingToggleCard(
                title = "Breathing animation",
                subtitle = if (animationEnabled) "On · Animated backdrop" else "Off · Static backdrop",
                icon = Icons.Default.AutoAwesome,
                checked = animationEnabled,
                onCheckedChange = { enabled ->
                    animationEnabled = enabled
                    Appearance.setAnimation(context, enabled)
                }
            )
        }
        item {
            Text(
                "Theme changes apply right away. Restart the app if the backdrop does not update.",
                color = DarkMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}


@Composable
private fun SettingToggleCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Card(
        onClick = { onCheckedChange(!checked) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))
    ) {
        Row(Modifier.padding(horizontal = 15.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = Electric)
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(subtitle, color = DarkMuted, fontSize = 10.sp)
            }
            Switch(checked = checked, onCheckedChange = null, colors = SwitchDefaults.colors(checkedTrackColor = Blue, checkedThumbColor = Color.White))
        }
    }
}


@Composable
fun DiagnosticsPage(
    network: RuntimeBackend.Network = RuntimeBackend.Network.MAINNET,
    customPeer: String? = null,
    // The peer Core started without, so a 0-peer node is explained here too: this page is the one
    // reached from the logs themselves, without passing through Node Status.
    skippedPeer: String? = null,
    // The same gate Node Status puts on its ignored-peer warning: the controller's record belongs
    // to the run that is (or was last) up, so only a Core being started without the peer right now
    // may name it. A stopped node is not skipping anything yet, and a record left over from the
    // previous run would otherwise read as news about a node that is down.
    running: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val maxBytes = 64 * 1024
    var content by remember { mutableStateOf(readNodeDiagnostics(context, maxBytes)) }
    var showClearDialog by remember { mutableStateOf(false) }
    var runningSelfTest by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            Text("Node diagnostics", fontSize = 25.sp, fontWeight = FontWeight.Bold)
            Text("Most recent 64 KiB of node, crash and Core output logs, including rotated files", color = DarkMuted, fontSize = 12.sp)
            if (running && skippedPeer != null) IgnoredPeerWarning(skippedPeer, Modifier.padding(top = 6.dp))
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { content = readNodeDiagnostics(context, maxBytes) }) { Text("Refresh") }
                    Button(onClick = { shareNodeDiagnostics(context, "Stohn Wallet node diagnostics") }) { Text("Share log") }
                    OutlinedButton(onClick = { showClearDialog = true }) { Text("Clear") }
                }
                Button(
                    onClick = {
                        if (runningSelfTest) return@Button
                        runningSelfTest = true
                        scope.launch {
                            try {
                                val report = SeedConnectionSelfTest.run(network, customPeer)
                                NodeController.appendDiagnostic(context, "SeedSelfTest", report)
                                toast(context, "Seed self-test finished", short = true)
                            } catch (t: Throwable) {
                                NodeController.appendDiagnostic(context, "SeedSelfTest", "failed", t)
                                toast(context, "Seed self-test failed: ${failureCause(t)}")
                            } finally {
                                content = readNodeDiagnostics(context, maxBytes)
                                runningSelfTest = false
                            }
                        }
                    },
                    enabled = !runningSelfTest
                ) { Text(if (runningSelfTest) "Running seed self-test…" else "Run seed self-test") }
                Text(
                    "Resolves the fixed peers and Stohn's seeds for ${network.label} and attempts TCP connections to show whether DNS, routing, or the seeds are failing.",
                    color = DarkMuted,
                    fontSize = 11.sp
                )
            }
        }
        item {
            if (content.isBlank()) {
                Text("No node diagnostics have been recorded yet.", color = DarkMuted, fontSize = 12.sp)
            } else {
                SelectionContainer {
                    Text(content, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 14.sp)
                }
            }
        }
    }
    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    clearNodeDiagnostics(context)
                    content = ""
                    showClearDialog = false
                    Toast.makeText(context, "Diagnostics cleared", Toast.LENGTH_SHORT).show()
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { showClearDialog = false }) { Text("Cancel") } },
            title = { Text("Clear diagnostics?") },
            text = { Text("This deletes the current and rotated node/crash logs from this device.", color = DarkMuted, fontSize = 12.sp) }
        )
    }
}


/** Human-readable form of the re-lock grace stored by [AppAuthManager.lockGraceMillis]. */
private fun graceLabel(millis: Long): String = when (millis) {
    0L -> "Immediately in background"
    AppAuthManager.DEFAULT_LOCK_GRACE_MILLIS -> "After 30 seconds in background"
    120_000L -> "After 2 minutes in background"
    else -> "After ${millis / 1000L} seconds in background"
}


/**
 * Store and side effects behind [SecurityPage].
 *
 * The default seams call [AppAuthManager], the biometric key and a real `Toast`. Tests pass a
 * fake so the success path of this page runs on the JVM without the Android keystore.
 */
class SecuritySettingsSeams(
    val isAppLockEnabled: () -> Boolean,
    val isBiometricEnabled: () -> Boolean,
    val hasPin: () -> Boolean,
    val lockGraceMillis: () -> Long,
    val submitPin: (String) -> AppAuthManager.PinVerdict,
    val setPin: (String) -> Boolean,
    val clearPin: () -> Boolean,
    val setBiometricEnabled: (Boolean) -> Boolean,
    val setLockGraceMillis: (Long) -> Boolean,
    val deleteBiometricKey: () -> Unit,
    val toast: (String, Boolean) -> Unit
)

@Composable
private fun rememberSecuritySettingsSeams(): SecuritySettingsSeams {
    val context = LocalContext.current
    return remember(context) {
        SecuritySettingsSeams(
            isAppLockEnabled = { AppAuthManager.isAppLockEnabled(context) },
            isBiometricEnabled = { AppAuthManager.isBiometricEnabled(context) },
            hasPin = { AppAuthManager.hasPin(context) },
            lockGraceMillis = { AppAuthManager.lockGraceMillis(context) },
            submitPin = { AppAuthManager.submitPin(context, it) },
            setPin = { AppAuthManager.setPin(context, it) },
            clearPin = { AppAuthManager.clearPin(context) },
            setBiometricEnabled = { AppAuthManager.setBiometricEnabled(context, it) },
            setLockGraceMillis = { AppAuthManager.setLockGraceMillis(context, it) },
            deleteBiometricKey = { BiometricKey.delete() },
            toast = { message, long ->
                Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
fun SecurityPage(
    info: WalletRpc.WalletInfoSnapshot?,
    onBackup: () -> Unit,
    onChangePasskey: () -> Unit,
    onLock: () -> Unit,
    seams: SecuritySettingsSeams = rememberSecuritySettingsSeams(),
    openPinDialogOnStart: Boolean = false,
    onPinDialogOpened: () -> Unit = {}
) {
    var showPinDialog by remember { mutableStateOf(false) }
    LaunchedEffect(openPinDialogOnStart) {
        if (openPinDialogOnStart) {
            showPinDialog = true
            onPinDialogOpened()
        }
    }
    var appLockEnabled by remember { mutableStateOf(seams.isAppLockEnabled()) }
    var biometricEnabled by remember { mutableStateOf(seams.isBiometricEnabled()) }
    var hasPin by remember { mutableStateOf(seams.hasPin()) }
    var lockGraceMillis by remember { mutableLongStateOf(seams.lockGraceMillis()) }
    var showGraceDialog by remember { mutableStateOf(false) }
    var showBiometricDisableDialog by remember { mutableStateOf(false) }
    var showBiometricEnableDialog by remember { mutableStateOf(false) }

    fun saveLockGrace(value: Long) {
        if (seams.setLockGraceMillis(value)) {
            lockGraceMillis = value
            showGraceDialog = false
        } else {
            seams.toast("Could not save the re-lock setting", true)
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Security", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Protect access to your wallet", color = DarkMuted, fontSize = 12.sp) }
        item { Text("APP SECURITY", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, modifier = Modifier.padding(top = 8.dp)) }
        item {
            SettingCard(
                "App Lock (PIN)",
                if (hasPin && appLockEnabled) "Enabled · PIN " + "•".repeat(4) else "Disabled",
                Icons.Default.Lock,
                onClick = { showPinDialog = true }
            )
        }
        item {
            SettingCard(
                "Biometric Unlock",
                if (biometricEnabled) "Enabled" else "Disabled",
                Icons.Default.Fingerprint,
                onClick = {
                    if (biometricEnabled) {
                        showBiometricDisableDialog = true
                    } else if (hasPin) {
                        showBiometricEnableDialog = true
                    } else {
                        seams.toast("Set an app-lock PIN before enabling biometric unlock", true)
                    }
                }
            )
        }
        item {
            SettingCard(
                "Re-lock App",
                graceLabel(lockGraceMillis),
                Icons.Default.Timer,
                onClick = { showGraceDialog = true }
            )
        }
        item { Text("WALLET SECURITY", color = Electric, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, modifier = Modifier.padding(top = 8.dp)) }
        item { SettingCard("Wallet passkey", if (info?.encrypted == true) "Encrypted · Change passkey" else "Not encrypted · Add passkey", Icons.Default.Lock, onChangePasskey) }
        item { SettingCard("Backup Wallet", "Create or restore an encrypted backup", Icons.Default.Backup, onBackup) }
        item { SettingCard("Lock wallet", "Lock spending keys now", Icons.Default.Lock, onLock) }
        item { Text("Your wallet passkey is handled by Stohn Core on this device. Keep a separate, tested backup of your wallet file.", color = DarkMuted, fontSize = 11.sp, modifier = Modifier.padding(4.dp)) }
    }

    if (showGraceDialog) {
        val options = listOf(
            0L to "Immediately",
            AppAuthManager.DEFAULT_LOCK_GRACE_MILLIS to "After 30 seconds",
            120_000L to "After 2 minutes"
        )
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showGraceDialog = false },
            confirmButton = { TextButton(onClick = { showGraceDialog = false }) { Text("Done") } },
            title = { Text("Re-lock App") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "How long the app may stay in the background before the PIN is asked for again. Shorter is safer; a long grace is easier on the biometric prompt and the scanner.",
                        color = DarkMuted,
                        fontSize = 11.sp
                    )
                    options.forEach { (value, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { saveLockGrace(value) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = lockGraceMillis == value,
                                onClick = { saveLockGrace(value) }
                            )
                            Text(label, fontSize = 14.sp)
                        }
                    }
                }
            }
        )
    }

    if (showBiometricEnableDialog) {
        EnableBiometricDialog(
            onDismiss = { showBiometricEnableDialog = false },
            verifyCurrentPin = seams.submitPin,
            onEnabled = {
                if (seams.setBiometricEnabled(true)) {
                    biometricEnabled = true
                    seams.toast("Biometric unlock enabled", false)
                    true
                } else {
                    seams.toast("Could not save biometric unlock setting", true)
                    false
                }
            }
        )
    }

    if (showBiometricDisableDialog) {
        DisableBiometricDialog(
            onDismiss = { showBiometricDisableDialog = false },
            verifyCurrentPin = seams.submitPin,
            onDisabled = {
                if (seams.setBiometricEnabled(false)) {
                    seams.deleteBiometricKey()
                    biometricEnabled = false
                    seams.toast("Biometric unlock disabled", false)
                    true
                } else {
                    seams.toast("Could not save biometric unlock setting", true)
                    false
                }
            }
        )
    }

    if (showPinDialog) {
        SecurityPinDialog(
            hasPin = hasPin,
            onDismiss = { showPinDialog = false },
            verifyCurrentPin = seams.submitPin,
            onPinSaved = { newPin ->
                val changing = hasPin
                if (seams.setPin(newPin)) {
                    hasPin = true
                    appLockEnabled = true
                    seams.toast(if (changing) "PIN changed successfully" else "PIN set successfully", false)
                    true
                } else {
                    seams.toast("Could not save the app-lock PIN", true)
                    false
                }
            },
            onLockDisabled = {
                if (seams.clearPin()) {
                    seams.deleteBiometricKey()
                    hasPin = false
                    appLockEnabled = false
                    biometricEnabled = false
                    seams.toast("App lock disabled", false)
                    true
                } else {
                    seams.toast("Could not disable app lock", true)
                    false
                }
            }
        )
    }
}

/** PIN setup and reset dialog. With an existing PIN, both change and disable require that PIN first. */
@Composable
internal fun SecurityPinDialog(
    hasPin: Boolean,
    onDismiss: () -> Unit,
    verifyCurrentPin: (String) -> AppAuthManager.PinVerdict,
    onPinSaved: (String) -> Boolean,
    onLockDisabled: () -> Boolean
) {
    val currentPinState = remember { TextFieldState() }
    val pinState = remember { TextFieldState() }
    val confirmPinState = remember { TextFieldState() }
    var error by remember { mutableStateOf<String?>(null) }
    fun currentPinAccepted(): Boolean {
        val message = pinCheckError(verifyCurrentPin(currentPinState.text.toString()))
        error = message
        return message == null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(onClick = {
                if (hasPin && !currentPinAccepted()) return@Button
                val pinValue = pinState.text.toString()
                val confirmPinValue = confirmPinState.text.toString()
                if (isValidPinSetup(pinValue, confirmPinValue)) {
                    if (onPinSaved(pinValue)) onDismiss()
                } else {
                    error = "PINs must match and be ${AppAuthManager.pinLengthText()} digits"
                }
            }) { Text(if (hasPin) "Change PIN" else "Set PIN") }
        },
        dismissButton = {
            TextButton(onClick = {
                if (hasPin) {
                    if (!currentPinAccepted()) return@TextButton
                    if (!onLockDisabled()) return@TextButton
                }
                onDismiss()
            }) { Text(if (hasPin) "Disable" else "Cancel") }
        },
        title = { Text(if (hasPin) "Change App Lock PIN" else "App Lock PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasPin) {
                    OutlinedSecureTextField(
                        state = currentPinState,
                        label = { Text("Current PIN") },
                        inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                            error = null
                            val raw = toString()
                            val filtered = filterPinInput(raw)
                            if (filtered != raw) replace(0, length, filtered)
                        },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                    )
                }
                OutlinedSecureTextField(
                    state = pinState,
                    label = { Text(if (hasPin) "New PIN (${AppAuthManager.pinLengthText()} digits)" else "Enter PIN (${AppAuthManager.pinLengthText()} digits)") },
                    inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                        error = null
                        val raw = toString()
                        val filtered = filterPinInput(raw)
                        if (filtered != raw) replace(0, length, filtered)
                    },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                )
                OutlinedSecureTextField(
                    state = confirmPinState,
                    label = { Text("Confirm PIN") },
                    inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                        error = null
                        val raw = toString()
                        val filtered = filterPinInput(raw)
                        if (filtered != raw) replace(0, length, filtered)
                    },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                )
                error?.let { Text(it, color = Danger, fontSize = 11.sp) }
            }
        }
    )
}

/** Biometric unlock can only be turned on after the current PIN is checked. */
@Composable
internal fun EnableBiometricDialog(
    onDismiss: () -> Unit,
    verifyCurrentPin: (String) -> AppAuthManager.PinVerdict,
    onEnabled: () -> Boolean
) {
    BiometricPinDialog(
        title = "Enable biometric unlock",
        message = "Enter your current PIN to turn on biometric unlock.",
        confirmLabel = "Enable",
        onDismiss = onDismiss,
        verifyCurrentPin = verifyCurrentPin,
        onConfirmed = onEnabled
    )
}

/** Biometric unlock can only be turned off after the current PIN is checked. */
@Composable
internal fun DisableBiometricDialog(
    onDismiss: () -> Unit,
    verifyCurrentPin: (String) -> AppAuthManager.PinVerdict,
    onDisabled: () -> Boolean
) {
    BiometricPinDialog(
        title = "Disable biometric unlock",
        message = "Enter your current PIN to turn off biometric unlock.",
        confirmLabel = "Disable",
        onDismiss = onDismiss,
        verifyCurrentPin = verifyCurrentPin,
        onConfirmed = onDisabled
    )
}

/** Asks for the current PIN before biometric unlock changes state. */
@Composable
private fun BiometricPinDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    verifyCurrentPin: (String) -> AppAuthManager.PinVerdict,
    onConfirmed: () -> Boolean
) {
    val currentPinState = remember { TextFieldState() }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(onClick = {
                val message = pinCheckError(verifyCurrentPin(currentPinState.text.toString()))
                if (message != null) {
                    error = message
                    return@Button
                }
                if (onConfirmed()) onDismiss()
            }) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, color = DarkMuted, fontSize = 12.sp)
                OutlinedSecureTextField(
                    state = currentPinState,
                    label = { Text("Current PIN") },
                    inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                        error = null
                        val raw = toString()
                        val filtered = filterPinInput(raw)
                        if (filtered != raw) replace(0, length, filtered)
                    },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                )
                error?.let { Text(it, color = Danger, fontSize = 11.sp) }
            }
        }
    )
}


@Composable
fun BackupPage(
    password: String,
    verification: BackupVerification?,
    verifyError: String?,
    lastBackupSummary: String,
    onPasswordChange: (String) -> Unit,
    onExport: () -> Unit,
    onRestore: () -> Unit,
    onVerify: () -> Unit,
    onUpgrade: () -> Unit
) {
    val passwordState = remember { TextFieldState(password) }
    LaunchedEffect(password) {
        if (passwordState.text.toString() != password) {
            passwordState.edit { replace(0, length, password) }
        }
    }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Text("Backup Wallet", fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Export or restore an encrypted wallet backup", color = DarkMuted, fontSize = 12.sp) }
        item {
            Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1722)), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1D2F3E))) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Backup password", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    OutlinedSecureTextField(
                        state = passwordState,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Use a strong backup password") },
                        inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                            val raw = toString()
                            val filtered = filterPasswordInput(raw)
                            if (filtered != raw) replace(0, length, filtered)
                            onPasswordChange(toString())
                        },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false, capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None),
                        shape = RoundedCornerShape(14.dp)
                    )
                    Text(
                        "Use at least $MIN_BACKUP_PASSWORD_LENGTH characters. Spaces and symbols are allowed. " +
                            "A long random passphrase is stronger. This password is separate from your wallet passkey. " +
                            "Keep it safe; it cannot be recovered.",
                        color = DarkMuted, fontSize = 10.sp
                    )
                    backupPasswordWarning(password)?.let { warning ->
                        Text(warning, color = Color(0xFFE9B455), fontSize = 10.sp)
                    }
                }
            }
        }
        item {
            Button(onClick = onExport, enabled = isValidBackupPassword(password), modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(15.dp)) {
                Icon(Icons.Default.FileDownload, null); Spacer(Modifier.width(8.dp)); Text("Export Encrypted Backup")
            }
        }
        item {
            OutlinedButton(onClick = onRestore, enabled = isValidBackupPassword(password), modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(15.dp)) {
                Icon(Icons.Default.Restore, null); Spacer(Modifier.width(8.dp)); Text("Restore from Backup")
            }
        }
        item {
            Text("Last successful backup \u00b7 $lastBackupSummary", color = DarkMuted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        item {
            OutlinedButton(onClick = onVerify, enabled = isValidBackupPassword(password), modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(15.dp)) {
                Icon(Icons.Default.FactCheck, null); Spacer(Modifier.width(8.dp)); Text("Test Backup")
            }
        }
        item {
            Text(
                "Test Backup decrypts the file you pick, unpacks it and (with the node running) asks Stohn Core to open it. Your live wallet is never touched.",
                color = DarkMuted,
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        verification?.let { v ->
            item {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0C2620)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Success)
                ) {
                    Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CheckCircle, null, tint = Success, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(7.dp))
                            Text("Backup verified", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Success)
                        }
                        Text("${v.walletBytes} byte wallet \u00b7 SHA-256 ${v.walletSha256.take(16)}\u2026", color = DarkMuted, fontSize = 11.sp)
                        Text(
                            when {
                                v.walletFormat == null -> "Container and checksum checked. Start the node for a Core wallet check."
                                v.walletEncrypted == true -> "Core opened it: ${v.walletFormat} wallet, passkey-protected."
                                else -> "Core opened it: ${v.walletFormat} wallet, no passkey set."
                            },
                            color = DarkMuted,
                            fontSize = 11.sp
                        )
                        if (v.labelCount > 0) {
                            Text("${v.labelCount} address-book label${if (v.labelCount == 1) "" else "s"} included", color = DarkMuted, fontSize = 11.sp)
                        }
                        if (v.receiveAddressCount > 0) {
                            Text("${v.receiveAddressCount} saved receive address${if (v.receiveAddressCount == 1) "" else "es"} included", color = DarkMuted, fontSize = 11.sp)
                        }
                        val manifestLine = v.summary
                        if (manifestLine != null) {
                            Text(manifestLine, color = DarkMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        } else {
                            Text("No wallet details recorded: this backup predates them.", color = DarkMuted, fontSize = 11.sp)
                        }
                        Text(
                            if (v.needsUpgrade) {
                                "Backup format v${v.containerVersion}: an older app wrote this file. It still restores, but a guess against it is cheaper than it should be."
                            } else {
                                "Backup format v${v.containerVersion} (current) · 64 MiB per guess."
                            },
                            color = if (v.needsUpgrade) Color(0xFFE9B455) else DarkMuted,
                            fontSize = 11.sp
                        )
                        v.notes.forEach { note ->
                            Text(note, color = Color(0xFFE9B455), fontSize = 11.sp)
                        }
                        if (v.needsUpgrade) {
                            OutlinedButton(
                                onClick = onUpgrade,
                                enabled = isValidBackupPassword(password),
                                modifier = Modifier.fillMaxWidth().height(46.dp),
                                shape = RoundedCornerShape(15.dp)
                            ) {
                                Icon(Icons.Default.FileDownload, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Save Upgraded Copy")
                            }
                            Text(
                                "Writes a new file under the same password with the current format. The file you picked is not changed.",
                                color = DarkMuted,
                                fontSize = 10.sp
                            )
                        }
                        Text("This backup is good. Restore it only after a real loss.", color = DarkMuted, fontSize = 10.sp)
                    }
                }
            }
        }
        verifyError?.let { message ->
            item {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2A1114)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Danger)
                ) {
                    Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.ErrorOutline, null, tint = Danger, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(7.dp))
                            Text("Backup failed verification", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Danger)
                        }
                        Text(message, color = DarkMuted, fontSize = 11.sp)
                        Text("Do not rely on this file. Create a new backup on a working device.", color = DarkMuted, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}


@Composable
fun SecurityDialog(node: NodeController, info: WalletRpc.WalletInfoSnapshot?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val encrypted = info?.encrypted == true
    val oldPassState = remember { TextFieldState() }
    val newPassState = remember { TextFieldState() }
    val confirmPassState = remember { TextFieldState() }
    var working by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, confirmButton = {
        Button(onClick = {
            val newPassValue = newPassState.text.toString()
            val confirmPassValue = confirmPassState.text.toString()
            val oldPassValue = oldPassState.text.toString()
            if (newPassValue.length < 8) { Toast.makeText(context, "Use at least 8 characters", Toast.LENGTH_SHORT).show(); return@Button }
            if (newPassValue != confirmPassValue) { Toast.makeText(context, "Passkeys do not match", Toast.LENGTH_SHORT).show(); return@Button }
            if (encrypted && newPassValue == oldPassValue) { Toast.makeText(context, "New passkey must be different from the current passkey", Toast.LENGTH_SHORT).show(); return@Button }
            scope.launch {
                working = true
                val oldChars = if (encrypted) oldPassValue.toCharArray() else null
                val newChars = newPassValue.toCharArray()
                try {
                    if (encrypted) node.changeWalletPassphrase(oldChars!!, newChars)
                    else node.setWalletPassphrase(newChars)
                    Toast.makeText(context, if (encrypted) "Passkey changed" else "Wallet encrypted", Toast.LENGTH_LONG).show()
                    onDismiss()
                } catch (t: Throwable) {
                    Toast.makeText(context, "Wallet security failed: ${t.message}", Toast.LENGTH_LONG).show()
                } finally {
                    oldChars?.fill('\u0000')
                    newChars.fill('\u0000')
                    oldPassState.edit { replace(0, length, "") }
                    newPassState.edit { replace(0, length, "") }
                    confirmPassState.edit { replace(0, length, "") }
                    working = false
                }
            }
        }, enabled = !working) { Text(if (working) "Working…" else if (encrypted) "Change passkey" else "Set passkey") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }, title = { Text(if (encrypted) "Change wallet passkey" else "Add wallet passkey", fontWeight = FontWeight.Black) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (encrypted) OutlinedSecureTextField(
                state = oldPassState,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Current passkey") },
                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                    val raw = toString()
                    val filtered = filterPasswordInput(raw)
                    if (filtered != raw) replace(0, length, filtered)
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None
                )
            )
            OutlinedSecureTextField(
                state = newPassState,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(if (encrypted) "New passkey" else "Passkey") },
                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                    val raw = toString()
                    val filtered = filterPasswordInput(raw)
                    if (filtered != raw) replace(0, length, filtered)
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None
                )
            )
            OutlinedSecureTextField(
                state = confirmPassState,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Confirm passkey") },
                inputTransformation = androidx.compose.foundation.text.input.InputTransformation {
                    val raw = toString()
                    val filtered = filterPasswordInput(raw)
                    if (filtered != raw) replace(0, length, filtered)
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None
                )
            )
            Text(
                "Letters, digits, spaces and symbols are allowed. The passkey is sent only to the local " +
                    "Stohn Core RPC and is cleared from the UI state after the operation.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
            )
        }
    })
}

suspend fun refresh(node: NodeController, apply: (Long, List<WalletRpc.WalletTransaction>, WalletRpc.WalletInfoSnapshot) -> Unit) {
    // A stopped node has no RPC to answer; keep the last known balance on screen instead of
    // throwing during composition. Other failures degrade the same way.
    val info = runCatching { node.walletInfo() }.getOrNull() ?: return
    val transactions = runCatching { node.transactions() }.getOrDefault(emptyList())
    apply(info.balanceSatoshis, transactions, info)
}
