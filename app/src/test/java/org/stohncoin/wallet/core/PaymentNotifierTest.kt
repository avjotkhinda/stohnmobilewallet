package org.stohncoin.wallet.core

import android.content.Context
import android.content.SharedPreferences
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
        context.getSharedPreferences(NodeController.WALLET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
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
    fun `a failed notification switch save throws and keeps the old value`() {
        val real = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        real.edit().putBoolean(PaymentNotifier.KEY_ENABLED, true).commit()

        val failure = runCatching { PaymentNotifier.setEnabled(FailingPrefs(real), false) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is PaymentStateWriteException)
        assertTrue("a failed save must keep notifications on", real.getBoolean(PaymentNotifier.KEY_ENABLED, true))
    }

    @Test
    fun `a failed privacy switch save throws and keeps the old value`() {
        val real = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        real.edit().putBoolean(PaymentNotifier.KEY_PRIVACY, true).commit()

        val failure = runCatching { PaymentNotifier.setPrivacyEnabled(FailingPrefs(real), false) }.exceptionOrNull()

        assertTrue("storage failure was $failure", failure is PaymentStateWriteException)
        assertTrue("a failed save must keep privacy on", real.getBoolean(PaymentNotifier.KEY_PRIVACY, true))
    }

    @Test
    fun notificationTapIntentCarriesTheTransactionId() {
        val intent = PaymentNotifier.openIntent(context, "tx-123")

        assertEquals("tx-123", intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_TXID))
        assertEquals("org.stohncoin.wallet.MainActivity", intent.component?.className)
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
        val scope = "MAINNET:stohn-wallet"

        PaymentNotifier.observe(context, listOf(old), scope)
        val prefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("baseline_$scope", false))
        assertFalse(prefs.getStringSet(PaymentNotifier.seenKey(scope), emptySet()).orEmpty().contains("fresh"))

        PaymentNotifier.observe(context, listOf(fresh, old), scope)
        val seen = prefs.getStringSet(PaymentNotifier.seenKey(scope), emptySet()).orEmpty()
        assertTrue(seen.contains("old"))
        assertTrue(seen.contains("fresh"))
    }

    @Test
    fun eachWalletKeepsItsOwnSeenSet() {
        val walletA = "MAINNET:stohn-wallet"
        val walletB = "MAINNET:savings"
        val oldA = tx("a-old", "receive", 250L)
        val oldB = tx("b-old", "receive", 500L)

        PaymentNotifier.observe(context, listOf(oldA), walletA)
        PaymentNotifier.observe(context, listOf(oldB), walletB)
        val prefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)

        assertEquals(setOf("a-old"), prefs.getStringSet(PaymentNotifier.seenKey(walletA), emptySet()))
        assertEquals(setOf("b-old"), prefs.getStringSet(PaymentNotifier.seenKey(walletB), emptySet()))
        assertFalse(prefs.getStringSet(PaymentNotifier.seenKey(walletA), emptySet()).orEmpty().contains("b-old"))
    }

    @Test
    fun legacyHistoryBelongsToTheSavedActiveWallet() {
        val walletPrefs = context.getSharedPreferences(NodeController.WALLET_PREFS, Context.MODE_PRIVATE)
        walletPrefs.edit().putString("active_wallet_name_MAINNET", "savings").commit()
        val prefs = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putStringSet(PaymentNotifier.KEY_SEEN, setOf("old"))
            .putStringSet(PaymentNotifier.KEY_CONFIRMED, setOf("old"))
            .commit()
        val defaultScope = "MAINNET:stohn-wallet"
        val ownerScope = "MAINNET:savings"

        PaymentNotifier.observe(context, emptyList(), defaultScope)

        assertTrue("the old seen set must stay for the fixed owner", prefs.contains(PaymentNotifier.KEY_SEEN))
        assertTrue("the old confirmed set must stay for the fixed owner", prefs.contains(PaymentNotifier.KEY_CONFIRMED))
        assertTrue(prefs.getStringSet(PaymentNotifier.seenKey(defaultScope), emptySet()).orEmpty().isEmpty())

        PaymentNotifier.observe(context, listOf(tx("old", "receive", 250L, confirmations = 1)), ownerScope)

        assertEquals(setOf("old"), prefs.getStringSet(PaymentNotifier.seenKey(ownerScope), emptySet()))
        assertEquals(setOf("old"), prefs.getStringSet(PaymentNotifier.confirmedKey(ownerScope), emptySet()))
        assertFalse("the old shared seen set must be moved", prefs.contains(PaymentNotifier.KEY_SEEN))
        assertFalse("the old shared confirmed set must be moved", prefs.contains(PaymentNotifier.KEY_CONFIRMED))
        assertFalse("no owner key may be saved", prefs.contains("seen_txids_owner"))

        PaymentNotifier.observe(context, emptyList(), defaultScope)

        assertEquals(
            "a later wallet sync must keep the owner's history",
            setOf("old"),
            prefs.getStringSet(PaymentNotifier.seenKey(ownerScope), emptySet())
        )
        assertEquals(
            "a later wallet sync must keep the owner's confirmed history",
            setOf("old"),
            prefs.getStringSet(PaymentNotifier.confirmedKey(ownerScope), emptySet())
        )
        assertTrue(prefs.getStringSet(PaymentNotifier.seenKey(defaultScope), emptySet()).orEmpty().isEmpty())
    }

    @Test
    fun failedLegacyMigrationDoesNotReportOldSetsAsMigrated() {
        val real = context.getSharedPreferences(PaymentNotifier.PREFS, Context.MODE_PRIVATE)
        real.edit()
            .putStringSet(PaymentNotifier.KEY_SEEN, setOf("old"))
            .putStringSet(PaymentNotifier.KEY_CONFIRMED, setOf("old"))
            .commit()
        val ownerScope = "MAINNET:stohn-wallet"

        val (seen, confirmed) = PaymentNotifier.readScopeSets(FailingPrefs(real), ownerScope, ownerScope)

        assertTrue("a failed migration must not return the old seen set", seen.isEmpty())
        assertTrue("a failed migration must not return the old confirmed set", confirmed.isEmpty())
        assertEquals("the old seen set must stay for retry", setOf("old"), real.getStringSet(PaymentNotifier.KEY_SEEN, emptySet()))
        assertEquals("the old confirmed set must stay for retry", setOf("old"), real.getStringSet(PaymentNotifier.KEY_CONFIRMED, emptySet()))
        assertFalse("no owner key may be saved", real.contains("seen_txids_owner"))
        assertFalse(real.contains(PaymentNotifier.seenKey(ownerScope)))
        assertFalse(real.contains(PaymentNotifier.confirmedKey(ownerScope)))

        val retried = PaymentNotifier.readScopeSets(real, ownerScope, ownerScope)
        assertEquals("a later read must migrate the old seen set", setOf("old"), retried.first)
        assertEquals("a later read must migrate the old confirmed set", setOf("old"), retried.second)
    }

    @Test
    fun notificationTapIntentCarriesTheWalletScope() {
        val intent = PaymentNotifier.openIntent(context, "tx-123", "MAINNET:savings")

        assertEquals("tx-123", intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_TXID))
        assertEquals("MAINNET:savings", intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_SCOPE))
    }
}
