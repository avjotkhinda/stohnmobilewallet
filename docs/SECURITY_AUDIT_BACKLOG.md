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

## Deep security audit (27 Dec 2026)

Source: `Stohn_Mobile_Wallet_Deep_Security_Audit_2026-12-27.pdf`. Items AUD-09 through AUD-15.

- **AUD-09 — Wallet setup cancellation and guided security steps.** Review required, not a
  confirmed vulnerability. Code: guided setup steps (name, backup, passkey, app lock) run in a
  fixed order; `BackHandler` and `advance()` ignore presses while `working`; the completion screen
  now names each step as done or skipped, shows the backup as "Saved and verified",
  "Saved, not verified", or "Skipped", and warns when no backup was saved and when no passkey
  was set (`SendingNeedsPasskeyNote`). Covered by `WalletSetupStepOrderTest` and
  `WalletSetupCompletionScreenTest`. **Still needs:**
  tests for process recreation, back navigation, cancellation and state restoration at every setup
  step on a device, plus a physical-device run of the legacy-PIN and biometric checks (L11–L15).
- **AUD-10 — Backup saved does not mean backup verified.** Code: the setup backup step labels a
  saved backup "Backup saved, not verified" and points to Test Backup; Test Backup already
  reopens, decrypts and validates the container and, with the node running, asks Stohn Core to open
  the wallet, without touching the live wallet; `BackupVerification` distinguishes saved from
  verified and reports `coreChecked`. **Done in code:** the setup backup step offers an optional
  **Verify backup** button right after a save, which reopens the exported file, decrypts and
  unpacks it (and asks Core when the node is running) without touching the live wallet. After it
  succeeds, the backup step and completion screen show "Saved and verified"; without verification
  they show "Saved, not verified", and skipping shows "Skipped". The verification helper uses the
  centralized staging file name, removes it in `finally`, and wipes its password array on success
  and failure. Covered by `WalletSetupVerifyBackupTest` (including cleanup and password wiping),
  `WalletSetupCompletionScreenTest`, and `WalletSetupFlowTest`.
  **Still needs:** device runs for picker URI permission loss, provider errors, backgrounding,
  cancellation, process death, N12 and S10.
- **AUD-11 — Backup staging cleanup needs physical-device testing.** Code: staging uses fixed
  cache prefixes (`stohn-backup-staging-`, `stohn-restore-`, `stohn-verify-`,
  `stohn-backup-verify-`, `backup-verify`); `BackupStagingCleanup.purge` runs at cold start,
  refuses symlinks, reports deletion failures to logging in `MainActivity`, and is covered by
  `BackupStagingCleanupTest` including the exact verification filename, a symlink target and a
  failed delete. **Still needs:** device runs N12 (success, handled failure, force-stop, reboot)
  and S10, inspecting `cache` for leftover staging or plaintext wallet files.
- **AUD-12 — Ambiguous payment handling is conservative but recovery-sensitive.** Code: sends are
  serialized; a pending record is written before broadcast; ambiguous broadcasts are not retried;
  reconciliation uses the funded transaction's txid; records settle on conflicted or abandoned;
  damaged records are kept under their own key and cleared only after the wallet answers again;
  unresolved records block new sends at the controller level. Covered by `PendingSendTest`,
  `PendingSendGateTest`, `WalletHomePendingSendTest`, `ActivityPageTest`. **Still needs:** device
  scenarios N1–N12 (accepted-but-timeout broadcasts, process death before and after broadcast,
  node restart, wallet rescan, conflicting observations, manual resolution) proving no duplicate
  payment and no silently discarded broadcast.
- **AUD-13 — Runtime manifest trust chain needs independent verification.** Code: `SignedRuntimeManifest`
  verifies the ECDSA P-256 signature before parsing, applies size and field limits, checks HTTPS URL
  form, hashes and a version high-water guard; `RuntimeManifestTransport` re-checks HTTPS on every
  redirect and bounds the body; `RuntimeInstaller.downloadVerified` now uses the same manual
  redirect loop and shared URL policy (HTTPS, host, no credentials or fragment, three-hop cap);
  `RuntimeBackendFactory` hard-fails on a malformed or mismatched pin. Covered by
  `SignedRuntimeManifestTest`, `RuntimeManifestTransportTest` and `RuntimeInstallerRedirectTest`.
  **Still needs:** end-to-end tests for emergency replacement when the trusted signing key is
  compromised (rollback attempts, staged manifests, old-key rejection, interrupted updates) and an
  independent review of the trust chain and URL parsing.
- **AUD-14 — Backup KDF performance not validated on target hardware.** Code: v3 uses scrypt
  N=2^16 (about 64 MiB) with chunked AES-GCM; `BackupHeapFootprintTest` measures 83–90 MiB peak
  and about one second per phase in a fixed 128 MiB SerialGC JVM. **Still needs:** benchmarks on
  representative older and low-memory phones, plus tests for cancellation, backgrounding, memory
  pressure and failure during large backup encryption and restore.
- **AUD-15 — Release and runtime signing are separate trust boundaries.** Code: app signing
  certificate, Ed25519 release-checksum key and ECDSA runtime-manifest key are separate; release
  permissions are scoped to the release job; the workflow checks the certificate against the
  recorded baseline; checksums are signed and verified.   **Still needs:** separate owners, storage,
  rotation and revocation procedures for each key, plus review of runner-temp cleanup and incident
  procedures; release-signing success does not prove runtime-manifest signing safety.

## Deep security audit (28 Dec 2026)

Source: `Stohn_Mobile_Wallet_Deep_Security_Audit_2026-12-28.pdf`. Items NEW-AUD-16 through NEW-AUD-18.

- **NEW-AUD-16 — Verification temp filename not in cleanup allowlist.** Fixed: the shared
  `BackupStagingCleanup.verificationStagingFile` helper now generates every verification copy
  with the `stohn-backup-verify-` prefix, the prefix is in the cleanup allowlist, both setup and
  Settings verification use the helper, and cleanup failure is logged in `MainActivity`. Covered
  by `BackupStagingCleanupTest` (exact verification filename) and `WalletSetupVerifyBackupTest`.
  **Still needs:** device validation after force-stop and reboot (N12).
- **NEW-AUD-17 — Runtime archive downloader follows redirects automatically.** Fixed:
  `RuntimeInstaller.downloadVerified` now disables platform redirect following, follows at most
  `RuntimeManifestTransport.MAX_REDIRECTS` hops, validates every destination before connecting
  with `RuntimeManifestTransport.isAllowedDownloadUrl` (HTTPS, host, no credentials or fragment),
  and still checks the pinned SHA-256 after download. Covered by `RuntimeInstallerRedirectTest`
  for HTTPS-to-HTTP, multi-hop, loops, malformed destinations, credentials/fragments and wrong
  hashes. **Still needs:** independent review of the runtime trust chain (AUD-13).
- **NEW-AUD-18 — Fee-bump path lacks visible pending-intent parity.** Fixed: `sendFeeBump` now
  shares `sendMutex`, reads the original payment details, finalizes the replacement, and commits a
  `PendingSend` with both `txid` (replacement) and `replacesTxid` (original) before broadcast.
  The write atomically replaces any pending record for the original. Definite success, refusal
  or already-known broadcast settles the record; an ambiguous result, cancellation or process
  death keeps it and blocks other sends. Reconciliation settles when Core reports the replacement
  or marks the original conflicted/abandoned after a restart or reorg. Covered by
  `FeeBumpPendingParityTest`, `PendingSendTest` and `NodeControllerLockTest`. **Still needs:**
  disposable-node failure injection for accepted-but-timeout, process death around broadcast and
  reorg (N5/N6).

## Latest audit fixes (29 Dec 2026)

- **Network race — Core lifecycle changes could interleave with wallet work.** Fixed: network
  switches, custom-peer restarts, inbound-peer restarts, prune-mode changes and sends now take
  `sendMutex` before `walletMutex`; wallet operations capture the active network and wallet together
  under `scopeLock`, so a switch cannot change scope mid-operation; a restore refuses when the
  active network changed after the backup was selected. `applyPruneMode` now joins the same lock
  order before it stops Core, clears the chain, saves the mode and restarts. Covered by
  `NodeControllerNetworkTest` (mainnet and testnet peer restarts wait, network switch waits),
  `NodeControllerPruneModeTest` (prune-mode change waits), `ReceiveAddressRestoreTest` (wrong
  network refused, matching network succeeds) and `NodeControllerLockTest`. **Still needs:** device
  checks S7/S9 and R1–R7 for real Core and storage behaviour.
- **Low — A failed legacy pending-send owner write could crash the Send screen.** Fixed:
  `PendingSendStore.ownsLegacy` still fails closed when the owner key commit fails: the legacy
  record stays unclaimed and the store throws `PendingSendWriteException`. `NodeController` records
  the storage failure and returns safe defaults for the non-suspending pending reads; the Send
  screen catches pending load, clear, resolve and retired-dismiss failures and shows a **Payment
  record error** card instead of crashing. Covered by `NodeControllerStorageFailureTest`,
  `SendPageTest`, `PendingSendGateTest` and `PendingSendTest`. **Still needs:** device check S5 for
  real storage failure.
- **Low — Preference and settings writes could report success after a failed commit.** Fixed:
  app-lock PIN, biometric, clear-PIN, re-lock grace, inbound-peer, custom-peer,
  payment-notification, privacy and network writes check `commit()`, report failure, keep the old
  value and leave a running node on its old network. Covered by `AppAuthManagerStoreUnavailableTest`,
  `SecuritySettingsDialogsTest`, `NodeControllerStorageFailureTest`,
  `SettingsPaymentNotificationsTest` and `NodeControllerNetworkTest`. **Still needs:** device check
  S9 on real storage.
- **Low — Backup and verification cleanup could leave temporary files, and early validation
  failures did not wipe password arrays.** Fixed: verification uses the shared
  `stohn-backup-verify-` prefix and helper; the cleanup allowlist covers backup, restore,
  verification and import staging plus hidden `BackupCrypto` temporary files and stale Core wallet
  snapshots and wallet-tool workspaces; cleanup deletion failures are logged; password arrays are
  wiped in `finally` and on validation failures; a restore whose restored wallet cannot be opened
  keeps the previous active wallet and reports a finished restore. Covered by
  `BackupStagingCleanupTest`, `WalletSetupVerifyBackupTest`, `WalletBackupManagerTest` and
  `ReceiveAddressRestoreTest`. **Still needs:** device runs N12 and S10 for leftover files and
  failed deletes.
- **Low — A failed lock confirmation could leave Core running with an unlocked wallet.** Fixed: a
  failed lock confirmation after a passkey change throws `WalletLockException` and restarts Core so
  the wallet opens locked; a send whose lock cannot be confirmed reports the txid and keeps a
  visible lock warning. Covered by `NodeControllerLockTest`. **Still needs:** device check L10 and
  real Core lock confirmation timing.

New tests added in this pass: `NodeControllerNetworkTest.setTestnetPeerWaitsForWalletOperationToFinish`,
`NodeControllerPruneModeTest.applyPruneMode waits for a wallet operation to finish`,
`ReceiveAddressRestoreTest.restore succeeds when the active network still matches the expected network`,
`NodeControllerStorageFailureTest.a failed legacy pending owner write reports storage without crashing pending reads`,
and `SendPageTest.a failed pending owner write shows a storage error instead of crashing`.

Remaining device checks for this pass: S5 (send path and pending record under full disk), S7/S9
(prune mode and settings/network writes), N12/S10 (temporary file cleanup and backup/restore/import
under full disk), L10 (passkey change locks the wallet), and R1–R7 (RPC/P2P isolation). The full
device list remains R1–R7, L1–L15, N1–N13, and S1–S11 in
`docs/DEVICE_SECURITY_CHECKLIST.md`.
