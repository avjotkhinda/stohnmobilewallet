package org.stohncoin.wallet.wallet

/**
 * Finds an address that imitates one saved in the address book.
 *
 * Address poisoning is a two-step attack. The attacker sends a dust payment from an address that
 * starts and ends like one the user trusts, so that address appears in the transaction history. The
 * user later copies the recipient from that history, and the payment goes to the attacker.
 *
 * The saved book is the only address list this app can call correct, so every saved address is a
 * comparison point. A candidate that is saved itself is never a lookalike: paying a saved contact
 * is the ordinary case.
 *
 * This is a warning, not a block. A user who really does mean the new address can continue.
 *
 * Confusable characters (for example 0/O and 1/l) and case differences count as "the same at a
 * glance", because that is how an attacker makes two addresses read as one. A candidate is
 * flagged when:
 *  - it canonicalizes to the saved address but is not the same text (only confusable characters
 *    or case differ), or
 *  - both visible ends agree and the length is the same or different, or
 *  - it has the same length and differs from the saved address in at most [MAX_MIDDLE_DIFFS]
 *    characters after canonicalization (a middle-only lookalike).
 *
 * An address with only a shared prefix or suffix is not flagged, because ordinary addresses can
 * share one end by chance. The result is a warning, not a block, and the confirmation dialog shows
 * the full destination address.
 */
object AddressPoisoning {

    /** How many leading and trailing characters must agree. */
    const val VISIBLE_CHARS = 4

    /** Most differing characters allowed for a same-length, middle-only lookalike. */
    const val MAX_MIDDLE_DIFFS = 4

    /** Confusable characters are canonicalized before comparison. */
    private val CONFUSABLES = mapOf(
        '0' to '0', 'o' to '0',
        '1' to '1', 'l' to '1', 'i' to '1',
        '5' to '5', 's' to '5',
        '8' to '8', 'b' to '8'
    )

    private fun canon(c: Char): Char {
        val lower = c.lowercaseChar()
        return CONFUSABLES.getOrElse(lower) { lower }
    }

    private fun canonical(s: String): String = s.trim().map(::canon).joinToString("")

    /** True when [candidate] looks like [saved] under the rules above. */
    fun looksLike(candidate: String, saved: String): Boolean {
        val trimmedCandidate = candidate.trim()
        val trimmedSaved = saved.trim()
        // Exact equality is the saved address itself, never a lookalike.
        if (trimmedCandidate == trimmedSaved) return false
        val c = canonical(trimmedCandidate)
        val s = canonical(trimmedSaved)
        if (c.length < VISIBLE_CHARS * 2 || s.length < VISIBLE_CHARS * 2) return false
        // Only confusables or case differ: a different string that reads as the saved one.
        if (c == s) return true
        val endsMatch = c.take(VISIBLE_CHARS) == s.take(VISIBLE_CHARS) &&
            c.takeLast(VISIBLE_CHARS) == s.takeLast(VISIBLE_CHARS)
        if (endsMatch) return true
        if (c.length != s.length) return false
        // Middle-only lookalike: same length, longer than the visible ends, and only a few
        // characters differ. A short string has no real middle to imitate.
        if (c.length <= VISIBLE_CHARS * 2) return false
        return differingChars(c, s) <= MAX_MIDDLE_DIFFS
    }

    fun nearest(candidate: String, saved: List<AddressBookLabel>): AddressBookLabel? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return null
        if (saved.any { it.raw.trim() == trimmed }) return null
        return saved
            .filter { looksLike(trimmed, it.raw.trim()) }
            .minByOrNull {
                val c = canonical(trimmed)
                val s = canonical(it.raw.trim())
                if (c.length == s.length) differingChars(c, s) else Int.MAX_VALUE
            }
    }

    private fun differingChars(candidate: String, saved: String): Int =
        candidate.indices.count { candidate[it] != saved[it] }
}
