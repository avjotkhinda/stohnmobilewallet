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
  amount as "no amount", so an invalid amount cannot enable a send.
- **NS-01 — RPC port hand-off.** `RuntimeBackend.reserveRpcPort()` now binds with
  `SO_REUSEADDR` and re-checks each candidate port after release, discarding a port that was
  claimed in the gap before Core binds. The remaining race is local only and is covered by the
  device checks R1–R5.
- **AUTH-03 — Legacy short PINs.** `AppAuthManager` now records `KEY_LEGACY_PIN` when a PIN
  shorter than the current six-digit floor unlocks the app, clears it when a new six-digit PIN
  is set, and exposes `hasLegacyPin()`. The detection is in place; the user-facing upgrade
  prompt and its on-device check are validation/device work.
- **NODE-02 — ENOSPC handling.** `NodeStorage.measure()` no longer aborts on an unreadable
  entry, and mode changes already stage chain directories before deleting them. Broader
  ENOSPC handling in sync and database writes is Core's domain and needs device validation.

## Code-addressed in the previous pass

- AUTH-02 (PIN throttle writes synchronous), MIG-01, BK-01, BK-02 (staging deletion results
  checked and logged), CLI-01 (descendant processes terminated on timeout), TX-02 (swallowed
  pending-send removal failures logged), TX-03 revised (send flow now warns instead of restarting
  Core mid-flight; Core still restarted on the passkey change path), ADDR-01 (address-book parser
  size and entry bounds).

## Validation-only gaps (not code-addressable here)

- **NS-02** — Verify RPC isolation on a physical device (R1–R7).
- **TX-01** — Real-node recovery scenarios N1–N12, including kill-around-broadcast timing.
- **MIG-02** — Ordered, idempotent migrations on a real device.
- **ADDR-02** — Address-book corruption and migration on a real device.
- **PAY-01 tests** — Unit tests for the strict URI cases (unknown schemes, duplicate amount
  params, invalid amounts, encoded separators, empty addresses, long labels, unsupported params,
  more than eight decimals) and the null-amount send gate.
- **NODE-01** — Storage accounting is a pre-check only; ENOSPC must be handled throughout sync.
- **APP-01, APP-02** — App-lock and biometric behaviour on physical hardware (L1–L10, B1–B9).
- **REL-01, REL-02** — Release provenance and reproducible-build verification on real runners.
- **AUTH-03 UI** — Prompt legacy users after unlock to upgrade to a six-digit PIN without a
  lockout risk.

None of these can be proven by a JVM unit test or by source review alone. They are tracked in
`docs/DEVICE_SECURITY_CHECKLIST.md` and `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`.
