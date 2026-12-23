package org.stohncoin.wallet.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressPoisoningTest {

    private fun address(middle: Char, middleLength: Int = 20): String =
        "Stoh" + middle.toString().repeat(middleLength) + "Wxyz"

    private val saved = AddressBookLabel(address('n'), "Alice")

    @Test
    fun `an address saved in the book is never a lookalike`() {
        assertNull(AddressPoisoning.nearest(saved.raw, listOf(saved)))
        assertNull(AddressPoisoning.nearest("  ${saved.raw}  ", listOf(saved)))
    }

    @Test
    fun `the same first and last characters with a different middle is flagged`() {
        val poison = address('m')

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
        assertEquals(saved, AddressPoisoning.nearest(poison, listOf(saved)))
    }

    @Test
    fun `a different start is not flagged`() {
        val other = "Xtoh" + "m".repeat(20) + "Wxyz"

        assertFalse(AddressPoisoning.looksLike(other, saved.raw))
        assertNull(AddressPoisoning.nearest(other, listOf(saved)))
    }

    @Test
    fun `a different end is not flagged`() {
        val other = "Stoh" + "m".repeat(20) + "Yxyz"

        assertFalse(AddressPoisoning.looksLike(other, saved.raw))
        assertNull(AddressPoisoning.nearest(other, listOf(saved)))
    }

    @Test
    fun `a different length is not flagged`() {
        val other = address('m') + "Q"

        assertFalse(AddressPoisoning.looksLike(other, saved.raw))
        assertNull(AddressPoisoning.nearest(other, listOf(saved)))
    }

    @Test
    fun `an empty address is not flagged`() {
        assertNull(AddressPoisoning.nearest("", listOf(saved)))
        assertNull(AddressPoisoning.nearest("   ", listOf(saved)))
    }

    @Test
    fun `the warning names the contact the address imitates most closely`() {
        val carol = AddressBookLabel(address('q'), "Carol")
        val closer = AddressBookLabel("Stoh" + "n".repeat(19) + "m" + "Wxyz", "Bob")

        assertEquals(closer, AddressPoisoning.nearest(address('m'), listOf(carol, closer)))
    }

    @Test
    fun `an address shorter than the visible ends is never flagged`() {
        assertFalse(AddressPoisoning.looksLike("StohWxyz", "StohWxyz"))
        assertFalse(AddressPoisoning.looksLike("Stohxxxx", "Stohyyyy"))
    }

    @Test
    fun `confusable characters in the visible ends are treated as the same`() {
        val saved = AddressBookLabel("St0h" + "n".repeat(20) + "Wxyz", "Alice")
        val poison = "Stoh" + "m".repeat(20) + "Wxyz"

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
        assertEquals(saved, AddressPoisoning.nearest(poison, listOf(saved)))
    }

    @Test
    fun `a long common prefix alone is not flagged`() {
        val saved = AddressBookLabel("Stohnxx" + "n".repeat(20) + "Wxyz", "Alice")
        val other = "Stohnxx" + "m".repeat(20) + "Abcd"

        assertFalse(AddressPoisoning.looksLike(other, saved.raw))
        assertNull(AddressPoisoning.nearest(other, listOf(saved)))
    }

    @Test
    fun `a long common suffix alone is not flagged`() {
        val saved = AddressBookLabel("Stohn" + "n".repeat(20) + "Wxyzxx", "Alice")
        val other = "Abcde" + "m".repeat(20) + "Wxyzxx"

        assertFalse(AddressPoisoning.looksLike(other, saved.raw))
        assertNull(AddressPoisoning.nearest(other, listOf(saved)))
    }

    @Test
    fun `case differences alone are treated as the same at a glance`() {
        val saved = AddressBookLabel("STOHN" + "n".repeat(20) + "WXYZ", "Alice")
        val poison = "stohn" + "m".repeat(20) + "wxyz"

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
    }

    @Test
    fun `an address that differs only in confusable characters is flagged, not treated as saved`() {
        // Base58 uses b and 8 but not 0/O or 1/l, so a b/8 swap is a real lookalike that must
        // still warn. Canonical equality is not the saved address itself.
        val saved = AddressBookLabel("Stohn" + "b".repeat(20) + "Wxyz", "Alice")
        val poison = "Stohn" + "8".repeat(20) + "Wxyz"

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
        assertEquals(saved, AddressPoisoning.nearest(poison, listOf(saved)))
    }

    @Test
    fun `a same-length address that differs only in a few middle characters is flagged`() {
        val saved = AddressBookLabel("Stohn" + "n".repeat(20) + "Wxyz", "Alice")
        val poison = "Stohn" + "n".repeat(19) + "m" + "Wxya"

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
        assertEquals(saved, AddressPoisoning.nearest(poison, listOf(saved)))
    }

    @Test
    fun `a longer address with the same visible ends is flagged`() {
        val saved = AddressBookLabel("Stohn" + "n".repeat(20) + "Wxyz", "Alice")
        val poison = "Stohn" + "n".repeat(10) + "m" + "n".repeat(10) + "Wxyz"

        assertTrue(AddressPoisoning.looksLike(poison, saved.raw))
        assertEquals(saved, AddressPoisoning.nearest(poison, listOf(saved)))
    }

    @Test
    fun `an address exactly as long as the visible ends is only compared by its ends`() {
        val saved = "StohWxyz"
        val differentEnd = "StohWxyq"

        assertFalse(AddressPoisoning.looksLike(differentEnd, saved))
    }
}
