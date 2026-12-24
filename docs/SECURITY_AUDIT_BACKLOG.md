# Security audit backlog

This page tracks the combined security audit
(`Stohn_Mobile_Wallet_Combined_Security_Audit_2026-12-23.pdf`) against `main`. Each item names
what was done in code and what still needs a device or a test to prove.

## Code-addressed in this pass

- **PAY-01 — Payment URI strict validation.** `Amounts.parseUri()` now rejects malformed
  parameters: every parameter must be `key=value`, keys are limited to `amount` and `label`,
  no key may repeat, unknown parameters are refused, and decoded labels may not contain URI
  separators or control characters. Field-level failures (bad amount, bad label) still drop only
  that field, so a bad field costs the field and not the address. Callers already treat a null
  amount as "no amount", so an invalid amount cannot enable a send. Covered by `AmountsTest`
  (strict validation cases and the null-amount send gate).
- **NS-01 — RPC port hand-off.** `RuntimeBackend.reserveRpcPort()` now binds with
  `SO_REUSEADDR` and re-checks each candidate port after release, discarding a port that was
  claimed in the gap before Core binds. The remaining race is local only and is covered by the
  device checks R1–R5.
- **AUTH-03 — Legacy short PINs.** `AppAuthManager` records `KEY_LEGACY_PIN` when a short PIN
  unlocks the app, clears it when a six-digit PIN is set, and exposes `hasLegacyPin()`. Because
  the stored PBKDF2 record has no PIN length, `KEY_PIN_CHECKED` records when a PIN is set or
  checked under the six-digit rule; `hasUnverifiedPin()` covers an upgraded PIN after a
  biometric-only unlock. The `StohnWalletScreen` shows **Upgrade your PIN** for a known short PIN
  and **Review your PIN** for an unchecked one; the old PIN keeps working, so there is no lockout
  risk. Unit tests cover the flag and review lifecycle. **Still needs device validation:**
  L11–L15 in `docs/DEVICE_SECURITY_CHECKLIST.md`:
  - L11: install the current build over an older build with a four-digit PIN, without clearing
    data; the four-digit PIN must unlock and the prompt must not show before unlock.
  - L12: prompt text, **Later**/Back/outside dismissal, `FLAG_SECURE` while open, and return after
    a new unlock, rotation or process restart.
  - L13: **Upgrade now** opens the **Change App Lock PIN** dialog directly; the current legacy
    PIN is required; wrong current PIN hits the throttle; new PIN must be six digits and match;
    the old four-digit PIN is then refused and the prompt stays gone.
  - L14: legacy PIN throttle, force-stop and reboot behaviour still hold on the upgraded build.
  - L15: biometric-only unlock after upgrade. An unchecked upgraded PIN shows **Review your
    PIN**; after a PIN unlock, a short PIN shows **Upgrade your PIN** and a six-digit PIN shows
    no prompt. Changing to six digits clears the prompt, and the next biometric-only unlock shows
    no review prompt.
- **NODE-02 — ENOSPC handling.** `NodeStorage.measure()` no longer aborts on an unreadable
  entry; mode changes stage chain directories before deleting them and abort the mode switch
  (preserving the chain and wallet) when a delete or the mode write fails; sync surfaces a
  storage-full or database-write failure as an error state instead of retrying. The same detection
  covers wallet and send-path writes during sync: payment checks, receiving-address creation, fee
  estimates, signing and broadcast, pending-send records, passkey changes and payment-notification
  state report the failure without rewriting wallet data or saved records. Unit tests use fake RPC
  failures and Robolectric preferences; they do not force real Core, SQLite or Android storage to
  fail. **Still needs device validation:** S1–S11 in `docs/DEVICE_SECURITY_CHECKLIST.md`:
  - S1: real chain size and free-space values, including an unreadable entry and the `0 B`
    fallback when `StatFs` fails.
  - S2/S3: disk full during sync and at node start or runtime install; capture the exact Core
    error wording and confirm the app shows ERROR instead of staying SYNCING or retrying.
  - S4/S5: wallet writes and the send path under full disk; confirm old passkey, saved addresses,
    labels and pending records stay intact and no payment is hidden or duplicated.
  - S6: payment check and notification state under full disk, plus a payment that arrives during
    the first sync and appears once after READY.
  - S7/S8: prune-mode switch under low space and startup cleanup of an interrupted reset.
  - S9: settings and network writes under full disk, including a failed preference commit.
  - S10: backup export, verification, restore, upgrade and wallet import under full disk.
  - S11: recovery after freeing space; the ERROR stays until stop/restart and sync resumes.
  Settings writes for inbound peers, custom peers, payment notifications and network switches
  check the commit result, report a failure, keep the old setting and leave a running node on its
  old network; those failure paths are tested with a failing preference store, not real storage.
  Review findings addressed in code: storage detection now also recognises ErrnoException and
  ENOSPC/EDQUOT errno values in addition to message text; freeBytes() logs the failure instead of
  silently returning 0; the remaining items are device-only limits (startup output is quoted as the
  last 1,500 characters; sync reports storage when a status or wallet RPC fails or when a recorded
  failure exists, and forceStorageFailureForDebug covers a Core that keeps answering status while
  chain writes fail; prune mode-save and chain-delete failure paths are covered by JVM tests in
  NodeControllerPruneModeTest and NodeControllerDebugHookTest).

## Code-addressed in the previous pass

- AUTH-02 (PIN throttle writes synchronous), MIG-01, BK-01, BK-02 (staging deletion results
  checked and logged), CLI-01 (descendant processes terminated on timeout), TX-02 (swallowed
  pending-send removal failures logged), TX-03 revised (send flow now warns instead of restarting
  Core mid-flight; Core still restarted on the passkey change path), ADDR-01 (address-book parser
  size and entry bounds).

## Validation-only gaps (not code-addressable here)

- **AUTH-03** — Legacy-PIN upgrade prompt and related security checks on a physical device
  (L11–L15), including the biometric-only review prompt in L15.
- **NODE-02** — ENOSPC and sync recovery on a physical device (S1–S11), including real Core
  error wording, disk-full sync detection, settings write failures and backup/import failures.
- **NS-02** — Verify RPC isolation on a physical device (R1–R7).
- **TX-01** — Real-node recovery scenarios N1–N12, including kill-around-broadcast timing.
- **MIG-02** — Ordered, idempotent migrations on a real device.
- **ADDR-02** — Address-book corruption and migration on a real device.
- **APP-01, APP-02** — App-lock and biometric behaviour on physical hardware (L1–L10, B1–B9).
- **REL-01, REL-02** — Release provenance and reproducible-build verification on real runners.

None of these can be proven by a JVM unit test or by source review alone. They are tracked in
`docs/DEVICE_SECURITY_CHECKLIST.md` and `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`.
