package org.stohncoin.wallet.wallet

import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Currency boundary for the wallet.
 *
 * Amounts are `Long` satoshis everywhere outside user input and display. A `Double` cannot
 * represent 0.1 exactly, so arithmetic on coin amounts silently loses satoshis; parsing and
 * formatting happen only at this edge, and only through [BigDecimal].
 */
object Amounts {
    const val SATOSHIS_PER_COIN = 100_000_000L
    const val DECIMALS = 8

    /** Upper bound that keeps every amount inside a Long once multiplied by the coin unit. */
    const val MAX_SATOSHIS = 90_000_000_000_000_000L

    const val URI_SCHEME = "stohn"

    data class PaymentRequest(val address: String, val satoshis: Long?, val label: String?)

    /** Parses user input such as `1.25` into satoshis. Returns null for invalid or non-positive input. */
    fun parse(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isLetter() }) return null
        // A currency field never needs a sign: the wallet only ever moves positive amounts.
        if (trimmed.first() == '+' || trimmed.first() == '-') return null
        val decimal = runCatching { BigDecimal(trimmed) }.getOrNull() ?: return null
        if (decimal.signum() <= 0) return null
        val satoshis = runCatching { decimal.movePointRight(DECIMALS).longValueExact() }.getOrNull() ?: return null
        return satoshis.takeIf { it in 1..MAX_SATOSHIS }
    }

    /** Short human form: trailing zeros removed, never an exponent. */
    fun format(satoshis: Long): String =
        BigDecimal.valueOf(satoshis, DECIMALS).stripTrailingZeros().toPlainString()

    /** Fixed eight-decimal form for places where columns must line up. */
    fun formatFixed(satoshis: Long): String =
        BigDecimal.valueOf(satoshis, DECIMALS).setScale(DECIMALS).toPlainString()

    /** Converts a Core JSON amount (already a decimal number of coins) into satoshis. */
    fun fromJsonCoin(value: Double): Long {
        require(value.isFinite()) { "Core returned a non-finite amount" }
        return BigDecimal.valueOf(value)
            .movePointRight(DECIMALS)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    /** Coin amount for a JSON-RPC request, kept exact by sending a decimal rather than a Double. */
    fun toJsonCoin(satoshis: Long): BigDecimal {
        require(satoshis in 1..MAX_SATOSHIS) { "Amount is outside the supported range" }
        return BigDecimal.valueOf(satoshis, DECIMALS).stripTrailingZeros()
    }

    /** Coin amount as text, used inside `stohn:` payment requests. */
    fun toCoinString(satoshis: Long): String = toJsonCoin(satoshis).toPlainString()

    /**
     * Converts a fee rate in satoshis per kilobyte (as the send screen collects it) into the
     * satoshis-per-vbyte string Core's `fee_rate` option expects. Exact decimal division by 1000:
     * 100,000 sat/kB becomes "100" sat/vB, and 1,500 sat/kB becomes "1.5" sat/vB.
     */
    fun feeRateSatPerKbToSatPerVb(satoshisPerKb: Long): String {
        require(satoshisPerKb > 0L) { "Fee rate must be positive" }
        return BigDecimal.valueOf(satoshisPerKb, 3).stripTrailingZeros().toPlainString()
    }

    fun buildUri(address: String, satoshis: Long? = null, label: String? = null): String {
        require(address.isNotBlank()) { "Address is required" }
        val query = buildList {
            satoshis?.let { add("amount=${toCoinString(it)}") }
            label?.takeIf { it.isNotBlank() }?.let {
                add("label=${URLEncoder.encode(it, "UTF-8")}")
            }
        }
        return "$URI_SCHEME:$address" + if (query.isEmpty()) "" else "?" + query.joinToString("&")
    }

    /** Maximum length accepted for a payment-request address or label. */
    const val MAX_URI_FIELD_LENGTH = 256

    /** Parses a scanned or pasted `stohn:` URI, or a bare address. */
    fun parseUri(raw: String): PaymentRequest? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // Accept `stohn:`, another wallet scheme, or a bare address.
        val schemeEnd = text.indexOf(':')
        val body = if (schemeEnd in 1 until text.length && text.substring(0, schemeEnd).all { it.isLetter() }) {
            text.substring(schemeEnd + 1)
        } else {
            text
        }
        val address = body.substringBefore("?").substringBefore("&").trim()
        if (address.isEmpty()) return null
        if (address.length > MAX_URI_FIELD_LENGTH) return null
        val query = body.substringAfter("?", "")
        val rawParams = if (query.isEmpty()) emptyList() else query.split("&")
        // Strict on structure: every parameter must be a key=value pair, keys must be known, and
        // no key may repeat. A duplicate or unknown parameter is treated as tampering.
        val pairs = mutableListOf<Pair<String, String>>()
        val seenKeys = mutableSetOf<String>()
        for (param in rawParams) {
            if (param.isEmpty()) continue
            if (!param.contains("=")) return null
            val key = param.substringBefore("=").trim()
            val value = param.substringAfter("=")
            if (key.isEmpty()) return null
            if (key !in setOf("amount", "label")) return null
            if (!seenKeys.add(key)) return null
            pairs.add(key to value)
        }
        val params = pairs.toMap()
        // Field-level: an invalid amount or label costs that field, not the address.
        val satoshis = params["amount"]?.let { encoded ->
            if (encoded.isEmpty()) null else parse(encoded)
        }
        val label = params["label"]?.let { encoded ->
            if (encoded.length > MAX_URI_FIELD_LENGTH) null
            else runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()?.takeIf { decoded ->
                // Decoded separators or control characters could re-shape the URI; drop them.
                !decoded.any { it == '?' || it == '&' || it == '=' || it.isISOControl() } &&
                    decoded.length <= MAX_URI_FIELD_LENGTH
            }
        }
        return PaymentRequest(address = address, satoshis = satoshis, label = label)
    }
}
