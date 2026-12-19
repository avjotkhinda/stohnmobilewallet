package org.stohncoin.wallet.wallet

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiveAddressBookTest {
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("receive_address_book_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test
    fun `add stores an address and a new book reads it back`() {
        val book = ReceiveAddressBook(prefs, KEY) { 1_700_000_000_000L }

        val record = book.add("SaddrFirst")

        assertEquals(ReceiveAddressRecord("SaddrFirst", 1_700_000_000_000L), record)
        val reopened = ReceiveAddressBook(prefs, KEY)
        assertEquals(listOf(record), reopened.all())
    }

    @Test
    fun `add keeps order and does not duplicate an existing address`() {
        var now = 10L
        val book = ReceiveAddressBook(prefs, KEY) { now }

        val first = book.add("SaddrFirst")
        now = 20L
        val second = book.add("SaddrSecond")
        now = 30L
        val duplicate = book.add(" SaddrSecond ")

        assertEquals(first, book.add("SaddrFirst"))
        assertEquals(second, duplicate)
        assertEquals(listOf(first, second), book.all())
    }

    @Test
    fun `prepend imports missing addresses before saved ones without duplicates`() {
        var now = 10L
        val book = ReceiveAddressBook(prefs, KEY) { now }
        val current = book.add("SaddrCurrent")
        now = 20L

        val merged = book.prepend(listOf("SaddrOld", " ", "SaddrCurrent", "SaddrOld"))

        assertEquals(
            listOf(
                ReceiveAddressRecord("SaddrOld", 20L),
                current
            ),
            merged
        )
        assertEquals(merged, book.all())
        assertEquals(merged, book.prepend(listOf("SaddrOld", "SaddrCurrent")))
    }

    @Test
    fun `add rejects a blank address`() {
        val book = ReceiveAddressBook(prefs, KEY)

        val failure = runCatching { book.add("   ") }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(book.all().isEmpty())
    }

    @Test
    fun `all skips damaged entries and unreadable storage`() {
        val array = JSONArray()
            .put(JSONObject().put("address", "SaddrGood"))
            .put("not-an-object")
            .put(JSONObject().put("address", "   "))
        prefs.edit().putString(KEY, array.toString()).commit()
        val book = ReceiveAddressBook(prefs, KEY)

        assertEquals(listOf(ReceiveAddressRecord("SaddrGood", 0L)), book.all())

        prefs.edit().putString(KEY, "{not json").commit()
        assertTrue(book.all().isEmpty())

        prefs.edit().putString(KEY, "   ").commit()
        assertTrue(book.all().isEmpty())
    }

    @Test
    fun `key separates networks and wallets`() {
        assertEquals("receive_addresses_MAINNET_default", ReceiveAddressBook.key("MAINNET", null))
        assertEquals("receive_addresses_TESTNET_default", ReceiveAddressBook.key("TESTNET", " "))
        assertEquals("receive_addresses_MAINNET_stohn-wallet", ReceiveAddressBook.key("MAINNET", "stohn-wallet"))
    }

    private companion object {
        const val KEY = "receive_addresses_test"
    }
}
