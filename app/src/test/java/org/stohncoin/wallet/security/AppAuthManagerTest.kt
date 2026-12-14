package org.stohncoin.wallet.security

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The app-lock rules, run against a plain [SharedPreferences].
 *
 * The encrypted store cannot appear here: it is an EncryptedSharedPreferences over a key held by
 * the Android keystore, and Robolectric has no keystore, so building one throws
 * `KeyStoreException: AndroidKeyStore not found`. The `store` overloads take the same decisions
 * against whatever store they are handed, which is what makes the lock, the biometric gate and the
 * throttle verifiable on the JVM instead of only by hand on a phone.
 */
@RunWith(RobolectricTestRunner::class)
class AppAuthManagerTest {

    private lateinit var context: Context
    private lateinit var store: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = context.getSharedPreferences("stohn_auth_test", Context.MODE_PRIVATE)
        store.edit().clear().commit()
    }

    @Test
    fun `a fresh install has no PIN, no lock and no biometric`() {
        assertFalse(AppAuthManager.hasPin(store))
        assertFalse(AppAuthManager.isAppLockEnabled(store))
        assertFalse(AppAuthManager.isBiometricEnabled(store))
    }

    @Test
    fun `the stored record is a salted verifier, not the PIN`() {
        AppAuthManager.setPin(store, "123456")

        val stored = store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)
        assertNotEquals("123456", stored)
        assertTrue("expected a PBKDF2 record but got $stored", stored!!.startsWith("pbkdf2-sha256$"))
        assertFalse("the PIN itself is stored somewhere in the record", stored.contains("123456"))
        assertTrue(PinHasher.verify("123456".toCharArray(), stored))
    }

    @Test
    fun `the same PIN hashed twice produces different records`() {
        AppAuthManager.setPin(store, "123456")
        val first = store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)
        AppAuthManager.setPin(store, "123456")
        val second = store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)

        assertNotEquals("the salt is not random", first, second)
        assertTrue(PinHasher.verify("123456".toCharArray(), second))
    }

    @Test
    fun `setting a PIN enables the lock`() {
        AppAuthManager.setPin(store, "123456")

        assertTrue(AppAuthManager.hasPin(store))
        assertTrue(AppAuthManager.isAppLockEnabled(store))
    }

    @Test
    fun `a PIN outside six digits is refused`() {
        for (bad in listOf("", "123", "12345", "1234567", "12a456", "12 456")) {
            try {
                AppAuthManager.setPin(store, bad)
                throw AssertionError("'$bad' was accepted as a PIN")
            } catch (expected: IllegalArgumentException) {
                assertFalse("'$bad' left a record behind", AppAuthManager.hasPin(store))
            }
        }
    }

    @Test
    fun `biometric cannot be switched on while no PIN exists`() {
        assertFalse(AppAuthManager.setBiometricEnabled(store, true))
        assertFalse(AppAuthManager.isBiometricEnabled(store))
        assertFalse(store.getBoolean(AppAuthManager.KEY_BIOMETRIC_ENABLED, false))
    }

    @Test
    fun `biometric can be switched on once a PIN backs it up`() {
        AppAuthManager.setPin(store, "123456")

        assertTrue(AppAuthManager.setBiometricEnabled(store, true))
        assertTrue(AppAuthManager.isBiometricEnabled(store))

        assertTrue(AppAuthManager.setBiometricEnabled(store, false))
        assertFalse(AppAuthManager.isBiometricEnabled(store))
    }

    @Test
    fun `a lock flag without a PIN leaves the app unlocked`() {
        // The lock is only meaningful with a verifier behind it; a leftover flag must not gate the
        // app, which would strand a user who can never satisfy it.
        store.edit()
            .putBoolean(AppAuthManager.KEY_APP_LOCK_ENABLED, true)
            .putBoolean(AppAuthManager.KEY_BIOMETRIC_ENABLED, true)
            .commit()

        assertFalse(AppAuthManager.isAppLockEnabled(store))
        assertFalse(AppAuthManager.isBiometricEnabled(store))
    }

    @Test
    fun `clearing the PIN drops the verifier, the lock and the biometric preference`() {
        AppAuthManager.setPin(store, "123456")
        AppAuthManager.setBiometricEnabled(store, true)

        AppAuthManager.clearPin(store)

        assertFalse(AppAuthManager.hasPin(store))
        assertFalse(AppAuthManager.isAppLockEnabled(store))
        assertFalse(AppAuthManager.isBiometricEnabled(store))
        assertNull(store.getString(AppAuthManager.KEY_UNLOCK_PIN, null))
    }

    @Test
    fun `a correct PIN is accepted and clears the failures behind it`() {
        AppAuthManager.setPin(store, "123456")
        repeat(3) { assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "999999", NOW)) }

        assertEquals(AppAuthManager.PinVerdict.Success, AppAuthManager.submitPin(store, "123456", NOW))

        assertEquals(0, store.getInt(AppAuthManager.KEY_FAILURES, -1))
        assertEquals(0L, store.getLong(AppAuthManager.KEY_BLOCKED_UNTIL, -1L))
        // The counter really was reset: one failure is free again rather than a block.
        assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "999999", NOW))
    }

    @Test
    fun `a wrong PIN is merely incorrect while attempts are free`() {
        AppAuthManager.setPin(store, "123456")

        repeat(PinThrottle.FREE_ATTEMPTS) {
            assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "999999", NOW))
        }
        assertEquals(PinThrottle.FREE_ATTEMPTS, store.getInt(AppAuthManager.KEY_FAILURES, -1))
    }

    @Test
    fun `crossing the free attempts blocks further tries and records the deadline`() {
        AppAuthManager.setPin(store, "123456")
        repeat(PinThrottle.FREE_ATTEMPTS) { AppAuthManager.submitPin(store, "999999", NOW) }

        val verdict = AppAuthManager.submitPin(store, "999999", NOW)

        assertTrue("expected a block but got $verdict", verdict is AppAuthManager.PinVerdict.Blocked)
        val retryAfter = (verdict as AppAuthManager.PinVerdict.Blocked).retryAfterMillis
        assertEquals(PinThrottle.BASE_BACKOFF_MILLIS, retryAfter)
        assertEquals(NOW + PinThrottle.BASE_BACKOFF_MILLIS, store.getLong(AppAuthManager.KEY_BLOCKED_UNTIL, -1L))
    }

    @Test
    fun `a block outlasts the process because it is persisted, and refuses even the right PIN`() {
        AppAuthManager.setPin(store, "123456")
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { AppAuthManager.submitPin(store, "999999", NOW) }

        // A fresh read of the same store stands in for a restart: killing the app must not reset
        // the throttle, and knowing the PIN must not shortcut it.
        val restarted = context.getSharedPreferences("stohn_auth_test", Context.MODE_PRIVATE)
        val verdict = AppAuthManager.submitPin(restarted, "123456", NOW + 1_000L)

        assertTrue("the throttle was reset by a restart", verdict is AppAuthManager.PinVerdict.Blocked)
        assertEquals(
            PinThrottle.BASE_BACKOFF_MILLIS - 1_000L,
            (verdict as AppAuthManager.PinVerdict.Blocked).retryAfterMillis
        )
    }

    @Test
    fun `the block lifts once its deadline passes`() {
        AppAuthManager.setPin(store, "123456")
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { AppAuthManager.submitPin(store, "999999", NOW) }
        val deadline = store.getLong(AppAuthManager.KEY_BLOCKED_UNTIL, 0L)

        assertEquals(AppAuthManager.PinVerdict.Success, AppAuthManager.submitPin(store, "123456", deadline))
    }

    @Test
    fun `moving the device clock forward does not lift a persisted block`() {
        AppAuthManager.setPin(store, "123456")
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { AppAuthManager.submitPin(store, "999999", NOW, NOW) }

        // A day later by the wall clock, a second later by the monotonic clock.
        val verdict = AppAuthManager.submitPin(store, "123456", NOW + 86_400_000L, NOW + 1_000L)

        assertTrue("a wall-clock jump lifted the block", verdict is AppAuthManager.PinVerdict.Blocked)
    }

    @Test
    fun `uptime passing the pre boot anchor does not re-arm a rebooted block`() {
        AppAuthManager.setPin(store, "123456")
        // Blocked after 20 seconds of uptime: the base delay, so the anchor is 20000.
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { AppAuthManager.submitPin(store, "999999", NOW, 20_000L) }
        assertFalse(store.getBoolean(AppAuthManager.KEY_ELAPSED_STALE, false))

        // Reboot, then move the clock a day forward: the first attempt records the reboot.
        val movedForward = NOW + 86_400_000L
        assertTrue(AppAuthManager.submitPin(store, "123456", movedForward, 1L) is AppAuthManager.PinVerdict.Blocked)
        assertTrue("the reboot must be recorded", store.getBoolean(AppAuthManager.KEY_ELAPSED_STALE, false))

        // Past the old 20 s anchor, the uptime already served counts; the stale deadline must not
        // be believed again and hand out a fresh full block.
        assertEquals(
            AppAuthManager.PinVerdict.Blocked(PinThrottle.BASE_BACKOFF_MILLIS - 25_000L),
            AppAuthManager.submitPin(store, "123456", movedForward, 25_000L)
        )
        assertEquals(
            AppAuthManager.PinVerdict.Success,
            AppAuthManager.submitPin(store, "123456", movedForward, PinThrottle.BASE_BACKOFF_MILLIS)
        )
    }

    @Test
    fun `a rebooted elapsed clock serves the block again from boot`() {
        AppAuthManager.setPin(store, "123456")
        repeat(PinThrottle.FREE_ATTEMPTS + 1) { AppAuthManager.submitPin(store, "999999", NOW, NOW) }

        // Rebooted, then the clock was moved a day forward: only uptime can lift the block, and
        // only once the delay it recorded has been served since the boot.
        val movedForward = NOW + 86_400_000L
        assertEquals(
            AppAuthManager.PinVerdict.Blocked(PinThrottle.BASE_BACKOFF_MILLIS - 1L),
            AppAuthManager.submitPin(store, "123456", movedForward, 1L)
        )
        assertTrue(
            "the right PIN must not shortcut a block that survived a reboot",
            AppAuthManager.submitPin(store, "123456", movedForward, 1L) is AppAuthManager.PinVerdict.Blocked
        )
        assertEquals(
            AppAuthManager.PinVerdict.Success,
            AppAuthManager.submitPin(store, "123456", movedForward, PinThrottle.BASE_BACKOFF_MILLIS)
        )
    }

    @Test
    fun `submitting a PIN that was never set is refused as incorrect`() {
        assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "123456", NOW))
    }

    @Test
    fun `a legacy unsalted digest opens the lock once and is replaced immediately`() {
        // Users upgrading from the release that stored a bare SHA-256 keep their PIN, and the next
        // successful unlock rewrites the record in the salted format.
        store.edit()
            .putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray()))
            .putBoolean(AppAuthManager.KEY_APP_LOCK_ENABLED, true)
            .commit()

        assertEquals(AppAuthManager.PinVerdict.Success, AppAuthManager.submitPin(store, "123456", NOW))

        val upgraded = store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)
        assertFalse("the weak digest survived a successful unlock", PinHasher.isLegacy(upgraded))
        assertTrue(PinHasher.verify("123456".toCharArray(), upgraded))
    }

    @Test
    fun `the PIN length text names one number while the range is one number`() {
        // "6-6" reads as a mistake; a range that really spans two numbers still has to say both.
        assertEquals("6", AppAuthManager.pinLengthText())
        assertEquals("4-6", AppAuthManager.pinLengthText(4, 6))
        assertEquals("6", AppAuthManager.pinLengthText(6, 6))
    }

    @Test
    fun `a shorter PIN set by an older release still unlocks the app`() {
        // The six-digit floor is enforced where a PIN is set, never where it is checked: a user
        // who chose four digits under an earlier release must not be locked out of their wallet.
        store.edit()
            .putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.hash("1234".toCharArray()))
            .putBoolean(AppAuthManager.KEY_APP_LOCK_ENABLED, true)
            .commit()

        assertEquals(AppAuthManager.PinVerdict.Success, AppAuthManager.submitPin(store, "1234", NOW))
    }

    @Test
    fun `a failed attempt against a legacy digest leaves it alone`() {
        store.edit().putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray())).commit()

        assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "999999", NOW))

        assertTrue(PinHasher.isLegacy(store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)))
    }

    @Test
    fun `a valid legacy PIN authenticates and migrates before the deadline`() {
        store.edit()
            .putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray()))
            .putBoolean(AppAuthManager.KEY_APP_LOCK_ENABLED, true)
            .commit()

        assertEquals(
            AppAuthManager.PinVerdict.Success,
            AppAuthManager.submitPin(store, "123456", NOW, NOW, "0.9", "1.0")
        )

        val upgraded = store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)
        assertFalse("the weak digest survived a successful unlock", PinHasher.isLegacy(upgraded))
        assertTrue(PinHasher.verify("123456".toCharArray(), upgraded))
    }

    @Test
    fun `an invalid legacy PIN never triggers migration`() {
        store.edit().putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray())).commit()

        assertEquals(AppAuthManager.PinVerdict.Incorrect, AppAuthManager.submitPin(store, "999999", NOW, NOW, "0.9", "1.0"))

        assertTrue(PinHasher.isLegacy(store.getString(AppAuthManager.KEY_UNLOCK_PIN, null)))
    }

    @Test
    fun `after the deadline a legacy record is refused and reported as unset`() {
        store.edit()
            .putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray()))
            .putBoolean(AppAuthManager.KEY_APP_LOCK_ENABLED, true)
            .commit()

        // Reported as unset: the record no longer counts as a PIN.
        assertFalse(AppAuthManager.hasPin(store, "99.0", "1.0"))

        // Refused: no unlock and no migration.
        assertEquals(
            AppAuthManager.PinVerdict.Incorrect,
            AppAuthManager.submitPin(store, "123456", NOW, NOW, "99.0", "1.0")
        )
        assertTrue(
            "a refused legacy record must not be migrated",
            PinHasher.isLegacy(store.getString(AppAuthManager.KEY_UNLOCK_PIN, null))
        )
    }

    @Test
    fun `the re-lock grace defaults, is stored, and is clamped at both ends`() {
        assertEquals(AppAuthManager.DEFAULT_LOCK_GRACE_MILLIS, AppAuthManager.lockGraceMillis(store))

        AppAuthManager.setLockGraceMillis(store, 0L)
        assertEquals(0L, AppAuthManager.lockGraceMillis(store))

        AppAuthManager.setLockGraceMillis(store, 90_000L)
        assertEquals(90_000L, AppAuthManager.lockGraceMillis(store))

        // A negative grace would re-lock the app behind a system dialog; a day-long one would let a
        // stolen phone stay open for the rest of the day.
        AppAuthManager.setLockGraceMillis(store, -5_000L)
        assertEquals(0L, AppAuthManager.lockGraceMillis(store))

        AppAuthManager.setLockGraceMillis(store, 24L * 60L * 60_000L)
        assertEquals(30L * 60_000L, AppAuthManager.lockGraceMillis(store))
    }

    @Test
    fun `the on-disk key names are unchanged`() {
        // These names are a persisted contract: a rename does not fail a build, it makes every
        // existing user's PIN invisible and locks them out of a wallet they can no longer open.
        assertEquals("stohn_auth_prefs", AppAuthManager.PREFS_NAME)
        assertEquals("unlock_pin_hash", AppAuthManager.KEY_UNLOCK_PIN)
        assertEquals("app_lock_enabled", AppAuthManager.KEY_APP_LOCK_ENABLED)
        assertEquals("biometric_enabled", AppAuthManager.KEY_BIOMETRIC_ENABLED)
        assertEquals("unlock_failure_count", AppAuthManager.KEY_FAILURES)
        assertEquals("unlock_blocked_until", AppAuthManager.KEY_BLOCKED_UNTIL)
        assertEquals("unlock_elapsed_stale", AppAuthManager.KEY_ELAPSED_STALE)
        assertEquals("lock_grace_millis", AppAuthManager.KEY_LOCK_GRACE)
    }

    @Test
    fun `hasLegacyPin is true only for an unsalted digest`() {
        assertFalse(AppAuthManager.hasLegacyPin(store))

        store.edit().putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.legacySha256Hex("123456".toCharArray())).commit()
        assertTrue(AppAuthManager.hasLegacyPin(store))

        store.edit().putString(AppAuthManager.KEY_UNLOCK_PIN, PinHasher.hash("123456".toCharArray())).commit()
        assertFalse(AppAuthManager.hasLegacyPin(store))
    }

    @Test
    fun `the legacy notice flag round trips and defaults to unshown`() {
        assertFalse(AppAuthManager.isLegacyPinNoticeShown(store))

        AppAuthManager.markLegacyPinNoticeShown(store)
        assertTrue(AppAuthManager.isLegacyPinNoticeShown(store))
    }

    @Test
    fun `clearing the PIN does not clear the legacy notice flag`() {
        AppAuthManager.markLegacyPinNoticeShown(store)
        AppAuthManager.clearPin(store)
        assertTrue(AppAuthManager.isLegacyPinNoticeShown(store))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
