package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf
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
        // Most tests check the detailed text; privacy tests turn it back on explicitly.
        PaymentNotifier.setPrivacyEnabled(context, false)
    }

    private fun tx(
        txid: String,
        category: String,
        amount: Long,
        address: String = "GAFAUHxxxxxxxxxxxxWRBD",
        time: Long = 100L,
        confirmations: Int = 0
    ) = WalletRpc.WalletTransaction(
        txid = txid,
        category = category,
        amountSatoshis = amount,
        feeSatoshis = 0L,
        confirmations = confirmations,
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
    fun firstConfirmationAddsOneNoticeAndDoesNotRepeatTheSentNotice() {
        val unconfirmed = tx("s1", "send", -125_000_000L, address = "SRecipientAddressForTests0000000000000000")
        val firstScan = PaymentNotifier.plan(listOf(unconfirmed), emptySet(), baselineReady = true)
        assertEquals(1, firstScan.notices.size)
        assertEquals("✅ Sent: 1.25 STOHN", firstScan.notices[0].title)

        val confirmedOnce = unconfirmed.copy(confirmations = 1)
        val secondScan = PaymentNotifier.plan(
            listOf(confirmedOnce),
            firstScan.seen,
            baselineReady = true,
            confirmed = firstScan.confirmed,
            confirmedBaselineReady = firstScan.confirmedBaselineReady
        )
        assertEquals("only the confirmation notice is added", 1, secondScan.notices.size)
        assertEquals("✅ Confirmed: 1.25 STOHN sent", secondScan.notices[0].title)
        assertEquals("To SRecip…0000 · 1 confirmation", secondScan.notices[0].body)
        assertTrue(secondScan.confirmed.contains("s1"))

        val confirmedTwice = unconfirmed.copy(confirmations = 2)
        val thirdScan = PaymentNotifier.plan(
            listOf(confirmedTwice),
            secondScan.seen,
            baselineReady = true,
            confirmed = secondScan.confirmed,
            confirmedBaselineReady = secondScan.confirmedBaselineReady
        )
        assertTrue("later confirmations must stay quiet", thirdScan.notices.isEmpty())
    }

    @Test
    fun firstConfirmationOfAReceivedPaymentUsesTheReceivedWording() {
        val received = tx("r1", "receive", 250L, confirmations = 1)
        val plan = PaymentNotifier.plan(
            listOf(received),
            seen = setOf("r1"),
            baselineReady = true,
            confirmed = emptySet(),
            confirmedBaselineReady = true
        )

        assertEquals("✅ Confirmed: 0.0000025 STOHN received", plan.notices.single().title)
        assertEquals("From GAFAUH…WRBD · 1 confirmation", plan.notices.single().body)
    }

    @Test
    fun existingConfirmedHistoryIsSeededWithoutNotifying() {
        val old = tx("old", "receive", 250L, confirmations = 5)
        val plan = PaymentNotifier.plan(
            listOf(old),
            seen = setOf("old"),
            baselineReady = true,
            confirmed = emptySet(),
            confirmedBaselineReady = false
        )

        assertTrue("old confirmed payments must not notify after the update", plan.notices.isEmpty())
        assertTrue(plan.confirmed.contains("old"))
        assertTrue(plan.confirmedBaselineReady)
    }

    @Test
    fun alreadySeenPaymentsAreNotRepeated() {
        val received = tx("r1", "receive", 250L)

        val plan = PaymentNotifier.plan(listOf(received), setOf("r1"), baselineReady = true)

        assertTrue(plan.notices.isEmpty())
        assertTrue(plan.seen.contains("r1"))
    }

    @Test
    fun notificationPrivacyDefaultsToOnAndCanBeTurnedOffAndOn() {
        context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue("notification privacy defaults to on", PaymentNotifier.isPrivacyEnabled(context))

        PaymentNotifier.setPrivacyEnabled(context, false)
        assertFalse(PaymentNotifier.isPrivacyEnabled(context))

        PaymentNotifier.setPrivacyEnabled(context, true)
        assertTrue(PaymentNotifier.isPrivacyEnabled(context))
    }

    @Test
    fun noticeForHidesAmountsAndAddressesWhenPrivacyEnabled() {
        val received = tx("r1", "receive", 250L)
        val sent = tx("s1", "send", -125_000_000L, address = "SRecipientAddressForTests0000000000000000")

        PaymentNotifier.setPrivacyEnabled(context, false)
        val privateReceived = PaymentNotifier.noticeFor(received, hideDetails = true)
        assertEquals("💰 Payment received", privateReceived?.title)
        assertEquals("From a sender", privateReceived?.body)

        val privateSent = PaymentNotifier.noticeFor(sent, hideDetails = true)
        assertEquals("✅ Payment sent", privateSent?.title)
        assertEquals("To a recipient", privateSent?.body)

        val publicReceived = PaymentNotifier.noticeFor(received, hideDetails = false)
        assertEquals("💰 Received: 0.0000025 STOHN", publicReceived?.title)
    }

    @Test
    fun planUsesOnlyTheExplicitHideDetailsParameter() {
        // The pure planning function has no Context: redaction comes only from hideDetails, not
        // from hidden process state or an earlier context call.
        PaymentNotifier.setPrivacyEnabled(context, true)
        val received = tx("r1", "receive", 250L)

        val publicPlan = PaymentNotifier.plan(listOf(received), emptySet(), baselineReady = true, hideDetails = false)
        assertEquals("💰 Received: 0.0000025 STOHN", publicPlan.notices.single().title)
        assertEquals("From GAFAUH…WRBD", publicPlan.notices.single().body)

        val privatePlan = PaymentNotifier.plan(listOf(received), emptySet(), baselineReady = true, hideDetails = true)
        assertEquals("💰 Payment received", privatePlan.notices.single().title)
        assertEquals("From a sender", privatePlan.notices.single().body)

        PaymentNotifier.setPrivacyEnabled(context, false)
    }

    @Test
    fun observeReadsPrivacyPreferenceWithoutAnyPriorContextCall() {
        PaymentNotifier.setPrivacyEnabled(context, true)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val received = tx("r1", "receive", 250L)

        // No isPrivacyEnabled() call before observe: the preference must be read fresh here.
        PaymentNotifier.observe(context, emptyList(), "MAINNET:privacy-test")
        PaymentNotifier.observe(context, listOf(received), "MAINNET:privacy-test")

        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val posted = shadowOf(manager).allNotifications
        assertTrue("a new payment must post a notification", posted.isNotEmpty())
        val title = posted.last().extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
        assertEquals("💰 Payment received", title)

        PaymentNotifier.setPrivacyEnabled(context, false)
    }

    @Test
    fun paymentNotificationsCanBeTurnedOffAndOn() {
        assertTrue("payment notifications default to on", PaymentNotifier.isEnabled(context))

        PaymentNotifier.setEnabled(context, false)
        assertFalse(PaymentNotifier.isEnabled(context))

        PaymentNotifier.setEnabled(context, true)
        assertTrue(PaymentNotifier.isEnabled(context))
    }

    @Test
    fun notificationTapIntentCarriesTheTransactionId() {
        val intent = PaymentNotifier.openIntent(context, "tx-123")

        assertEquals("tx-123", intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_TXID))
        assertEquals("org.stohncoin.wallet.MainActivity", intent.component?.className)
    }

    @Test
    fun conflictedOrAbandonedTransactionsProduceNoPaymentNotice() {
        val replaced = tx("orig", "send", -125_000_000L).copy(confirmations = -1, abandoned = true)

        val plan = PaymentNotifier.plan(listOf(replaced), emptySet(), baselineReady = true)

        assertTrue("a replaced original must not be announced as sent", plan.notices.isEmpty())
        assertFalse("a dead transaction must not enter the seen or confirmed sets", plan.seen.contains("orig"))
        assertFalse(plan.confirmed.contains("orig"))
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
