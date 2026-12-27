package org.stohncoin.wallet.core

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import org.stohncoin.wallet.wallet.StorageFailureException
import org.stohncoin.wallet.MainActivity
import org.stohncoin.wallet.R
import org.stohncoin.wallet.wallet.Amounts
import org.stohncoin.wallet.wallet.WalletRpc
import kotlin.math.abs

/**
 * Local notifications for wallet payments.
 *
 * A sent payment is announced when Core accepts the broadcast. Incoming payments are found by
 * watching the wallet's transaction list while the node runs. The first scan of a wallet only
 * records what is already there, so an app update or a restored wallet never replays old history
 * as new notifications.
 */
object PaymentNotifier {
    const val CHANNEL_ID = "stohn_payments"
    const val EXTRA_OPEN_TXID = "org.stohncoin.wallet.OPEN_TXID"
    const val EXTRA_OPEN_SCOPE = "org.stohncoin.wallet.OPEN_SCOPE"
    internal const val PREFS = "stohn_payment_notifications"
    internal const val KEY_ENABLED = "enabled"
    internal const val KEY_SEEN = "seen_txids"
    internal const val KEY_CONFIRMED = "confirmed_txids"
    internal const val KEY_BASELINE_PREFIX = "baseline_"
    internal const val KEY_CONFIRMED_BASELINE_PREFIX = "confirmed_baseline_"
    internal const val KEY_PRIVACY = "privacy_hide_details"
    private const val MAX_SEEN = 1000
    private val LOCK = Any()

    internal fun seenKey(scopeKey: String): String =
        if (scopeKey.isBlank()) KEY_SEEN else "${KEY_SEEN}_$scopeKey"

    internal fun confirmedKey(scopeKey: String): String =
        if (scopeKey.isBlank()) KEY_CONFIRMED else "${KEY_CONFIRMED}_$scopeKey"

    data class Notice(
        val txid: String,
        val title: String,
        val body: String,
        val idSuffix: String = ""
    )

    internal data class Plan(
        val notices: List<Notice>,
        val seen: Set<String>,
        val baselineReady: Boolean,
        val confirmed: Set<String> = emptySet(),
        val confirmedBaselineReady: Boolean = true
    )

    /** True unless the user turned payment notifications off in Settings. */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    /** Saves the Settings switch and prepares the channel when notifications are turned on. */
    fun setEnabled(context: Context, enabled: Boolean) {
        val ac = context.applicationContext
        setEnabled(ac.getSharedPreferences(PREFS, Context.MODE_PRIVATE), enabled)
        if (enabled) ensureChannel(ac)
    }

    internal fun setEnabled(store: SharedPreferences, enabled: Boolean) {
        if (!store.edit().putBoolean(KEY_ENABLED, enabled).commit()) throw PaymentStateWriteException()
    }

    /** True by default so notification text does not reveal amounts or addresses. */
    fun isPrivacyEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PRIVACY, true)

    /** Saves the privacy switch. */
    fun setPrivacyEnabled(context: Context, enabled: Boolean) {
        setPrivacyEnabled(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), enabled)
    }

    internal fun setPrivacyEnabled(store: SharedPreferences, enabled: Boolean) {
        if (!store.edit().putBoolean(KEY_PRIVACY, enabled).commit()) throw PaymentStateWriteException()
    }

    /** True when Android allows this app to show payment notifications and the channel is not blocked. */
    fun notificationsAvailable(context: Context): Boolean {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) return false
        val channel = appContext.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Creates the high-importance channel used by payment notifications. */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Payment updates", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Sent and received Stohn payments"
                enableVibration(true)
            }
        )
    }

    /** Announces a payment Core accepted, and marks its transaction as already seen for its wallet. */
    fun notifySent(
        context: Context,
        txid: String,
        amountSatoshis: Long,
        address: String,
        scopeKey: String = ""
    ) {
        val appContext = context.applicationContext
        val hide = isPrivacyEnabled(appContext)
        val notice = Notice(
            txid = txid,
            title = if (hide) "✅ Sent payment" else "✅ Sent: ${Amounts.format(amountSatoshis)} STOHN",
            body = if (hide) "To a recipient" else "To ${shortAddress(address)}"
        )
        markSeen(appContext, txid, scopeKey)
        post(appContext, notice, scopeKey)
    }

    /**
     * Compares the wallet's latest transactions with the stored seen set and posts a notification
     * for each new received or sent payment. [scopeKey] names the network and wallet, so each
     * wallet keeps its own seen set, confirmed set and first-scan baseline.
     */
    fun observe(context: Context, transactions: List<WalletRpc.WalletTransaction>, scopeKey: String) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val baselineKey = KEY_BASELINE_PREFIX + scopeKey
        val confirmedBaselineKey = KEY_CONFIRMED_BASELINE_PREFIX + scopeKey
        val hideDetails = isPrivacyEnabled(appContext)
        val legacyOwner = legacyOwnerScope(appContext)
        val notices = synchronized(LOCK) {
            val (seen, confirmed) = readScopeSets(prefs, scopeKey, legacyOwner)
            val baselineReady = prefs.getBoolean(baselineKey, false)
            val confirmedBaselineReady = prefs.getBoolean(confirmedBaselineKey, false)
            val plan = plan(transactions, seen, baselineReady, confirmed, confirmedBaselineReady, hideDetails)
            val editor = prefs.edit()
            editor.putStringSet(seenKey(scopeKey), plan.seen)
            editor.putStringSet(confirmedKey(scopeKey), plan.confirmed)
            if (plan.baselineReady) editor.putBoolean(baselineKey, true)
            if (plan.confirmedBaselineReady) editor.putBoolean(confirmedBaselineKey, true)
            // A failed commit during sync must be reported, not silently repeated every poll: the
            // same payments would be announced again and the saved baseline would never advance.
            if (!editor.commit()) throw PaymentStateWriteException()
            plan.notices
        }
        notices.forEach { post(appContext, it, scopeKey) }
    }

    /**
     * Reads one wallet's seen and confirmed sets. The old shared sets belong to the fixed
     * legacy owner, so an upgrade keeps its history without sharing it again. A non-owner
     * wallet leaves the old sets untouched, and a failed commit leaves them for the owner to retry.
     */
    internal fun readScopeSets(
        prefs: SharedPreferences,
        scopeKey: String,
        legacyOwner: String = scopeKey
    ): Pair<Set<String>, Set<String>> {
        if (scopeKey.isBlank()) {
            return Pair(
                prefs.getStringSet(KEY_SEEN, emptySet())?.toSet() ?: emptySet(),
                prefs.getStringSet(KEY_CONFIRMED, emptySet())?.toSet() ?: emptySet()
            )
        }
        val scopedSeen = seenKey(scopeKey)
        val scopedConfirmed = confirmedKey(scopeKey)
        val hasScoped = prefs.contains(scopedSeen) || prefs.contains(scopedConfirmed)
        if (!hasScoped && scopeKey == legacyOwner) {
            val legacySeen = prefs.getStringSet(KEY_SEEN, null)?.toSet()
            val legacyConfirmed = prefs.getStringSet(KEY_CONFIRMED, null)?.toSet()
            if (legacySeen != null || legacyConfirmed != null) {
                val migrated = synchronized(LOCK) {
                    val seen = prefs.getStringSet(KEY_SEEN, null)?.toSet()
                    val confirmed = prefs.getStringSet(KEY_CONFIRMED, null)?.toSet()
                    if (seen == null && confirmed == null) return@synchronized false
                    // Move the old shared sets into the owner wallet and remove them in the same
                    // commit, so a later wallet sync cannot read or clear the owner's history.
                    // A failed commit leaves the old sets in place and reports no migration.
                    prefs.edit()
                        .putStringSet(scopedSeen, seen ?: emptySet())
                        .putStringSet(scopedConfirmed, confirmed ?: emptySet())
                        .remove(KEY_SEEN)
                        .remove(KEY_CONFIRMED)
                        .commit()
                }
                if (migrated) {
                    return Pair(
                        prefs.getStringSet(scopedSeen, null)?.toSet() ?: legacySeen ?: emptySet(),
                        prefs.getStringSet(scopedConfirmed, null)?.toSet() ?: legacyConfirmed ?: emptySet()
                    )
                }
            }
        }
        return Pair(
            prefs.getStringSet(scopedSeen, emptySet())?.toSet() ?: emptySet(),
            prefs.getStringSet(scopedConfirmed, emptySet())?.toSet() ?: emptySet()
        )
    }

    internal fun plan(
        transactions: List<WalletRpc.WalletTransaction>,
        seen: Set<String>,
        baselineReady: Boolean,
        confirmed: Set<String> = emptySet(),
        confirmedBaselineReady: Boolean = true,
        hideDetails: Boolean = false
    ): Plan {
        val nextSeen = LinkedHashSet(seen)
        val nextConfirmed = LinkedHashSet(confirmed)
        // A replaced or abandoned transaction never confirms. It must not be announced as a sent
        // or received payment, and an RBF replacement must not add a second "sent" notice.
        val live = transactions.filter { it.txid.isNotBlank() && !it.conflictedOrAbandoned }
        if (!baselineReady) {
            live.forEach { tx ->
                nextSeen += tx.txid
                if (tx.confirmations >= 1) nextConfirmed += tx.txid
            }
            return Plan(emptyList(), trim(nextSeen), true, trim(nextConfirmed), true)
        }
        val notices = mutableListOf<Notice>()
        live
            .sortedBy { it.time }
            .forEach { tx ->
                val isNew = tx.txid !in seen
                if (isNew) {
                    // A new payment already confirmed gets its initial notice; it must not also
                    // produce a separate confirmation notice in the same scan.
                    noticeFor(tx, hideDetails)?.let(notices::add)
                    nextSeen += tx.txid
                    if (tx.confirmations >= 1) nextConfirmed += tx.txid
                } else if (tx.confirmations >= 1 && tx.txid !in nextConfirmed) {
                    // Existing installs have confirmed history from before this feature. Seed it
                    // silently on the first scan instead of notifying about old payments.
                    if (confirmedBaselineReady) {
                        confirmedNoticeFor(tx, hideDetails)?.let(notices::add)
                    }
                    nextConfirmed += tx.txid
                }
            }
        return Plan(notices, trim(nextSeen), true, trim(nextConfirmed), true)
    }

    internal fun noticeFor(tx: WalletRpc.WalletTransaction, hideDetails: Boolean = false): Notice? {
        if (tx.txid.isBlank() || tx.conflictedOrAbandoned) return null
        val hide = hideDetails
        return when (tx.category.lowercase()) {
            "receive" -> Notice(
                txid = tx.txid,
                title = if (hide) "💰 Payment received" else "💰 Received: ${Amounts.format(abs(tx.amountSatoshis))} STOHN",
                body = if (hide) "From a sender" else "From ${shortAddress(tx.address)}"
            )
            "send" -> Notice(
                txid = tx.txid,
                title = if (hide) "✅ Payment sent" else "✅ Sent: ${Amounts.format(abs(tx.amountSatoshis))} STOHN",
                body = if (hide) "To a recipient" else "To ${shortAddress(tx.address)}"
            )
            else -> null
        }
    }

    internal fun confirmedNoticeFor(tx: WalletRpc.WalletTransaction, hideDetails: Boolean = false): Notice? {
        if (tx.txid.isBlank() || tx.confirmations < 1 || tx.conflictedOrAbandoned) return null
        val count = tx.confirmations
        val label = if (count == 1) "1 confirmation" else "$count confirmations"
        val hide = hideDetails
        return when (tx.category.lowercase()) {
            "receive" -> Notice(
                txid = tx.txid,
                title = if (hide) "✅ Payment confirmed" else "✅ Confirmed: ${Amounts.format(abs(tx.amountSatoshis))} STOHN received",
                body = if (hide) "Received · $label" else "From ${shortAddress(tx.address)} · $label",
                idSuffix = ":confirmed"
            )
            "send" -> Notice(
                txid = tx.txid,
                title = if (hide) "✅ Payment confirmed" else "✅ Confirmed: ${Amounts.format(abs(tx.amountSatoshis))} STOHN sent",
                body = if (hide) "Sent · $label" else "To ${shortAddress(tx.address)} · $label",
                idSuffix = ":confirmed"
            )
            else -> null
        }
    }

    internal fun shortAddress(address: String): String {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return "unknown address"
        if (trimmed.length <= 12) return trimmed
        return trimmed.take(6) + "…" + trimmed.takeLast(4)
    }

    private fun markSeen(context: Context, txid: String, scopeKey: String) {
        if (txid.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seenKey = seenKey(scopeKey)
        synchronized(LOCK) {
            val current = if (scopeKey.isBlank()) {
                prefs.getStringSet(seenKey, emptySet())?.toSet() ?: emptySet()
            } else {
                readScopeSets(prefs, scopeKey, legacyOwnerScope(context)).first
            }
            val seen = LinkedHashSet(current)
            seen += txid
            if (!prefs.edit().putStringSet(seenKey, trim(seen)).commit()) throw PaymentStateWriteException()
        }
    }

    private fun trim(seen: LinkedHashSet<String>): Set<String> =
        if (seen.size <= MAX_SEEN) seen else LinkedHashSet(seen.toList().takeLast(MAX_SEEN))

    private fun post(context: Context, notice: Notice, scopeKey: String) {
        if (!isEnabled(context)) return
        if (!notificationsAvailable(context)) return
        ensureChannel(context)
        val notificationId = notificationId("$scopeKey:${notice.txid}${notice.idSuffix}")
        val pending = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent(context, notice.txid, scopeKey),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_stohn)
            .setContentTitle(notice.title)
            .setContentText(notice.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.notify(notificationId, notification)
        }
    }

    /** The activity intent a notification tap uses to open that transaction's details. */
    internal fun openIntent(context: Context, txid: String, scopeKey: String? = null): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (txid.isNotBlank()) putExtra(EXTRA_OPEN_TXID, txid)
            if (!scopeKey.isNullOrBlank()) putExtra(EXTRA_OPEN_SCOPE, scopeKey)
        }

    private fun legacyOwnerScope(context: Context): String =
        NodeController.legacyOwnerScope(
            context.getSharedPreferences(NodeController.WALLET_PREFS, Context.MODE_PRIVATE)
        )

    private fun notificationId(txid: String): Int {
        val hash = txid.hashCode() and 0x7fffffff
        // Keep clear of the foreground service notification id.
        return if (hash == 42) 43 else hash
    }
}

/** Payment-notification state could not be saved to disk; treat it like a storage failure. */
class PaymentStateWriteException : StorageFailureException(
    "Could not save payment notification state; storage may be full. Try again"
)
