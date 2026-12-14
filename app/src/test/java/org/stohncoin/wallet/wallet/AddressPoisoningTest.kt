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
}
