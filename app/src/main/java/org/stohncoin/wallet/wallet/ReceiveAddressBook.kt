package org.stohncoin.wallet.wallet

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/** One receiving address the app has issued and must keep visible in the wallet address list. */
data class ReceiveAddressRecord(
    val address: String,
    val createdAtMillis: Long
)

/**
 * Persists every receiving address issued for the active wallet, newest last.
 *
 * Core keeps all old addresses valid in the wallet database. This list keeps the same addresses
 * visible to the app after a restart and after the user asks for a new address.
 */
class ReceiveAddressBook(
    private val prefs: SharedPreferences,
    private val key: String,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun all(): List<ReceiveAddressRecord> = decode(prefs.getString(key, null))

    /**
     * Adds imported addresses before the saved ones, newest saved address stays current.
     *
     * Used to bring existing wallet receiving addresses into the list without moving the
     * current address the user already sees.
     */
    fun prepend(addresses: List<String>): List<ReceiveAddressRecord> {
        val existing = all()
        val known = existing.mapTo(mutableSetOf()) { it.address }
        val added = buildList {
            addresses.forEach { raw ->
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty() && known.add(trimmed)) {
                    add(ReceiveAddressRecord(trimmed, clock()))
                }
            }
        }
        if (added.isEmpty()) return existing
        val merged = added + existing
        write(merged)
        return merged
    }

    /** Adds [address] once, or returns the record already stored for it. */
    fun add(address: String): ReceiveAddressRecord {
        val trimmed = address.trim()
        require(trimmed.isNotEmpty()) { "Receive address is required" }
        val existing = all()
        existing.firstOrNull { it.address == trimmed }?.let { return it }
        val record = ReceiveAddressRecord(trimmed, clock())
        write(existing + record)
        return record
    }

    private fun write(records: List<ReceiveAddressRecord>) {
        val editor = prefs.edit().putString(key, encode(records))
        if (!editor.commit()) throw ReceiveAddressWriteException()
    }

    companion object {
        /** Per-network and per-wallet key, so a wallet switch keeps separate address lists. */
        fun key(network: String, walletName: String?): String =
            "receive_addresses_${network}_${walletName?.takeIf { it.isNotBlank() } ?: "default"}"

        internal fun encode(records: List<ReceiveAddressRecord>): String {
            val array = JSONArray()
            records.forEach { record ->
                array.put(
                    JSONObject()
                        .put("address", record.address)
                        .put("createdAtMillis", record.createdAtMillis)
                )
            }
            return array.toString()
        }

        internal fun decode(raw: String?): List<ReceiveAddressRecord> {
            if (raw.isNullOrBlank()) return emptyList()
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val address = item.optString("address").trim()
                    if (address.isEmpty()) continue
                    add(ReceiveAddressRecord(address, item.optLong("createdAtMillis", 0L)))
                }
            }
        }
    }
}


class ReceiveAddressWriteException : StorageFailureException(
    "Could not save the receiving-address list; storage may be full. Try again"
)
