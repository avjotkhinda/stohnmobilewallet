package org.stohncoin.wallet.security

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.stohncoin.wallet.runtime.RuntimeManifest

/**
 * App-lock state: PIN verifier, biometric preference and attempt throttling.
 *
 * Invariants enforced here:
 *  - the PIN is only ever stored as a salted PBKDF2 record (see [PinHasher]);
 *  - biometric unlock cannot be enabled while no PIN exists, so a fallback verifier always exists;
 *  - clearing the PIN disables both the lock and biometric unlock;
 *  - failures and the block expiry are persisted, so killing the app does not reset throttling.
 *
 * The public functions take a [Context] because the real store is [prefs], an
 * [EncryptedSharedPreferences] built on a key the Android keystore holds. Every decision is
 * actually made by the `store` overloads below, against a plain [SharedPreferences]: the keystore
 * cannot exist off-device, so this split is what lets the lock policy run in JVM tests instead of
 * being verifiable only by hand on a phone.
 *
 * When the keystore itself cannot produce a store, the `Context` overloads below fail closed: the
 * app counts as locked, nothing can be verified, and no write is invented. See [prefs].
 *
 * The store comes from a deprecated artifact (see build.gradle.kts). Replacing it means rewriting an
 * on-disk contract: the keys below are what gate an existing wallet, so the migration needs a
 * dual-read path and a forgotten-PIN recovery to exist first, not a new library.
 */
object AppAuthManager {
    // Internal, not private, so a test can pin them: these names are an on-disk contract, and
    // renaming one does not fail a build - it silently forgets that a user ever set a PIN.
    internal const val PREFS_NAME = "stohn_auth_prefs"
    internal const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
    internal const val KEY_APP_LOCK_ENABLED = "app_lock_enabled"
    internal const val KEY_UNLOCK_PIN = "unlock_pin_hash"
    internal const val KEY_FAILURES = "unlock_failure_count"
    internal const val KEY_BLOCKED_UNTIL = "unlock_blocked_until"
    internal const val KEY_BLOCKED_UNTIL_ELAPSED = "unlock_blocked_until_elapsed"
    internal const val KEY_ELAPSED_ANCHOR = "unlock_elapsed_anchor"
    internal const val KEY_ELAPSED_STALE = "unlock_elapsed_stale"
    internal const val KEY_LOCK_GRACE = "lock_grace_millis"
    internal const val KEY_LEGACY_PIN_NOTICE_SHOWN = "legacy_pin_notice_shown"

    // A longer PIN is the cheapest strength a local lock can gain: the throttle caps guessing, but
    // a 4-digit PIN is only 10,000 values. The floor applies when a PIN is set; [submitPin] does
    // not check the length, so a PIN set by an older release still unlocks the app.
    const val MIN_PIN_LENGTH = 6
    const val MAX_PIN_LENGTH = 6

    // The release after which an unsalted legacy PIN verifier is no longer accepted. Compared
    // against [RuntimeManifest.APP_VERSION]. Set to 0.35: the current release (0.33) and the next
    // signed one (0.34) still read and migrate legacy records; from 0.35 a legacy record is
    // refused and reported as unset, so the user sets a fresh PIN.
    const val LEGACY_PIN_DEADLINE_VERSION = "0.35"

    /**
     * Whether the running release is at or past the legacy-PIN deadline. A blank deadline disables
     * the check entirely, so a normal build never refuses a legacy record.
     */
    fun isLegacyPinDeadlineReached(
        currentVersion: String = RuntimeManifest.APP_VERSION,
        deadlineVersion: String = LEGACY_PIN_DEADLINE_VERSION
    ): Boolean {
        if (deadlineVersion.isBlank()) return false
        return compareVersions(currentVersion, deadlineVersion) >= 0
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".")
        val pb = b.split(".")
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { "0" }.toIntOrNull() ?: 0
            val y = pb.getOrElse(i) { "0" }.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /**
     * How to say the PIN length in one phrase: "6" when the floor and ceiling agree, "4-6" when
     * they do not. Never "6-6", which reads like a mistake rather than a rule.
     */
    fun pinLengthText(min: Int = MIN_PIN_LENGTH, max: Int = MAX_PIN_LENGTH): String =
        if (min == max) "$min" else "$min-$max"

    /**
     * How long the app may stay in the background before a return requires unlocking again.
     * Non-zero so that system dialogs (biometric prompt, camera scan, document picker) do not
     * bounce the user straight back to the lock screen, while still re-locking a pocketed phone.
     */
    const val DEFAULT_LOCK_GRACE_MILLIS = 30_000L
    private const val MAX_LOCK_GRACE_MILLIS = 30L * 60_000L
    private const val TAG = "AppAuthManager"

    @Volatile private var cached: SharedPreferences? = null

    /**
     * The encrypted store, or null when this device cannot provide one.
     *
     * The keystore is not under this app's control: it can be missing, invalidated by a lock-screen
     * change, or briefly unusable before the device is first unlocked.
     * [EncryptedSharedPreferences.create] reports all of that by throwing, and letting it escape
     * meant a keystore fault surfaced as a crash from every call site - including the launch path,
     * where it reads like a broken wallet. It is handled here instead, because an app lock whose
     * state cannot be read must fail closed, not fail loudly.
     *
     * A failure is deliberately not cached. These faults can be transient - a keystore that becomes
     * usable once the user unlocks the device is the ordinary case - and remembering the failure
     * would lock the user out for the lifetime of the process. Only a store that was built is
     * cached, which is also what keeps the successful path free of repeated keystore work.
     */
    private fun prefs(context: Context): SharedPreferences? {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val app = context.applicationContext
            val created = try {
                EncryptedSharedPreferences.create(
                    app,
                    PREFS_NAME,
                    MasterKey.Builder(app)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build(),
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                // Diagnostics never decide the outcome: a logging failure still fails closed.
                runCatching { Log.e(TAG, "app-lock store unavailable, failing closed", e) }
                return null
            }
            cached = created
            return created
        }
    }

    /** True when the encrypted store could be opened, so the lock can be evaluated at all. */
    fun isStoreAvailable(context: Context): Boolean = prefs(context) != null

    sealed interface PinVerdict {
        data object Success : PinVerdict
        data object Incorrect : PinVerdict
        data class Blocked(val retryAfterMillis: Long) : PinVerdict

        /**
         * The store could not be opened, so no PIN can be checked. Distinct from [Incorrect]: a
         * correct PIN would not help, the attempt is not counted against the user, and nothing is
         * granted.
         */
        data object Unavailable : PinVerdict
    }

    /**
     * The lock is only meaningful while a PIN verifier exists, and an unreadable store counts as
     * locked rather than as unprotected.
     */
    fun isAppLockEnabled(context: Context): Boolean = prefs(context)?.let { isAppLockEnabled(it) } ?: true

    internal fun isAppLockEnabled(store: SharedPreferences): Boolean =
        hasPin(store) && store.getBoolean(KEY_APP_LOCK_ENABLED, false)

    fun isBiometricEnabled(context: Context): Boolean = prefs(context)?.let { isBiometricEnabled(it) } ?: false

    internal fun isBiometricEnabled(store: SharedPreferences): Boolean =
        hasPin(store) && store.getBoolean(KEY_BIOMETRIC_ENABLED, false)

    /** Returns false when enabling was refused because no PIN is set. */
    fun setBiometricEnabled(context: Context, enabled: Boolean): Boolean =
        setBiometricEnabled(prefs(context), enabled)

    internal fun setBiometricEnabled(store: SharedPreferences?, enabled: Boolean): Boolean {
        if (store == null) return false
        if (enabled && !hasPin(store)) {
            store.edit { putBoolean(KEY_BIOMETRIC_ENABLED, false) }
            return false
        }
        store.edit { putBoolean(KEY_BIOMETRIC_ENABLED, enabled) }
        return true
    }

    fun setPin(context: Context, pin: String) {
        prefs(context)?.let { setPin(it, pin) }
    }

    internal fun setPin(store: SharedPreferences, pin: String) {
        require(pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH) {
            "PIN must be $MIN_PIN_LENGTH-$MAX_PIN_LENGTH digits"
        }
        require(pin.all { it.isDigit() }) { "PIN must contain digits only" }
        // The String is the caller's text-field value; the hashing path takes a writable copy so
        // nothing it does leaves the PIN in an array that nobody can clear.
        val secret = pin.toCharArray()
        try {
            val record = PinHasher.hash(secret)
            store.edit {
                putString(KEY_UNLOCK_PIN, record)
                putBoolean(KEY_APP_LOCK_ENABLED, true)
                putInt(KEY_FAILURES, 0)
                putLong(KEY_BLOCKED_UNTIL, 0L)
                putLong(KEY_BLOCKED_UNTIL_ELAPSED, 0L)
                putLong(KEY_ELAPSED_ANCHOR, 0L)
                putBoolean(KEY_ELAPSED_STALE, false)
            }
        } finally {
            secret.fill('\u0000')
        }
    }

    /** Fail closed: reported as present so nothing reads a broken store as "no lock configured". */
    fun hasPin(context: Context): Boolean = prefs(context)?.let { hasPin(it) } ?: true

    internal fun hasPin(
        store: SharedPreferences,
        currentVersion: String = RuntimeManifest.APP_VERSION,
        deadlineVersion: String = LEGACY_PIN_DEADLINE_VERSION
    ): Boolean {
        val stored = store.getString(KEY_UNLOCK_PIN, null)
        if (stored.isNullOrBlank()) return false
        // Past the deadline a legacy record counts as no PIN at all: the user sets a new one.
        if (PinHasher.isLegacy(stored) && isLegacyPinDeadlineReached(currentVersion, deadlineVersion)) return false
        return true
    }

    /** True when the stored verifier is the old unsalted SHA-256 digest. */
    fun hasLegacyPin(context: Context): Boolean = prefs(context)?.let { hasLegacyPin(it) } ?: false

    internal fun hasLegacyPin(store: SharedPreferences): Boolean =
        PinHasher.isLegacy(store.getString(KEY_UNLOCK_PIN, null))

    /** True once the one-time legacy notice has been shown. */
    fun isLegacyPinNoticeShown(context: Context): Boolean =
        prefs(context)?.let { isLegacyPinNoticeShown(it) } ?: false

    internal fun isLegacyPinNoticeShown(store: SharedPreferences): Boolean =
        store.getBoolean(KEY_LEGACY_PIN_NOTICE_SHOWN, false)

    fun markLegacyPinNoticeShown(context: Context) {
        prefs(context)?.let { markLegacyPinNoticeShown(it) }
    }

    internal fun markLegacyPinNoticeShown(store: SharedPreferences) {
        store.edit { putBoolean(KEY_LEGACY_PIN_NOTICE_SHOWN, true) }
    }

    /**
     * Verifies a PIN under the throttle policy and records the outcome.
     *
     * [now] is the wall clock and [elapsedNow] the monotonic clock since boot. The latter is what
     * keeps a block from being cut short by moving the device clock; see [PinThrottle].
     */
    fun submitPin(
        context: Context,
        pin: String,
        now: Long = System.currentTimeMillis(),
        elapsedNow: Long = SystemClock.elapsedRealtime()
    ): PinVerdict = prefs(context)?.let { submitPin(it, pin, now, elapsedNow) } ?: PinVerdict.Unavailable

    internal fun submitPin(
        store: SharedPreferences,
        pin: String,
        now: Long,
        elapsedNow: Long = now,
        currentVersion: String = RuntimeManifest.APP_VERSION,
        deadlineVersion: String = LEGACY_PIN_DEADLINE_VERSION
    ): PinVerdict {
        val persisted = PinThrottle.State(
            failures = store.getInt(KEY_FAILURES, 0),
            blockedUntilWall = store.getLong(KEY_BLOCKED_UNTIL, 0L),
            blockedUntilElapsed = store.getLong(KEY_BLOCKED_UNTIL_ELAPSED, 0L),
            elapsedAnchor = store.getLong(KEY_ELAPSED_ANCHOR, 0L),
            elapsedStale = store.getBoolean(KEY_ELAPSED_STALE, false)
        )
        // The first attempt after a reboot sees the elapsed clock behind the instant the block was
        // set. Record that once: from then on the persisted elapsed deadline describes a previous
        // boot, and trusting it again when uptime passes the old anchor would re-arm a block that
        // has already been served.
        val state = if (persisted.blockedUntilElapsed > 0L && !persisted.elapsedStale && elapsedNow < persisted.elapsedAnchor) {
            store.edit { putBoolean(KEY_ELAPSED_STALE, true) }
            persisted.copy(elapsedStale = true)
        } else {
            persisted
        }
        if (PinThrottle.isBlocked(state, now, elapsedNow)) {
            return PinVerdict.Blocked(PinThrottle.remainingMillis(state, now, elapsedNow))
        }
        val stored = store.getString(KEY_UNLOCK_PIN, null) ?: return PinVerdict.Incorrect
        // Past the deadline a legacy record is refused and reported as unset: no unlock, no migration.
        if (PinHasher.isLegacy(stored) && isLegacyPinDeadlineReached(currentVersion, deadlineVersion)) {
            return PinVerdict.Incorrect
        }
        val secret = pin.toCharArray()
        try {
            if (PinHasher.verify(secret, stored)) {
                val success = PinThrottle.afterSuccess()
                store.edit {
                    putInt(KEY_FAILURES, success.failures)
                    putLong(KEY_BLOCKED_UNTIL, success.blockedUntilWall)
                    putLong(KEY_BLOCKED_UNTIL_ELAPSED, success.blockedUntilElapsed)
                    putLong(KEY_ELAPSED_ANCHOR, success.elapsedAnchor)
                    putBoolean(KEY_ELAPSED_STALE, success.elapsedStale)
                    // A correct PIN is the moment a legacy unsalted digest can be replaced safely.
                    if (PinHasher.isLegacy(stored)) putString(KEY_UNLOCK_PIN, PinHasher.hash(secret))
                }
                return PinVerdict.Success
            }
        } finally {
            secret.fill('\u0000')
        }
        val next = PinThrottle.afterFailure(state, now, elapsedNow)
        store.edit {
            putInt(KEY_FAILURES, next.failures)
            putLong(KEY_BLOCKED_UNTIL, next.blockedUntilWall)
            putLong(KEY_BLOCKED_UNTIL_ELAPSED, next.blockedUntilElapsed)
            putLong(KEY_ELAPSED_ANCHOR, next.elapsedAnchor)
            putBoolean(KEY_ELAPSED_STALE, next.elapsedStale)
        }
        return if (PinThrottle.isBlocked(next, now, elapsedNow)) {
            PinVerdict.Blocked(PinThrottle.remainingMillis(next, now, elapsedNow))
        } else {
            PinVerdict.Incorrect
        }
    }

    fun clearPin(context: Context) {
        prefs(context)?.let { clearPin(it) }
    }

    internal fun clearPin(store: SharedPreferences) {
        store.edit {
            remove(KEY_UNLOCK_PIN)
            putBoolean(KEY_APP_LOCK_ENABLED, false)
            putBoolean(KEY_BIOMETRIC_ENABLED, false)
            putInt(KEY_FAILURES, 0)
            putLong(KEY_BLOCKED_UNTIL, 0L)
            putLong(KEY_BLOCKED_UNTIL_ELAPSED, 0L)
            putLong(KEY_ELAPSED_ANCHOR, 0L)
            putBoolean(KEY_ELAPSED_STALE, false)
        }
    }

    /** Fail closed: an unreadable store re-locks immediately rather than granting a grace period. */
    fun lockGraceMillis(context: Context): Long = prefs(context)?.let { lockGraceMillis(it) } ?: 0L

    internal fun lockGraceMillis(store: SharedPreferences): Long =
        store.getLong(KEY_LOCK_GRACE, DEFAULT_LOCK_GRACE_MILLIS).coerceIn(0L, MAX_LOCK_GRACE_MILLIS)

    fun setLockGraceMillis(context: Context, millis: Long) {
        prefs(context)?.let { setLockGraceMillis(it, millis) }
    }

    internal fun setLockGraceMillis(store: SharedPreferences, millis: Long) {
        store.edit { putLong(KEY_LOCK_GRACE, millis.coerceIn(0L, MAX_LOCK_GRACE_MILLIS)) }
    }
}
