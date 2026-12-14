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
 */
object AddressPoisoning {

    /**
     * How many leading and trailing characters must agree. Four each is what makes two addresses
     * read as the same one at a glance in a history list, which is what the attack needs.
     */
    const val VISIBLE_CHARS = 4

    /** True when [candidate] is the same length as [saved] and agrees at both visible ends. */
    fun looksLike(candidate: String, saved: String): Boolean {
        if (candidate.length != saved.length) return false
        if (candidate.length < VISIBLE_CHARS * 2) return false
        if (candidate == saved) return false
        return candidate.take(VISIBLE_CHARS) == saved.take(VISIBLE_CHARS) &&
            candidate.takeLast(VISIBLE_CHARS) == saved.takeLast(VISIBLE_CHARS)
    }

    /**
     * The saved entry [candidate] most closely imitates, or null when it is saved itself or close
     * to nothing. The closest one wins, so a warning names the contact the user would have picked.
     */
    fun nearest(candidate: String, saved: List<AddressBookLabel>): AddressBookLabel? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return null
        if (saved.any { it.raw.trim() == trimmed }) return null
        return saved
            .filter { looksLike(trimmed, it.raw.trim()) }
            .minByOrNull { differingChars(trimmed, it.raw.trim()) }
    }

    /** Looks are compared at equal length, so the distance is how many characters differ. */
    private fun differingChars(candidate: String, saved: String): Int =
        candidate.indices.count { candidate[it] != saved[it] }
}
