package org.stohncoin.wallet.core

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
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
    internal const val PREFS = "stohn_payment_notifications"
    internal const val KEY_SEEN = "seen_txids"
    internal const val KEY_BASELINE_PREFIX = "baseline_"
    private const val MAX_SEEN = 1000

    data class Notice(val txid: String, val title: String, val body: String)

    internal data class Plan(
        val notices: List<Notice>,
        val seen: Set<String>,
        val baselineReady: Boolean
    )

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

    /** Announces a payment Core accepted, and marks its transaction as already seen. */
    fun notifySent(context: Context, txid: String, amountSatoshis: Long, address: String) {
        val appContext = context.applicationContext
        val notice = Notice(
            txid = txid,
            title = "✅ Sent: ${Amounts.format(amountSatoshis)} STOHN",
            body = "To ${shortAddress(address)}"
        )
        markSeen(appContext, txid)
        post(appContext, notice)
    }

    /**
     * Compares the wallet's latest transactions with the stored seen set and posts a notification
     * for each new received or sent payment. [scopeKey] names the network and wallet, so each
     * wallet gets its own first-scan baseline.
     */
    fun observe(context: Context, transactions: List<WalletRpc.WalletTransaction>, scopeKey: String) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getStringSet(KEY_SEEN, emptySet())?.toSet() ?: emptySet()
        val baselineKey = KEY_BASELINE_PREFIX + scopeKey
        val baselineReady = prefs.getBoolean(baselineKey, false)
        val plan = plan(transactions, seen, baselineReady)
        prefs.edit(commit = true) {
            putStringSet(KEY_SEEN, plan.seen)
            if (plan.baselineReady) putBoolean(baselineKey, true)
        }
        plan.notices.forEach { post(appContext, it) }
    }

    internal fun plan(
        transactions: List<WalletRpc.WalletTransaction>,
        seen: Set<String>,
        baselineReady: Boolean
    ): Plan {
        val nextSeen = LinkedHashSet(seen)
        if (!baselineReady) {
            transactions.forEach { tx -> if (tx.txid.isNotBlank()) nextSeen += tx.txid }
            return Plan(emptyList(), trim(nextSeen), true)
        }
        val notices = mutableListOf<Notice>()
        transactions
            .filter { it.txid.isNotBlank() && it.txid !in seen }
            .sortedBy { it.time }
            .forEach { tx ->
                noticeFor(tx)?.let(notices::add)
                nextSeen += tx.txid
            }
        return Plan(notices, trim(nextSeen), true)
    }

    internal fun noticeFor(tx: WalletRpc.WalletTransaction): Notice? {
        if (tx.txid.isBlank()) return null
        return when (tx.category.lowercase()) {
            "receive" -> Notice(
                txid = tx.txid,
                title = "💰 Received: ${Amounts.format(abs(tx.amountSatoshis))} STOHN",
                body = "From ${shortAddress(tx.address)}"
            )
            "send" -> Notice(
                txid = tx.txid,
                title = "✅ Sent: ${Amounts.format(abs(tx.amountSatoshis))} STOHN",
                body = "To ${shortAddress(tx.address)}"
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

    private fun markSeen(context: Context, txid: String) {
        if (txid.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = LinkedHashSet(prefs.getStringSet(KEY_SEEN, emptySet()) ?: emptySet())
        seen += txid
        prefs.edit(commit = true) { putStringSet(KEY_SEEN, trim(seen)) }
    }

    private fun trim(seen: LinkedHashSet<String>): Set<String> =
        if (seen.size <= MAX_SEEN) seen else LinkedHashSet(seen.toList().takeLast(MAX_SEEN))

    private fun post(context: Context, notice: Notice) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            0,
            intent,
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
                ?.notify(notificationId(notice.txid), notification)
        }
    }

    private fun notificationId(txid: String): Int {
        val hash = txid.hashCode() and 0x7fffffff
        // Keep clear of the foreground service notification id.
        return if (hash == 42) 43 else hash
    }
}
