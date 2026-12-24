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
    fun `a failed save is reported and keeps the old list`() {
        prefs.edit().putString(KEY, ReceiveAddressBook.encode(listOf(ReceiveAddressRecord("SaddrKept", 1L)))).commit()
        val book = ReceiveAddressBook(FailingPrefs(prefs), KEY) { 2L }

        val addFailure = runCatching { book.add("SaddrNew") }.exceptionOrNull()
        assertTrue(addFailure is ReceiveAddressWriteException)
        val prependFailure = runCatching { book.prepend(listOf("SaddrOld")) }.exceptionOrNull()
        assertTrue(prependFailure is ReceiveAddressWriteException)
        assertEquals(listOf(ReceiveAddressRecord("SaddrKept", 1L)), book.all())
    }

    @Test
    fun `key separates networks and wallets`() {
        assertEquals("receive_addresses_MAINNET_default", ReceiveAddressBook.key("MAINNET", null))
        assertEquals("receive_addresses_TESTNET_default", ReceiveAddressBook.key("TESTNET", " "))
        assertEquals("receive_addresses_MAINNET_stohn-wallet", ReceiveAddressBook.key("MAINNET", "stohn-wallet"))
    }

    private class FailingPrefs(private val delegate: SharedPreferences) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = delegate.all
        override fun getString(key: String?, defValue: String?): String? = delegate.getString(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            delegate.getStringSet(key, defValues)
        override fun getInt(key: String?, defValue: Int): Int = delegate.getInt(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = delegate.getLong(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
        override fun contains(key: String?): Boolean = delegate.contains(key)
        override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit())
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor { real.putString(key, value); return this }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { real.putStringSet(key, values); return this }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { real.putInt(key, value); return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { real.putLong(key, value); return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { real.putFloat(key, value); return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { real.putBoolean(key, value); return this }
            override fun remove(key: String?): SharedPreferences.Editor { real.remove(key); return this }
            override fun clear(): SharedPreferences.Editor { real.clear(); return this }
            override fun commit(): Boolean = false
            override fun apply() = Unit
        }
    }

    private companion object {
        const val KEY = "receive_addresses_test"
    }
}
