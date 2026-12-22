package org.stohncoin.wallet.core

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import org.stohncoin.wallet.wallet.WalletRpc
import kotlin.math.abs

/**
 * A payment the app asked Core to broadcast but whose outcome Core never confirmed.
 *
 * The record exists because a lost reply is not a failure: Core may have accepted the payment and
 * put it on the network. Until the wallet reports a matching transaction the payment stays visible
 * as pending, and nothing here is ever retried automatically.
 */
data class PendingSend(
    val recipient: String,
    val recipientSatoshis: Long,
    val feeSatoshis: Long,
    val createdAtMillis: Long,
    // Monotonic time since boot when the record was written. Kept for older builds and future
    // policy changes; records do not expire by time alone. Missing on records written by older
    // builds.
    val createdAtElapsedRealtime: Long = 0L,
    // The txid of the transaction this record is about. Written before the broadcast, so a lost
    // reply can be matched against the exact transaction instead of a lookalike payment. Empty on
    // records written by older builds, which are matched by address, amount and time instead.
    val txid: String = ""
) {
    fun encode(): String = JSONObject()
        .put("recipient", recipient)
        .put("recipientSatoshis", recipientSatoshis)
        .put("feeSatoshis", feeSatoshis)
        .put("createdAtMillis", createdAtMillis)
        .put("createdAtElapsedRealtime", createdAtElapsedRealtime)
        .put("txid", txid)
        .toString()

    companion object {
        fun decode(raw: String): PendingSend? {
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            return decode(json)
        }

        /** Strict decode: every required field must exist with the right type and range. */
        internal fun decode(json: JSONObject): PendingSend? {
            val recipient = json.opt("recipient") as? String ?: return null
            if (recipient.isBlank()) return null
            val recipientSatoshis = strictLong(json, "recipientSatoshis") ?: return null
            val feeSatoshis = strictLong(json, "feeSatoshis") ?: return null
            val createdAtMillis = strictLong(json, "createdAtMillis") ?: return null
            val elapsed = if (json.has("createdAtElapsedRealtime")) {
                strictLong(json, "createdAtElapsedRealtime") ?: return null
            } else {
                0L
            }
            val txid = if (json.has("txid")) {
                (json.opt("txid") as? String ?: return null).trim()
            } else {
                ""
            }
            if (recipientSatoshis < 0L || feeSatoshis < 0L || createdAtMillis < 0L || elapsed < 0L) return null
            return PendingSend(
                recipient = recipient,
                recipientSatoshis = recipientSatoshis,
                feeSatoshis = feeSatoshis,
                createdAtMillis = createdAtMillis,
                createdAtElapsedRealtime = elapsed,
                txid = txid
            )
        }

        private fun strictLong(json: JSONObject, key: String): Long? {
            val value = json.opt(key) ?: return null
            if (value == JSONObject.NULL || value !is Number) return null
            val asDouble = value.toDouble()
            if (!asDouble.isFinite()) return null
            val asLong = value.toLong()
            if (asLong.toDouble() != asDouble) return null
            return asLong
        }
    }
}

/**
 * Persists [PendingSend] records as one preference value: a write either replaces the whole list or
 * leaves the last good one, and a record cannot be lost by a half-written neighbour.
 */
class PendingSendStore(
    private val prefs: SharedPreferences,
    // One clock for the whole store, so the expiry window is measured the same way no matter
    // who asks: the screen and the controller both end up here.
    @Suppress("UnusedPrivateProperty")
    private val clock: () -> Long = System::currentTimeMillis,
    // Monotonic clock the user cannot move. Used when the record carries one.
    @Suppress("UnusedPrivateProperty")
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime
) {
    fun all(): List<PendingSend> = decode(prefs.getString(KEY, null)) ?: emptyList()

    /**
     * True when any part of the stored list is unreadable or invalid.
     *
     * A list that parses but holds one malformed entry is corrupt: that entry may describe a
     * payment with an unknown outcome. The original text is left untouched, and the send gate
     * refuses every send until the record is safely cleared.
     */
    fun isCorrupt(): Boolean {
        val raw = prefs.getString(KEY, null) ?: return false
        if (raw.isBlank()) return false
        return decode(raw) == null
    }

    /**
     * Clears a list that cannot be read, after the user has checked Transactions and confirmed.
     *
     * A damaged list cannot be reconciled: no record in it can be decoded, so none can be matched
     * against the wallet or named to the user. Reading it as empty silently would drop the only
     * evidence that a payment may exist, so it takes a deliberate clear instead. The raw text is
     * kept under its own key rather than deleted: a future build, or a person reading the file,
     * can still see what was damaged, and nothing in the send gate reads that key.
     */
    fun discardCorrupt() {
        val raw = prefs.getString(KEY, null)
        prefs.edit(commit = true) {
            if (raw != null) putString(DAMAGED_KEY, raw)
            putString(KEY, "[]")
        }
    }

    fun record(intent: PendingSend) {
        // Never overwrite a damaged list: its raw text may hold the only evidence of a payment.
        if (isCorrupt()) throw PendingSendStateCorruptException()
        write(all() + intent)
    }

    /** Drops one settled intent: the first exact match, so identical twins are not all forgotten. */
    fun remove(intent: PendingSend) {
        val all = all()
        val index = all.indexOf(intent)
        if (index >= 0) keep(all.filterIndexed { i, _ -> i != index })
    }

    fun keep(intents: List<PendingSend>) = write(intents)

    /** Explicit reset for tests and recovery; a damaged list is preserved under [DAMAGED_KEY]. */
    fun clear() {
        val raw = prefs.getString(KEY, null)
        prefs.edit(commit = true) {
            if (raw != null && decode(raw) == null) putString(DAMAGED_KEY, raw)
            putString(KEY, "[]")
        }
    }

    /**
     * Records retired by older builds, kept apart from [all].
     *
     * They are kept apart from [all] so they no longer stop a send, while the send screen can
     * still name them until the user dismisses the warning. Dropping them outright would forget
     * a payment that may still reach the network.
     */
    fun retired(): List<PendingSend> = decode(prefs.getString(RETIRED_KEY, null)) ?: emptyList()

    /**
     * The records that still block sending.
     *
     * Every caller that needs the live list reads it through here, so the send screen and the
     * send gate always apply the same rule: no time-based expiry.
     */
    fun live(): List<PendingSend> {
        // An unresolved payment stays blocking until Core reports its exact transaction or the
        // user resolves it by hand. Time alone never proves that a payment failed, so there is no
        // time-based expiry.
        return all()
    }

    /** Moves records into the retired list, newest last and never twice. */
    fun retire(intents: List<PendingSend>) {
        if (intents.isEmpty()) return
        val kept = (retired() + intents).distinct()
        prefs.edit(commit = true) { putString(RETIRED_KEY, encode(kept)) }
    }

    /** Forgets the retired records: the user has read the warning and chosen to move on. */
    fun dismissRetired() = prefs.edit(commit = true) { putString(RETIRED_KEY, "[]") }

    private fun write(intents: List<PendingSend>) {
        if (isCorrupt()) throw PendingSendStateCorruptException()
        // A pending record is the only proof that money may have moved, so it must reach disk
        // before anything else happens. apply() is asynchronous and could lose it on a crash.
        prefs.edit(commit = true) { putString(KEY, encode(intents)) }
    }

    private fun encode(intents: List<PendingSend>): String {
        val array = JSONArray()
        intents.forEach { array.put(JSONObject(it.encode())) }
        return array.toString()
    }

    companion object {
        /** On-disk key: renaming it would forget every pending payment, so a test pins it. */
        const val KEY = "pending_send_intents"

        /** On-disk key for records whose window ran out and that the user has not dismissed. */
        const val RETIRED_KEY = "retired_send_intents"

        /**
         * On-disk key for a list the user cleared because it could not be read. Kept for the
         * record, never read back as pending payments.
         */
        const val DAMAGED_KEY = "damaged_send_intents"

        /** Returns null when the array or any single entry in it is invalid. */
        private fun decode(raw: String?): List<PendingSend>? {
            if (raw.isNullOrBlank()) return emptyList()
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return null
            val decoded = ArrayList<PendingSend>(array.length())
            for (i in 0 until array.length()) {
                val item = array.opt(i) as? JSONObject ?: return null
                val intent = PendingSend.decode(item) ?: return null
                decoded += intent
            }
            return decoded
        }
    }
}

/**
 * Decides which pending payments the wallet has now reported.
 *
 * A payment is resolved when the wallet lists a `send` entry with the exact txid the record names.
 * A record written by an older build has no txid and falls back to the same address and amount, but
 * never to a transaction from before the record. A received transaction, a different amount, or a
 * lookalike payment leaves it pending: the point of the record is to stop hiding a payment, not to
 * guess one away.
 */
/**
 * A send the controller refused because an earlier payment's outcome is still unknown.
 *
 * Nothing was broadcast for this payment. The earlier one may exist, so the screen shows its
 * pending record and keeps the form blocked instead of reporting a plain failure.
 */
class PendingSendUnresolvedException(val pending: List<PendingSend>) : IllegalStateException(
    "An earlier payment's outcome is unknown; check Transactions before sending again"
)

/**
 * A send the controller refused because the pending-payment record is damaged.
 *
 * An unreadable record may describe a payment whose outcome is unknown. Reading it as empty would
 * let a second payment out, so the gate stops every send until the damage is dealt with.
 */
class PendingSendStateCorruptException : IllegalStateException(
    "The record of earlier payments is damaged, so a payment's outcome may be unknown; " +
        "check Transactions before sending again"
)

object PendingSendReconciler {
    /**
     * The rounding a legacy match allows: Core reports a time in whole seconds, so a transaction
     * from the same second as the record can look up to a second older than it.
     */
    const val CLOCK_ROUNDING_MILLIS = 1_000L

    fun resolve(
        intents: List<PendingSend>,
        transactions: List<WalletRpc.WalletTransaction>
    ): List<PendingSend> {
        val unmatched = transactions
            .filter { it.category == "send" && it.txid.isNotBlank() }
            .toMutableList()
        return intents.filter { intent ->
            val index = unmatched.indexOfFirst { tx -> matches(intent, tx) }
            if (index < 0) return@filter true
            unmatched.removeAt(index)
            false
        }
    }

    /**
     * True when [tx] is the transaction [intent] is about.
     *
     * A record that names its txid is matched on that identity alone, so a lookalike payment to the
     * same address for the same amount cannot settle it. A record written by an older build has no
     * txid and falls back to address and amount, but never to a transaction that predates the
     * record: such an older payment may already have existed when the user pressed send.
     */
    internal fun matches(intent: PendingSend, tx: WalletRpc.WalletTransaction): Boolean {
        if (intent.txid.isNotBlank()) return tx.txid == intent.txid
        return tx.address == intent.recipient &&
            abs(tx.amountSatoshis) == intent.recipientSatoshis &&
            (tx.time <= 0L || tx.time * 1_000L >= intent.createdAtMillis - CLOCK_ROUNDING_MILLIS)
    }
}
