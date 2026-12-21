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
 * Heuristics are deliberately wider than an exact character match: confusable characters (for
 * example 0/O and 1/l) and case differences also count as "the same at a glance", because that is
 * how an attacker makes two addresses read as one.
 */
object AddressPoisoning {

    /** How many leading and trailing characters must agree. */
    const val VISIBLE_CHARS = 4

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

    /** True when [candidate] is the same length as [saved] and agrees at both visible ends. */
    fun looksLike(candidate: String, saved: String): Boolean {
        val c = canonical(candidate)
        val s = canonical(saved)
        if (c.length != s.length) return false
        if (c.length < VISIBLE_CHARS * 2) return false
        if (c == s) return false
        // Exact (case-sensitive) equality of the original is also "saved": never flag it.
        if (candidate.trim() == saved.trim()) return false
        val prefixMatch = c.take(VISIBLE_CHARS) == s.take(VISIBLE_CHARS)
        val suffixMatch = c.takeLast(VISIBLE_CHARS) == s.takeLast(VISIBLE_CHARS)
        if (prefixMatch && suffixMatch) return true
        // Wider heuristics: a long common prefix or suffix alone can also imitate a trusted
        // address at a glance, so flag those as well.
        val commonPrefix = c.zip(s).takeWhile { (a, b) -> a == b }.size
        val commonSuffix = c.reversed().zip(s.reversed()).takeWhile { (a, b) -> a == b }.size
        return commonPrefix >= VISIBLE_CHARS + 2 || commonSuffix >= VISIBLE_CHARS + 2
    }

    fun nearest(candidate: String, saved: List<AddressBookLabel>): AddressBookLabel? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return null
        if (saved.any { it.raw.trim() == trimmed }) return null
        // Also treat confusable-equal as saved.
        val canonCandidate = canonical(trimmed)
        if (saved.any { canonical(it.raw) == canonCandidate }) return null
        return saved
            .filter { looksLike(trimmed, it.raw.trim()) }
            .minByOrNull { differingChars(canonical(trimmed), canonical(it.raw.trim())) }
    }

    private fun differingChars(candidate: String, saved: String): Int =
        candidate.indices.count { candidate[it] != saved[it] }
}
