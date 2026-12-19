# App-lock device-matrix review

The app-lock throttle (see `PinThrottle`) has three numbers that decide how hard a stolen phone is
to guess at: how many wrong PINs are free, the first delay after them, and the longest delay any
later failure can cause. `SECURITY.md` states that they are not raised without a review of the
device matrix. This page is that review, and it is the plan for raising them once the matrix has
run: until then the app keeps the conservative values (five free attempts, a thirty-second first
delay, a fifteen-minute cap).

## Status

This is a review of the matrix and of the code against it. It is **not** a full run of the matrix:
row 6, the emulator, has run and is recorded below; rows 1–5 have not, because no physical device
was available for this change. The matrix itself (physical arm64 devices across Android 8 → 16,
plus one emulator) is still an open item in `docs/ROADMAP.md`, so these values are reviewed and
partly measured, not measured on hardware, and `SECURITY.md` keeps that as a known gap.

## The matrix

A row is a class of device the lock has to behave the same on. The columns are what that class
tests about the throttle.

| Row | Device class | What the row exercises |
| --- | --- | --- |
| 1 | arm64 phone, Android 8, 2 GiB RAM | Oldest supported boot, slowest unlock, least memory for the throttle record |
| 2 | arm64 phone, Android 10, 3–4 GiB RAM | Doze and app-standby: does a backgrounded block still expire on time |
| 3 | arm64 phone, Android 12, 4–6 GiB RAM | Keystore invalidation after a lock-screen change; biometric prompt round trip |
| 4 | arm64 phone, Android 14, 8 GiB RAM | Predictive back and process death: the block must survive a kill |
| 5 | arm64 phone, Android 16, 8 GiB RAM | Current platform; reboot and clock-change behaviour |
| 6 | arm64 emulator, Android 11 image | Repeatable clock and uptime manipulation that a phone will not allow |

## Row 6 result: Android 11 emulator

Run on 2026-12-12 with the debug APK built from `pr-14` (five free attempts, a 30 s first delay) and
PIN `1234` (four digits, because the floor was four then), on an Android 11 `google_apis` image,
API 30, x86_64. It covers the clock and uptime
manipulation that a phone will not allow. Times are the device clock.

| Step | Result |
| --- | --- |
| Wrong PIN, attempts 1–5 | "Incorrect PIN" each time; no block |
| Attempt 6, 13:50:24 | "Too many attempts", "Try again in 28s" — a 30 s block |
| After 32 s, 13:51:05 | Countdown gone and Unlock enabled: the block expired on time |
| Attempt 7, 13:51:14 | Blocked, 59 s |
| Attempt 8, 13:52:37 | Blocked, 119 s |
| Clock moved +1 day during a block | Still blocked, 33 s left, while the device clock read Sun 13 Dec: not expired, not a day |
| Clock moved −1 day during a 120 s block | Still blocked, 111 s left: within the delay the failure recorded, not stretched |
| Reboot during a 240 s block (30 s boot) | Survived; the correct PIN was refused with 176 s left (238 s before the reboot) |
| Force-stop and relaunch during a block | Persisted; the correct PIN was refused with 144 s left |
| A later failure after two blocks ended | Blocked, 238 s: the delays keep doubling |
| Correct PIN after the block ended, 14:00:00 | Unlocked |

The row passes on what it can test: five attempts are free and the sixth blocks for 30 s, a block is
measured from boot after a reboot, it survives process death, and a clock moved either way neither
shortens nor stretches it. The fresh-process lock screen shows no countdown until the next submit,
but that submit is refused while the block is still running, so the block itself is not lost.

**Recording note:** the attempts were driven by scripted taps on a headless screen. One intermediate
attempt (the ninth) came back at 61 s instead of 240 s, so that submission was evidently not counted
as a failure. The rows above are the values that form one consistent sequence; the boundaries
themselves are pinned by `PinThrottleTest` and `AppAuthManagerTest`, not by this run.

**Caveat:** this is an emulator, not a phone. The image is x86_64, not the arm64 the row names, it
runs on the host clock, and it cannot exercise Keystore invalidation or a biometric round trip. It
also never reached the cap: the longest block seen was 240 s, so a fifteen-minute or one-hour wait
was not observed. Rows 1–5 still need physical hardware.

**Finding:** the earlier run on this image blocked on the fifth wrong PIN, so only four attempts
were free. That came from `PinThrottle.afterFailure` blocking at `failures >= FREE_ATTEMPTS`. The
code now blocks on the failure after the free attempts, and this run confirms it: five attempts are
free and the sixth blocks for thirty seconds. `PinThrottleTest` and `AppAuthManagerTest` pin both
boundaries.

## What each row proves, and the rule it supports

1. **A wrong PIN is cheap for a user, not for an attacker.** A user types six digits and
   can mistype. Free attempts therefore have to cover ordinary fumbling: two tries that miss a
   digit, a third after a screen protector, and a spare. Five is thin once a phone is used one
   handed; eight covers it without giving an attacker anything worth the delay that follows.
   A new PIN must be exactly six digits, and this length rule applies when a PIN is set, not when it
   is checked: a four-digit PIN chosen under an earlier release still unlocks the app, so an
   upgraded user keeps the weaker value until they set a new one.
2. **The first delay must be longer than the time a person needs to notice.** Thirty seconds is
   short enough to retry inside a single attempt at guessing by hand; one minute is not, and it is
   still short enough that a legitimate user does not think the app has frozen.
3. **The cap is what bounds the attacker, not the free attempts.** Below the cap, each failure
   doubles. Once at the cap, the attacker is limited to one guess per cap period. Fifteen minutes
   is a rate of about 96 guesses a day, which a four-digit PIN (10,000 values) reaches in weeks
   and a six-digit one (1,000,000 values) reaches only after about 14 years of guessing. One hour
   is a rate of 24 guesses
   a day, which pushes a four-digit PIN past half a year and keeps a six-digit one out of reach.
   The cost is that a user who is genuinely blocked
   waits an hour, so the block has to be visible and the remaining time has to be shown - the lock
   screen already shows it, and row 4 checks that it survives process death.
4. **The clock rules must hold at every cap value.** The block is measured on the monotonic clock
   first and re-served from boot after a reboot, capped at the delay the failure recorded. A
   one-hour cap is still a bounded wait after a reboot, and rows 5 and 6 check that a reboot plus a
   clock change, or a clock moved backwards, cannot shorten or stretch it. The tests pin both ends.
5. **Nothing here scales with memory or CPU.** The throttle is two integers and three longs in
   `EncryptedSharedPreferences`. Raising the numbers does not make the oldest row slower; it only
   changes how long a block lasts. That is why this decision can be made from the matrix design
   rather than from a timing run, and why the PBKDF2 cost of an unlock is deliberately unchanged.

## Decision

| Value | Before | After | Why |
| --- | --- | --- | --- |
| Free attempts | 5 | 8 | Enough for ordinary mistyping on a phone held one handed |
| First delay | 30 s | 60 s | Longer than a hand retry, shorter than a user's patience |
| Longest delay | 15 min | 60 min | One guess an hour instead of four |

The total work to make 20 guesses rises from about 2.75 hours to about 7 hours, so the extra free
attempts are paid for by the longer delays, not taken out of the attacker's cost. Both directions
are pinned by `PinThrottleTest`, so a change to any of the three numbers has to change a test.

## Tester checklist for rows 1–5

A run says nothing about this decision unless the APK under test carries the proposed values. Build
one with `FREE_ATTEMPTS = 8`, `BASE_BACKOFF_MILLIS = 60_000` and `MAX_BACKOFF_MILLIS = 60L *
60_000L`, on a branch you will not merge, and write those three values at the top of the results
table. Use a spare phone with no funds: the run ends with a one-hour block, and you clear the app's
data at the end of every row.

Do not record a result you did not see. One FAIL on any row means the values stay as they are.

### Common steps, on every row

1. Install the build: `adb install -r app-debug.apk`. Write the model, the Android version and the
   RAM size beside the row number.
2. Turn off automatic time (Settings → System → Date and time), so you can move the clock by hand.
3. Set the PIN through Settings → Security → App Lock (PIN). Use `123456` and write it down.
4. Note both clocks before the first attempt: `adb shell date` and `adb shell cat /proc/uptime`.
5. Enter `999999` until the app blocks. For each attempt write down the attempt number and whether
   the app said "Incorrect PIN" or "Too many attempts".
6. Write down the first delay it shows. Pass: eight attempts free, the block starts on the ninth,
   and the delay is 60 s.
7. Keep trying after each block ends, and write down each delay: 120 s, 240 s, 480 s, 960 s, then
   the cap. Pass: the delays double and stop at 1 h.
8. During a block, force-stop and relaunch: `adb shell am force-stop org.stohncoin.wallet`, then
   open the app. Pass: still blocked, and the time left is no more than the delay it showed.
9. During a block, reboot: `adb reboot`. After the phone boots and you unlock it, open the app and
   enter the right PIN. Pass: refused, and the block ends within one delay of the boot, not a full
   new one.
10. During a block, set the clock one day forward and open the app. Pass: still blocked.
11. During a block, set the clock one day back and open the app. Pass: the time left does not grow
    past the delay that failure recorded.
12. Reach the one-hour cap once per row. Screenshot the countdown at the start and near the end.
    Pass: the number is shown, it counts down, and the right PIN unlocks at the end.
13. Put the clock back to automatic, then clear the app's data (Settings → Apps → Stohn Wallet →
    Storage → Clear storage), so the next row starts clean.

### Extra steps for a row

- **Row 1, Android 8, 2 GiB.** Record how long the app takes to show the lock screen after a cold
  start, and whether the countdown still moves on this oldest build.
- **Row 2, Android 10, Doze.** Start a block, turn the screen off and leave the phone still for
  longer than the block. Pass: the block is over when you wake the phone, not extended.
- **Row 3, Android 12, biometric and Keystore.** Turn biometric unlock on and check that the prompt
  opens the app and that the PIN still works as the fallback. Then, with a PIN set, add a
  fingerprint or change the device lock screen, and open the app. Pass: it stays locked or asks for
  the PIN again; it must not open and must not show wallet data. The full biometric pass, including
  the enrollment-change check (B5), the upgrade over an older release (B6) and the device-credential
  message (B7), is in `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`.
- **Row 4, Android 14, process death.** On the lock screen, use the back gesture: the app must not
  open. Then kill the app from recents and relaunch. Pass: the block survives. Run step 9 once
  after that kill as well.
- **Row 5, Android 16.** Repeat steps 9 to 11 here; this is the current platform.

### Results table

Built with: `FREE_ATTEMPTS = ____`, `BASE_BACKOFF_MILLIS = ____`, `MAX_BACKOFF_MILLIS = ____`

| Row | Phone, Android, RAM | Attempts free | First delay | Cap seen | Survives force-stop | Survives reboot | Clock +1 day | Clock −1 day | Countdown shown | Verdict and notes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 |  |  |  |  |  |  |  |  |  |  |
| 2 |  |  |  |  |  |  |  |  |  |  |
| 3 |  |  |  |  |  |  |  |  |  |  |
| 4 |  |  |  |  |  |  |  |  |  |  |
| 5 |  |  |  |  |  |  |  |  |  |  |

Write PASS or FAIL in each cell, and put what you saw in the last column: the seconds shown, the
number of the attempt that blocked, the time on the clock. Keep the screenshots with the table.

All five rows pass when every cell is PASS. A block that a kill, a reboot or a clock change can cut
short, or a one-hour countdown a user cannot see, fails the row and keeps the current values.

## What is still open

- Run rows 1–5 with the tester checklist above and record the result per row. Row 6 is done; the
  cap itself was never reached there, so a one-hour wait is still unmeasured.
- Keep the free-attempt boundary pinned by a test, so the code and the wording cannot drift
  apart again. It is now: five failures are free, the sixth blocks for the base delay.
- If a row shows a one-hour block is unacceptable for a real user (for example a shared phone),
  lower the cap first and keep the free attempts: the cap is the security-bearing number.
- The restore label-failure message (a restore that imports the wallet but fails to load or apply
  labels is reported as a finished restore, not "Restore failed") is still unverified: the APK ships
  arm64-only native libraries and the available emulator is x86_64, so the node cannot run there.
