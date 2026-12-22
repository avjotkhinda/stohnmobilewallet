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
}
