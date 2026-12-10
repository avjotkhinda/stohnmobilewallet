# App-lock device-matrix review

The app-lock throttle (see `PinThrottle`) has three numbers that decide how hard a stolen phone is
to guess at: how many wrong PINs are free, the first delay after them, and the longest delay any
later failure can cause. `SECURITY.md` states that they are not raised without a review of the
device matrix. This page is that review, and it is the plan for raising them once the matrix has
run: until then the app keeps the conservative values (five free attempts, a thirty-second first
delay, a fifteen-minute cap).

## Status

This is a review of the matrix and of the code against it. It is **not** a run of the matrix: no
physical device was available for this change. The matrix itself (two physical arm64 devices across
Android 8 → 16, plus one emulator) is still an open item in `docs/ROADMAP.md`, so these values are
reviewed but not measured on hardware, and `SECURITY.md` keeps that as a known gap.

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

## What each row proves, and the rule it supports

1. **A wrong PIN is cheap for a user, not for an attacker.** A user types four to six digits and
   can mistype. Free attempts therefore have to cover ordinary fumbling: two tries that miss a
   digit, a third after a screen protector, and a spare. Five is thin once a phone is used one
   handed; eight covers it without giving an attacker anything worth the delay that follows.
2. **The first delay must be longer than the time a person needs to notice.** Thirty seconds is
   short enough to retry inside a single attempt at guessing by hand; one minute is not, and it is
   still short enough that a legitimate user does not think the app has frozen.
3. **The cap is what bounds the attacker, not the free attempts.** Below the cap, each failure
   doubles. Once at the cap, the attacker is limited to one guess per cap period. Fifteen minutes
   is a rate of about four guesses an hour, which a 4-digit PIN (10,000 values) reaches in months
   of continuous work. One hour is a rate of one guess an hour, which pushes the same PIN past a
   year and makes a 6-digit PIN out of reach. The cost is that a user who is genuinely blocked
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

## What is still open

- Run the six rows above and record, per row, that a block survives a kill, a reboot and a clock
  change, and that the wait at the one-hour cap is shown correctly. Until then these values are
  reviewed, not measured on a device.
- If a row shows a one-hour block is unacceptable for a real user (for example a shared phone),
  lower the cap first and keep the free attempts: the cap is the security-bearing number.
