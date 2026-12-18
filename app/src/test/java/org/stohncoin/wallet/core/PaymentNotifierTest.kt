package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.wallet.WalletRpc

@RunWith(RobolectricTestRunner::class)
class PaymentNotifierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun tx(
        txid: String,
        category: String,
        amount: Long,
        address: String = "GAFAUHxxxxxxxxxxxxWRBD",
        time: Long = 100L
    ) = WalletRpc.WalletTransaction(
        txid = txid,
        category = category,
        amountSatoshis = amount,
        feeSatoshis = 0L,
        confirmations = 0,
        address = address,
        time = time
    )

    @Test
    fun firstScanRecordsExistingPaymentsWithoutNotifying() {
        val old = tx("old", "receive", 250L)

        val plan = PaymentNotifier.plan(listOf(old), emptySet(), baselineReady = false)

        assertTrue("an update must not replay old history", plan.notices.isEmpty())
        assertTrue(plan.seen.contains("old"))
        assertTrue(plan.baselineReady)
    }

    @Test
    fun newReceivedAndSentPaymentsGetEmojiNotices() {
        val received = tx("r1", "receive", 250L)
        val sent = tx("s1", "send", -125_000_000L, address = "SRecipientAddressForTests0000000000000000")

        val plan = PaymentNotifier.plan(listOf(received, sent), emptySet(), baselineReady = true)

        assertEquals(2, plan.notices.size)
        assertEquals("💰 Received: 0.0000025 STOHN", plan.notices[0].title)
        assertEquals("From GAFAUH…WRBD", plan.notices[0].body)
        assertEquals("✅ Sent: 1.25 STOHN", plan.notices[1].title)
        assertEquals("To SRecip…0000", plan.notices[1].body)
    }

    @Test
    fun alreadySeenPaymentsAreNotRepeated() {
        val received = tx("r1", "receive", 250L)

        val plan = PaymentNotifier.plan(listOf(received), setOf("r1"), baselineReady = true)

        assertTrue(plan.notices.isEmpty())
        assertTrue(plan.seen.contains("r1"))
    }

    @Test
    fun observeStoresBaselineThenMarksNewPaymentsSeen() {
        val old = tx("old", "receive", 250L)
        val fresh = tx("fresh", "receive", 500L, time = 200L)

        PaymentNotifier.observe(context, listOf(old), "MAINNET:stohn-wallet")
        val prefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("baseline_MAINNET:stohn-wallet", false))
        assertFalse(prefs.getStringSet(PaymentNotifier.KEY_SEEN, emptySet()).orEmpty().contains("fresh"))

        PaymentNotifier.observe(context, listOf(fresh, old), "MAINNET:stohn-wallet")
        val seen = prefs.getStringSet(PaymentNotifier.KEY_SEEN, emptySet()).orEmpty()
        assertTrue(seen.contains("old"))
        assertTrue(seen.contains("fresh"))
    }
}
