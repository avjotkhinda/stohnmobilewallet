package org.stohncoin.wallet.core

import android.content.SharedPreferences
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import org.stohncoin.wallet.wallet.StorageFailureException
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
    // Monotonic time since boot when the record was written, persisted for compatibility and
    // diagnostics. Records do not expire by time alone: only the wallet reporting the exact
    // transaction, Core marking it conflicted or abandoned, or a user-confirmed resolve clears
    // one. Missing on records written by older builds.
    val createdAtElapsedRealtime: Long = 0L,
    // The txid of the transaction this record is about. Written before the broadcast, so a lost
    // reply can be matched against the exact transaction instead of a lookalike payment. Empty on
    // records written by older builds, which are matched by address, amount and time instead.
    val txid: String = "",
    // Set for a fee-bump replacement: the original txid the replacement spends the same inputs
    // for. Written before the broadcast with [txid], so a lost reply can be reconciled against
    // either side of the RBF relationship after a restart or a reorg.
    val replacesTxid: String = ""
) {
    fun encode(): String = JSONObject()
        .put("recipient", recipient)
        .put("recipientSatoshis", recipientSatoshis)
        .put("feeSatoshis", feeSatoshis)
        .put("createdAtMillis", createdAtMillis)
        .put("createdAtElapsedRealtime", createdAtElapsedRealtime)
        .put("txid", txid)
        .put("replacesTxid", replacesTxid)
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
            val replacesTxid = if (json.has("replacesTxid")) {
                (json.opt("replacesTxid") as? String ?: return null).trim()
            } else {
                ""
            }
            if (recipientSatoshis < 0L || feeSatoshis < 0L || createdAtMillis < 0L || elapsed < 0L) return null
            if (replacesTxid.isNotBlank() && txid.isBlank()) return null
            return PendingSend(
                recipient = recipient,
                recipientSatoshis = recipientSatoshis,
                feeSatoshis = feeSatoshis,
                createdAtMillis = createdAtMillis,
                createdAtElapsedRealtime = elapsed,
                txid = txid,
                replacesTxid = replacesTxid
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
    // Clocks are kept as constructor seams for tests and older callers. Nothing in the store
    // expires a record by time: unresolved payments stay blocking until the wallet answers.
    @Suppress("UnusedPrivateProperty")
    private val clock: () -> Long = System::currentTimeMillis,
    // Monotonic clock the user cannot move. Used when the record carries one.
    @Suppress("UnusedPrivateProperty")
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
    // Preference key for this store. The default is the older, unsuffixed key, so existing
    // callers and records keep working. The controller passes a key per network and wallet.
    private val key: () -> String = { KEY }
) {
    private fun currentKey(): String = key().trim().ifEmpty { KEY }

    private fun isDefaultKey(scoped: String): Boolean = scoped == KEY

    /**
     * True when the older, unsuffixed record belongs to this scope.
     *
     * Older builds stored every pending payment under one key. The first wallet that reads it
     * claims it, so the record stays with the wallet it was written for and never appears in
     * another wallet after a switch.
     */
    private fun ownsLegacy(scoped: String): Boolean {
        if (isDefaultKey(scoped)) return true
        val owner = prefs.getString(OWNER_KEY, null)
        if (owner != null) return owner == scoped
        if (!prefs.contains(KEY)) return false
        // Claim the key for this scope. A failed commit must not read as ownership: if it did,
        // every scoped wallet could claim the same legacy record, or the payment could silently
        // stop blocking sends. Fail closed with the same storage error as any other write.
        if (!prefs.edit().putString(OWNER_KEY, scoped).commit()) throw PendingSendWriteException()
        return true
    }

    private data class RawRecord(val raw: String?, val legacy: Boolean)

    /** The record for this scope: its own key, or the unsuffixed key when this scope owns it. */
    private fun rawRecord(): RawRecord {
        val scoped = currentKey()
        if (isDefaultKey(scoped)) return RawRecord(prefs.getString(KEY, null), legacy = true)
        val scopedRaw = prefs.getString(scoped, null)
        val legacyRaw = if (ownsLegacy(scoped)) prefs.getString(KEY, null) else null
        val scopedEmpty = scopedRaw.isNullOrBlank() || decode(scopedRaw)?.isEmpty() == true
        return if (scopedEmpty && !legacyRaw.isNullOrBlank()) {
            RawRecord(legacyRaw, legacy = true)
        } else {
            RawRecord(scopedRaw, legacy = false)
        }
    }

    private fun retiredKey(scoped: String): String =
        if (isDefaultKey(scoped)) RETIRED_KEY else "${scoped}_retired"

    private fun damagedKey(scoped: String): String =
        if (isDefaultKey(scoped)) DAMAGED_KEY else "${scoped}_damaged"

    private fun retiredRawRecord(): RawRecord {
        val scoped = currentKey()
        if (isDefaultKey(scoped)) return RawRecord(prefs.getString(RETIRED_KEY, null), legacy = true)
        val scopedRaw = prefs.getString(retiredKey(scoped), null)
        val legacyRaw = if (ownsLegacy(scoped)) prefs.getString(RETIRED_KEY, null) else null
        val scopedEmpty = scopedRaw.isNullOrBlank() || decode(scopedRaw)?.isEmpty() == true
        return if (scopedEmpty && !legacyRaw.isNullOrBlank()) {
            RawRecord(legacyRaw, legacy = true)
        } else {
            RawRecord(scopedRaw, legacy = false)
        }
    }

    fun all(): List<PendingSend> = decode(rawRecord().raw) ?: emptyList()

    /**
     * True when any part of the stored list is unreadable or invalid.
     *
     * A list that parses but holds one malformed entry is corrupt: that entry may describe a
     * payment with an unknown outcome. The original text is left untouched, and the send gate
     * refuses every send until the record is safely cleared.
     */
    fun isCorrupt(): Boolean {
        val raw = rawRecord().raw ?: return false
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
    fun discardCorrupt(): Boolean {
        val scoped = currentKey()
        val source = rawRecord()
        val editor = prefs.edit()
        if (source.raw != null) {
            editor.putString(if (source.legacy) DAMAGED_KEY else damagedKey(scoped), source.raw)
        }
        editor.putString(scoped, "[]")
        if (!isDefaultKey(scoped) && ownsLegacy(scoped)) editor.remove(KEY)
        // The caller only reports recovery when the clear really reached disk. A failed commit
        // leaves the damaged record in place and the send gate closed.
        return editor.commit()
    }

    fun record(intent: PendingSend) {
        // Never overwrite a damaged list: its raw text may hold the only evidence of a payment.
        if (isCorrupt()) throw PendingSendStateCorruptException()
        write(all() + intent)
    }

    /**
     * Records a fee-bump replacement before its broadcast. The record replaces any pending record
     * for the original transaction in the same atomic write, so one payment never shows twice and
     * a failed write leaves the earlier record intact.
     */
    fun recordReplacement(intent: PendingSend) {
        require(intent.replacesTxid.isNotBlank()) { "A replacement record must name the original transaction" }
        require(intent.txid.isNotBlank()) { "A replacement record must name its own transaction" }
        // Never overwrite a damaged list: its raw text may hold the only evidence of a payment.
        if (isCorrupt()) throw PendingSendStateCorruptException()
        val kept = all().filterNot { it.txid == intent.replacesTxid }
        write(kept + intent)
    }

    /** Drops one settled intent: the first exact match, so identical twins are not all forgotten. */
    fun remove(intent: PendingSend) {
        val all = all()
        val index = all.indexOf(intent)
        if (index >= 0) keep(all.filterIndexed { i, _ -> i != index })
    }

    fun keep(intents: List<PendingSend>) = write(intents)

    /** Explicit reset for tests and recovery; a damaged list is preserved under the damaged key. */
    fun clear() {
        val scoped = currentKey()
        val source = rawRecord()
        val editor = prefs.edit()
        if (source.raw != null && decode(source.raw) == null) {
            editor.putString(if (source.legacy) DAMAGED_KEY else damagedKey(scoped), source.raw)
        }
        editor.putString(scoped, "[]")
        if (!isDefaultKey(scoped) && ownsLegacy(scoped)) editor.remove(KEY)
        if (!editor.commit()) throw PendingSendWriteException()
    }

    /**
     * Records retired by older builds, kept apart from [all].
     *
     * They are kept apart from [all] so they no longer stop a send, while the send screen can
     * still name them until the user dismisses the warning. Dropping them outright would forget
     * a payment that may still reach the network.
     */
    fun retired(): List<PendingSend> = decode(retiredRawRecord().raw) ?: emptyList()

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
        val scoped = currentKey()
        val kept = (retired() + intents).distinct()
        val editor = prefs.edit().putString(retiredKey(scoped), encode(kept))
        if (!isDefaultKey(scoped) && ownsLegacy(scoped)) editor.remove(RETIRED_KEY)
        if (!editor.commit()) throw PendingSendWriteException()
    }

    /** Forgets the retired records: the user has read the warning and chosen to move on. */
    fun dismissRetired() {
        val scoped = currentKey()
        val editor = prefs.edit().putString(retiredKey(scoped), "[]")
        if (!isDefaultKey(scoped) && ownsLegacy(scoped)) editor.remove(RETIRED_KEY)
        if (!editor.commit()) throw PendingSendWriteException()
    }

    private fun write(intents: List<PendingSend>) {
        if (isCorrupt()) throw PendingSendStateCorruptException()
        val scoped = currentKey()
        // A pending record is the only proof that money may have moved, so it must reach disk
        // before anything else happens. apply() is asynchronous and could lose it on a crash.
        // A failed commit is thrown, so a send stops before broadcasting instead of continuing
        // without the evidence of what it is about to send.
        val editor = prefs.edit().putString(scoped, encode(intents))
        // Once this wallet writes its own list, the older unsuffixed record is folded into it.
        if (!isDefaultKey(scoped) && ownsLegacy(scoped)) editor.remove(KEY)
        if (!editor.commit()) throw PendingSendWriteException()
    }

    private fun encode(intents: List<PendingSend>): String {
        val array = JSONArray()
        intents.forEach { array.put(JSONObject(it.encode())) }
        return array.toString()
    }

    companion object {
        /** On-disk key: renaming it would forget every pending payment, so a test pins it. */
        const val KEY = "pending_send_intents"

        /** Records which network/wallet scope owns the older, unsuffixed [KEY] record. */
        const val OWNER_KEY = "pending_send_intents_owner"

        /** On-disk key for records retired by older builds that the user has not dismissed. */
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

/**
 * A pending-payment record could not be committed to disk. A send must not proceed without the
 * record that proves it may have happened, and recovery must not report success when the clear
 * did not persist.
 */
class PendingSendWriteException : StorageFailureException(
    "Could not save the record of pending payments; storage may be full. Try again"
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
        // A conflicted or abandoned transaction can no longer confirm. Matching it settles the
        // record instead of leaving it blocking forever; the controller applies the same rule to
        // records that name their txid.
        if (intent.txid.isNotBlank()) return tx.txid == intent.txid
        return tx.address == intent.recipient &&
            abs(tx.amountSatoshis) == intent.recipientSatoshis &&
            (tx.time <= 0L || tx.time * 1_000L >= intent.createdAtMillis - CLOCK_ROUNDING_MILLIS)
    }
}
