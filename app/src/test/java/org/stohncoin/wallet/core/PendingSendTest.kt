package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.WalletRpc

/**
 * The record of a payment whose broadcast was never confirmed, and the rule that decides when the
 * wallet has reported it.
 *
 * The rule has to err on the side of keeping a payment visible: resolving an intent that never left
 * would show money as gone, and it would also hide a payment the user still has to reconcile.
 */
@RunWith(RobolectricTestRunner::class)
class PendingSendTest {
    private lateinit var prefs: SharedPreferences
    private lateinit var store: PendingSendStore

    private val recipient = "SRecipientAddressForTests0000000000000000"
    private val now = 1_700_000_000_000L

    @Before
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("pending_send_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = PendingSendStore(prefs)
    }

    private fun intent(amount: Long = 125_000_000L, at: Long = now, txid: String = "") =
        PendingSend(
            recipient = recipient,
            recipientSatoshis = amount,
            feeSatoshis = 1_000L,
            createdAtMillis = at,
            txid = txid
        )

    private fun tx(
        category: String = "send",
        amount: Long = -125_000_000L,
        address: String = recipient,
        time: Long = now / 1_000L,
        txid: String = "txid"
    ) = WalletRpc.WalletTransaction(
        txid = txid,
        category = category,
        amountSatoshis = amount,
        feeSatoshis = 1_000L,
        confirmations = 0,
        address = address,
        time = time
    )

    @Test
    fun `a recorded intent survives a new store over the same file`() {
        store.record(intent())

        assertEquals(listOf(intent()), PendingSendStore(prefs).all())
    }

    @Test
    fun `reading the live list never retires a record by time alone`() {
        // An unresolved payment stays blocking until Core reports its exact transaction or the
        // user resolves it. A silent wallet is not proof that the payment failed.
        val clockStore = PendingSendStore(prefs, { now })
        val old = intent(at = now - 5L * 24L * 60L * 60_000L)
        val fresh = intent(amount = 2_000L, at = now)
        clockStore.record(old)
        clockStore.record(fresh)

        assertEquals(listOf(old, fresh), clockStore.live())
        assertEquals(emptyList<PendingSend>(), clockStore.retired())

        clockStore.dismissRetired()
        assertEquals(emptyList<PendingSend>(), clockStore.retired())
    }

    @Test
    fun `moving the device clock forward does not expire a record`() {
        // The expiry is measured against the monotonic clock, which the user cannot move. A wall
        // clock jump of days must not retire a record that was written moments ago.
        var wall = now
        val elapsed = 5_000L
        val clockStore = PendingSendStore(prefs, { wall }, { elapsed })
        val intent = PendingSend(
            recipient = recipient,
            recipientSatoshis = 125_000_000L,
            feeSatoshis = 1_000L,
            createdAtMillis = wall,
            createdAtElapsedRealtime = elapsed
        )
        clockStore.record(intent)

        wall += 3L * 24L * 60L * 60_000L

        assertEquals(listOf(intent), clockStore.live())
        assertEquals(emptyList<PendingSend>(), clockStore.retired())
    }

    @Test
    fun `removing a settled intent drops only that one`() {
        store.record(intent())
        store.record(intent(amount = 2_000L))

        store.remove(intent())

        assertEquals(listOf(intent(amount = 2_000L)), store.all())
    }

    @Test
    fun `the on-disk key is unchanged`() {
        // A rename would forget every pending payment on the next launch.
        assertEquals("pending_send_intents", PendingSendStore.KEY)
    }

    private fun scoped(network: RuntimeBackend.Network, wallet: String) =
        PendingSendStore(prefs, key = { NodeController.pendingSendKey(network, wallet) })

    @Test
    fun `scoped stores keep the same wallet name apart on each network and wallet`() {
        val main = scoped(RuntimeBackend.Network.MAINNET, "savings")
        val test = scoped(RuntimeBackend.Network.TESTNET, "savings")
        val other = scoped(RuntimeBackend.Network.MAINNET, "travel")

        main.record(intent())

        assertEquals(listOf(intent()), main.all())
        assertTrue("another network must not see the record", test.all().isEmpty())
        assertTrue("another wallet must not see the record", other.all().isEmpty())
        assertTrue("the record must not use the older unsuffixed key", !prefs.contains(PendingSendStore.KEY))
    }

    @Test
    fun `older unsuffixed records stay with the first wallet that reads them`() {
        PendingSendStore(prefs).record(intent())
        val owner = scoped(RuntimeBackend.Network.MAINNET, "stohn-wallet")
        val other = scoped(RuntimeBackend.Network.MAINNET, "savings")

        assertEquals("the current wallet keeps its older record", listOf(intent()), owner.all())
        assertTrue("another wallet must not inherit the older record", other.all().isEmpty())

        owner.clear()

        assertTrue(owner.all().isEmpty())
        assertFalse("the older key is folded away after the wallet writes", prefs.contains(PendingSendStore.KEY))
        assertTrue("the other wallet still has no record", other.all().isEmpty())
    }

    @Test
    fun `an older corrupt unsuffixed record blocks only its owning wallet`() {
        prefs.edit().putString(PendingSendStore.KEY, "[{\"recipient\":").commit()
        val owner = scoped(RuntimeBackend.Network.MAINNET, "stohn-wallet")
        val other = scoped(RuntimeBackend.Network.MAINNET, "savings")

        assertTrue("the owning wallet must report the damage", owner.isCorrupt())
        assertFalse("another wallet must not inherit the damage", other.isCorrupt())

        assertTrue(owner.discardCorrupt())

        assertFalse(owner.isCorrupt())
        assertTrue(owner.all().isEmpty())
        assertEquals("[{\"recipient\":", prefs.getString(PendingSendStore.DAMAGED_KEY, null))
        assertFalse("the damaged unsuffixed record is folded away", prefs.contains(PendingSendStore.KEY))
    }

    @Test
    fun `clearing removes every record`() {
        store.record(intent())
        store.record(intent(amount = 2_000L))

        store.clear()

        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `a corrupt list is read as empty instead of crashing the send screen`() {
        prefs.edit().putString(PendingSendStore.KEY, "[{").commit()

        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `a corrupt list is reported as corrupt, not as an empty one`() {
        // The send gate must be able to tell a damaged record from a wallet with nothing pending.
        prefs.edit().putString(PendingSendStore.KEY, "[{").commit()
        assertTrue("an unreadable list must be reported as corrupt", store.isCorrupt())

        prefs.edit().putString(PendingSendStore.KEY, "[]").commit()
        assertFalse("a valid empty list is not corrupt", store.isCorrupt())

        prefs.edit().remove(PendingSendStore.KEY).commit()
        assertFalse("no stored list at all is not corrupt", store.isCorrupt())
    }

    @Test
    fun `discarding a corrupt list keeps the damaged text and lets the store be read again`() {
        // The user has checked Transactions and confirmed. The record cannot be decoded, so it
        // cannot be reconciled or named: clearing it is the only way out, and the raw text is kept
        // so nothing is silently thrown away.
        prefs.edit().putString(PendingSendStore.KEY, "[{\"recipient\":").commit()

        store.discardCorrupt()

        assertFalse("the store must be readable after the clear", store.isCorrupt())
        assertTrue("a cleared record leaves nothing pending", store.all().isEmpty())
        assertEquals(
            "the damaged text is kept under its own key",
            "[{\"recipient\":",
            prefs.getString(PendingSendStore.DAMAGED_KEY, null)
        )

        // The clear leaves a usable store: the next payment is recorded normally.
        store.record(intent(txid = "cc".repeat(32)))
        assertEquals(listOf(intent(txid = "cc".repeat(32))), store.all())
    }

    @Test
    fun `a record keeps the txid it will be matched on across a restart`() {
        val named = intent(txid = "ab".repeat(32))
        store.record(named)

        assertEquals(listOf(named), PendingSendStore(prefs).all())
    }

    @Test
    fun `a replacement record keeps both txids across a restart and replaces the original record`() {
        val original = intent(txid = "aa".repeat(32))
        val replacement = intent(amount = 125_000_001L, txid = "bb".repeat(32))
            .copy(replacesTxid = original.txid)
        store.record(original)

        store.recordReplacement(replacement)

        assertEquals(listOf(replacement), PendingSendStore(prefs).all())
        val restored = PendingSendStore(prefs).all().single()
        assertEquals(replacement.txid, restored.txid)
        assertEquals(replacement.replacesTxid, restored.replacesTxid)
    }

    @Test
    fun `a failed replacement commit leaves the original record intact`() {
        val original = intent(txid = "aa".repeat(32))
        val replacement = intent(amount = 125_000_001L, txid = "bb".repeat(32))
            .copy(replacesTxid = original.txid)
        store.record(original)
        val failing = PendingSendStore(FailingPrefs(prefs, setOf(PendingSendStore.KEY)))

        val failure = runCatching { failing.recordReplacement(replacement) }.exceptionOrNull()

        assertTrue(failure is PendingSendWriteException)
        assertEquals(listOf(original), PendingSendStore(prefs).all())
    }

    @Test
    fun `a record that names a txid is settled only by that transaction`() {
        val named = intent(txid = "aa".repeat(32))

        val lookalike = PendingSendReconciler.resolve(
            listOf(named),
            listOf(tx(txid = "bb".repeat(32)))
        )
        assertEquals("a lookalike payment must not settle the record", listOf(named), lookalike)

        val match = PendingSendReconciler.resolve(listOf(named), listOf(tx(txid = named.txid)))
        assertTrue("the named transaction settles it", match.isEmpty())
    }

    @Test
    fun `an older lookalike payment does not settle a record without a txid`() {
        // Two minutes before the intent, which the old 15-minute window would have accepted.
        val older = tx(time = (now - 2L * 60_000L) / 1_000L)

        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(older))

        assertEquals(listOf(intent()), left)
    }

    @Test
    fun `an older transaction just before the intent does not settle it`() {
        // Inside the window the old rule accepted, and seconds before the record was written.
        val justBefore = tx(time = (now - 5_000L) / 1_000L)

        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(justBefore))

        assertEquals(listOf(intent()), left)
    }

    private fun validJson(at: Long = now): String =
        "{\"recipient\":\"$recipient\",\"recipientSatoshis\":125000000,\"feeSatoshis\":1000,\"createdAtMillis\":$at}"

    @Test
    fun `a valid array with one malformed entry is corrupt and preserved`() {
        // A partial list can hide a payment with an uncertain broadcast, so the whole record set
        // must be treated as damaged: no healthy entry is read and nothing is rewritten.
        val raw = "[${validJson()},{\"recipient\":\"$recipient\"}]"
        prefs.edit().putString(PendingSendStore.KEY, raw).commit()

        assertTrue("one bad entry makes the whole list corrupt", store.isCorrupt())
        assertTrue("no partial list may be used for reconciliation", store.all().isEmpty())
        assertEquals("the raw text is untouched", raw, prefs.getString(PendingSendStore.KEY, null))
    }

    @Test
    fun `a non-object entry and a bad field type are corrupt`() {
        val nonObject = "[42,${validJson()}]"
        prefs.edit().putString(PendingSendStore.KEY, nonObject).commit()
        assertTrue(store.isCorrupt())

        val badType = "[{\"recipient\":\"$recipient\",\"recipientSatoshis\":\"lots\",\"feeSatoshis\":1000,\"createdAtMillis\":$now}]"
        prefs.edit().putString(PendingSendStore.KEY, badType).commit()
        assertTrue("a string amount is not a valid record", store.isCorrupt())
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `a corrupt mixed list survives a restart and refuses new records`() {
        val raw = "[${validJson()},{\"recipient\":\"$recipient\"}]"
        prefs.edit().putString(PendingSendStore.KEY, raw).commit()

        val restarted = PendingSendStore(prefs)
        assertTrue("a restart must keep reporting the damage", restarted.isCorrupt())

        val failure = runCatching { restarted.record(intent()) }.exceptionOrNull()
        assertTrue(
            "a new record must not overwrite the damaged list",
            failure is PendingSendStateCorruptException
        )
        assertEquals("the raw text is still there", raw, prefs.getString(PendingSendStore.KEY, null))
    }

    @Test
    fun `discarding a mixed corrupt list keeps the raw text and clears the block`() {
        val raw = "[${validJson()},{\"recipient\":\"$recipient\"}]"
        prefs.edit().putString(PendingSendStore.KEY, raw).commit()

        store.discardCorrupt()

        assertFalse(store.isCorrupt())
        assertTrue(store.all().isEmpty())
        assertEquals(raw, prefs.getString(PendingSendStore.DAMAGED_KEY, null))
    }

    @Test
    fun `the wallet reporting the payment resolves the intent`() {
        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(tx()))

        assertTrue(left.isEmpty())
    }

    @Test
    fun `a received transaction does not resolve a send`() {
        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(tx(category = "receive", amount = 125_000_000L)))

        assertEquals(listOf(intent()), left)
    }

    @Test
    fun `a different amount does not resolve the intent`() {
        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(tx(amount = -125_000_001L)))

        assertEquals(listOf(intent()), left)
    }

    @Test
    fun `a payment to another address does not resolve the intent`() {
        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(tx(address = "SAnotherAddress000000000000000000000000")))

        assertEquals(listOf(intent()), left)
    }

    @Test
    fun `a transaction from before the intent does not resolve it`() {
        val old = tx(time = (now - 60_000L) / 1_000L)

        val left = PendingSendReconciler.resolve(listOf(intent()), listOf(old))

        assertEquals(listOf(intent()), left)
    }

    @Test
    fun `one reported payment resolves only one of two identical intents`() {
        val second = intent(at = now + 60_000L)

        val left = PendingSendReconciler.resolve(listOf(intent(), second), listOf(tx(time = (now + 60_000L) / 1_000L)))

        // The oldest intent is the one the transaction is taken to settle, and the newer one stays
        // pending: one payment cannot account for two sends.
        assertEquals(listOf(second), left)
    }

    @Test
    fun `a conflicted or abandoned transaction settles a legacy pending record`() {
        // The original transaction was replaced through RBF or abandoned by Core. It can never
        // confirm, so it must settle the legacy record instead of blocking sends forever.
        val dead = tx(txid = "aa".repeat(32)).copy(confirmations = -1, abandoned = true)

        assertTrue(PendingSendReconciler.resolve(listOf(intent()), listOf(dead)).isEmpty())
    }

    @Test
    fun `discarding a corrupt list reports a failed commit and keeps the damaged block`() {
        prefs.edit().putString(PendingSendStore.KEY, "[{").commit()
        val failing = PendingSendStore(FailingPrefs(prefs, setOf(PendingSendStore.KEY)))

        assertFalse("a failed commit must not report recovery", failing.discardCorrupt())
        assertTrue("the damaged record must stay in place", failing.isCorrupt())
        assertEquals("[{", prefs.getString(PendingSendStore.KEY, null))
        assertTrue(
            "the damaged copy must not be written when the commit failed",
            prefs.getString(PendingSendStore.DAMAGED_KEY, null) == null
        )
    }

    @Test
    fun `a failed commit while recording is thrown instead of losing the record`() {
        prefs.edit().putString(PendingSendStore.KEY, "[]").commit()
        val failing = PendingSendStore(FailingPrefs(prefs, setOf(PendingSendStore.KEY)))

        val failure = runCatching { failing.record(intent(txid = "aa".repeat(32))) }.exceptionOrNull()

        assertTrue("a send must stop when its record cannot be saved", failure is PendingSendWriteException)
        assertTrue("nothing may be recorded", failing.all().isEmpty())
    }

    @Test
    fun `a failed legacy owner write fails closed and leaves the record unclaimed`() {
        val legacy = intent(txid = "aa".repeat(32))
        PendingSendStore(prefs).record(legacy)
        val scope = NodeController.pendingSendKey(RuntimeBackend.Network.MAINNET, "stohn-wallet")
        val failing = PendingSendStore(
            FailingPrefs(prefs, setOf(PendingSendStore.OWNER_KEY)),
            key = { scope }
        )

        val failure = runCatching { failing.all() }.exceptionOrNull()

        assertTrue("a failed owner write must fail closed, not be ignored", failure is PendingSendWriteException)
        assertFalse("no owner may be recorded when the commit failed", prefs.contains(PendingSendStore.OWNER_KEY))
        assertEquals("the legacy record must stay untouched", listOf(legacy), PendingSendStore(prefs).all())
    }

    /** A SharedPreferences wrapper whose edits touching [failingKeys] fail to commit. */
    private class FailingPrefs(
        private val delegate: SharedPreferences,
        private val failingKeys: Set<String>
    ) : SharedPreferences {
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

        private inner class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor {
            private var fail = false
            private fun watch(key: String?) { if (key in failingKeys) fail = true }
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                watch(key); real.putString(key, value); return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                watch(key); real.putStringSet(key, values); return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                watch(key); real.putInt(key, value); return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                watch(key); real.putLong(key, value); return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                watch(key); real.putFloat(key, value); return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                watch(key); real.putBoolean(key, value); return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                watch(key); real.remove(key); return this
            }
            override fun clear(): SharedPreferences.Editor = this
            override fun commit(): Boolean = if (fail) false else real.commit()
            override fun apply() { if (!fail) real.apply() }
        }
    }
}
