# Biometric unlock on-device verification checklist

Biometric unlock uses a Keystore key and a locked cipher (a `CryptoObject`). The system unlocks
the cipher only after a strong biometric succeeds, and the app opens only when the cipher that the
prompt returns completes an operation. Until this pass runs on a device, the path is
**compile-tested and JVM-tested only**, not verified. This page is the plan and the list of what
to check.

## What the JVM tests cover, and what they do not

`BiometricKeyTest` runs on the JVM, which has no Android Keystore. It pins only that
`createCipher` returns null when no key can be made, that `complete` is false without a cipher
from the prompt, and that `delete` does not throw without a Keystore. `LockScreenTest` pins the
recovery action: after a failed cipher the preference is turned off, the key is deleted, and the
reset message is shown with the biometric button gone.

These tests do **not** cover key generation, the biometric prompt round trip, completion of a
real authenticated cipher, enrollment-change invalidation, an upgrade from an older release, or
the device-credential message. Those are what this pass checks.

## What the code is meant to do

From `BiometricKey`, `LockScreen`, `SettingsScreens` and `AppAuthManager`:

1. Turning on Biometric Unlock in Settings → Security needs an app-lock PIN. It only stores the
   preference. No key is made yet.
2. On the lock screen the app creates an AES-256-GCM key (`stohn_biometric_unlock`) in
   AndroidKeyStore if it does not exist. The key requires user authentication and is invalidated
   by a new biometric enrollment. The prompt allows only `BIOMETRIC_STRONG` and carries an
   encrypt cipher over that key. The app opens only when the cipher from the prompt result
   completes the operation.
3. A key invalidated by an enrollment change is deleted and replaced at the next prompt. The user
   authenticates once with the new key and unlocks. There is no stored token to go stale. If the
   cipher still cannot complete after the prompt reports success, the app stays locked, turns
   Biometric Unlock off, deletes the key and shows: "Biometric unlock failed and was turned off.
   Set it up again in Security."
4. If the device has no strong biometric, no prompt opens. If it has a device credential (PIN,
   pattern, password) the app shows the toast:
   "Biometric unlock requires a fingerprint or face unlock. Use your PIN."
5. A user who enabled biometric unlock on an older release has the preference and no Keystore
   key. The key is created on first use, so no extra setup is needed.
6. Every failure keeps the app locked. The PIN field is always the fallback.

## Before you start

- Use a spare phone with no funds, or an emulator. Clear the app's data between rows unless a
  check says to keep it.
- Build the debug APK from `main` (`./gradlew :app:assembleDebug`) or download the
  `stohn-wallet-debug-apk` artifact from CI. Write down the commit and `versionName`.
- Install it: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
- On the phone, set a screen lock with a fingerprint or face that Android reports as strong
  (Class 3). Record the model, Android version and sensor type.
- Do not record a result you did not see. A screenshot of each message and the table below are
  enough.

## Checks

### B1 — Setup and a normal unlock

1. Fresh install. Set the app-lock PIN through Settings → Security → App Lock (PIN). Use `123456`.
2. Turn Biometric Unlock on. Pass: toast "Biometric unlock enabled".
3. Set Re-lock App to Immediately, press Home, then reopen the app.
   Pass: the biometric prompt opens by itself and a good fingerprint or face unlocks the app.
4. Lock the app again and tap "Use Biometric/Device Unlock". Pass: the same prompt opens and
   unlocks.

### B2 — Cancel and wrong biometric

1. On the prompt, cancel. Pass: the app stays locked, shows no wallet data, and the PIN field
   unlocks it. Cancel must not show an error message.
2. Fail the biometric several times, then cancel. Pass: the app stays locked and the PIN still
   works.

### B3 — Turn biometric off and on

1. With a PIN set, turn Biometric Unlock off. Pass: toast "Biometric unlock disabled" and the
   lock-screen button is gone.
2. Lock and reopen the app. Pass: no prompt opens.
3. Turn it on again and unlock with biometric. Pass: works as in B1.

### B4 — Cleared PIN removes biometric

1. With biometric on, open the App Lock (PIN) dialog and press Disable.
   Pass: the PIN is gone and Biometric Unlock reads Disabled.
2. Set a new PIN. Pass: Biometric Unlock stays off until it is turned on again.

### B5 — New enrollment invalidates the key

This is the security check for `setInvalidatedByBiometricEnrollment(true)`.

1. Start from a working setup: PIN set, Biometric Unlock on, and one successful biometric unlock.
2. Add a new fingerprint (or face) in system settings, or remove all biometrics and enroll one
   again. Keep the app's data.
3. Lock the app and try biometric unlock.
   Pass: the app does not open without a fresh biometric. After a good biometric on the new key,
   the app opens with no error. The PIN still unlocks it.
4. A failed cipher after the prompt reports success is hard to force by hand. If it happens
   (for example, the key is invalidated again before completion), pass: the app stays locked,
   turns Biometric Unlock off, deletes the key, hides the biometric button, and shows
   "Biometric unlock failed and was turned off. Set it up again in Security." beside the PIN
   field. Turning Biometric Unlock on again in Settings → Security must work.
5. Record what happens on the first attempt after enrollment and on the next one. If the app
   opens without a good biometric, crashes, shows "Biometric authentication failed" and leaves
   the biometric button in place, the check is FAIL.

Expected from reading the code: the invalidated key is deleted and a new key is made before the
prompt. A good biometric completes the cipher on the new key, so the first attempt after
enrollment should open the app. A failed cipher triggers the automatic reset in step 4. Write
down what you see on the device.

### B6 — Upgrade from an older release

A user who enabled biometric unlock before the CryptoObject change has the preference and no
Keystore key.

1. Install a build from before the change (a 0.33 build from before commit `ae669db`, or an
   earlier release that has the old biometric setting). Set PIN `123456`, turn biometric unlock
   on, and confirm it unlocks there.
2. Do **not** clear app data. Install the new build over it:
   `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
3. Lock the app and open the lock screen with biometric unlock still on.
   Pass: the prompt opens, a good biometric unlocks the app, and the next lock/unlock works
   without setting biometric up again. PIN fallback works.

If the app instead turns Biometric Unlock off with "Biometric unlock failed and was turned off.
Set it up again in Security.", crashes, or stays locked with no working PIN, the check is FAIL.

### B7 — Device-credential fallback message

Use a device or emulator that has a screen lock (PIN, pattern or password) but **no** strong
biometric enrolled. On an emulator, use a `google_apis` Android 11 or newer image with a screen
lock PIN and no fingerprint enrolled. A phone whose face unlock is Class 2 (weak) also qualifies.

1. Set the app-lock PIN. Turn Biometric Unlock on. Record whether the toggle succeeds; the code
   does not check for a strong sensor when it turns the setting on.
2. Lock the app and open the lock screen.
   Pass: no prompt opens; the toast "Biometric unlock requires a fingerprint or face unlock. Use
   your PIN." is shown; the PIN field unlocks the app.
3. Write down the Android version. On some older releases (API 28–29 in particular),
   `canAuthenticate(DEVICE_CREDENTIAL)` alone may not report success; if the button does nothing
   and no toast appears, record FAIL with the version.
4. Also try a device with no screen lock at all. Record what the button does (the code shows a
   toast only when a device credential exists).

### B8 — Process death and the background

1. With biometric on, lock the app, force-stop it
   (`adb shell am force-stop org.stohncoin.wallet`) and reopen. Pass: the prompt opens and a good
   biometric unlocks.
2. Kill the app while the prompt is open. Pass: it stays locked on relaunch, and no unlock is
   granted.

### B9 — Reboot (covers the "not unlocked since boot" case)

1. With biometric on, reboot the phone, unlock the phone's own lock screen once, then open the
   wallet. Pass: the prompt opens and unlock works. If the store is briefly unavailable, the
   lock screen says so and offers Try again; it must never open the wallet.

## Which devices to run

| Device | Checks |
| --- | --- |
| Android 12 arm64 phone (matrix row 3) | B1–B6, B8–B9 |
| Android 16 arm64 phone (current platform, matrix row 5) | B1–B5, B8–B9 |
| Android 8 arm64 phone (minSdk 26) | B1–B2, B7 (record whether the prompt and toast behave) |
| Android 11 `google_apis` x86_64 emulator | B1–B3, B7 (virtual fingerprint: `adb -e emu finger touch 1`) |

The emulator has a Keystore and can run the prompt round trip with a virtual fingerprint, but it
is not a substitute for a phone with real hardware. Enrollment invalidation (B5) must be checked
on a phone.

## Results

| Check | Device, Android, sensor | Result (PASS/FAIL) | What you saw (message, time, screenshot name) |
| --- | --- | --- | --- |
| B1 Setup and unlock |  |  |  |
| B2 Cancel and wrong biometric |  |  |  |
| B3 Toggle off and on |  |  |  |
| B4 Cleared PIN removes biometric |  |  |  |
| B5 Enrollment invalidation |  |  |  |
| B6 Upgrade from an older release |  |  |  |
| B7 Device-credential message |  |  |  |
| B8 Process death |  |  |  |
| B9 Reboot |  |  |  |

## Decision rule

- The CryptoObject path may be called verified only after B1–B6 and B8–B9 pass on at least one
  phone, and B5 passes on Android 12 and Android 16.
- Any case where the app opens without a successful cipher operation, or a biometric success is
  accepted without a usable cipher, is a FAIL: stop the pass and fix it before release.
- A FAIL that is only a wrong or missing message (B7) is recorded as a documentation and UX
  follow-up; it does not open the wallet. Until it passes, the message is unverified.
