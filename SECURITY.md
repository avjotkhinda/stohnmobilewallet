# Security status

Stohn Wallet is an experimental, pre-release Android full-node wallet prototype. It has not received an independent security audit and has not been validated on its target Android device. **Do not use it to store or transfer real funds or production wallet keys.**

## Controls present in the source

- Android app-data backup is disabled in the manifest.
- PRoot, its loader, native dependencies, and downloaded runtime artifacts have pinned SHA-256 values and are checked by the installer/runtime before use. The four PRoot library digests are computed once per process and reused by the launcher, keyed on path, size and modification time, so a replaced file is hashed again and the pin is still compared every time.
- Core RPC binds to `127.0.0.1` and uses Core's per-instance `.cookie` authentication. The app reads that cookie from its private data directory, and its client dials the `127.0.0.1` literal rather than `localhost`, so a hosts-file or resolver change cannot redirect a call that carries that cookie.
- Address-book labels are encrypted at rest with an Android Keystore key and live only in
  app-private storage (`filesDir/addressbook/labels.json`); they also travel inside the same
  password-encrypted backup container as `wallet.dat`. If the Keystore key is unavailable a save is
  refused: the app reports the failure and never falls back to plaintext or replaces the encrypted
  file.
- Payment integrity: the send screen funds one transaction, shows its fee, and the confirmation
  button signs and broadcasts that exact funded PSBT, so the displayed fee and recipient cannot
  drift from what is sent. A failed broadcast is not retried automatically, because Core may have
  accepted the first payment and lost the reply. A refusal Core spells out is shown as "Payment not
  sent" with its reason, except for "already in mempool" and "already in block chain": those say
  the transaction exists, so the app reports the payment as sent and leaves no pending record. A
  lost reply is different, so the app writes that send intent to its own
  preference key and reports the outcome as unknown, telling the user to check Transactions before
  sending again. The same warning is shown on the wallet home, so leaving the send screen does
  not hide a payment that may already be on its way. The whole cause chain is checked, so a lost
  reply wrapped in another error is still reported as unknown, and a failure after the broadcast cannot undo or mislabel it. The send
  intent is written to disk before the broadcast, so a process death during the RPC still leaves
  the payment visible. The node controller itself refuses another send while a record is
  unresolved, not only the screen's button, and asks the wallet whether it lists the payment
  first. One lock covers the pending check, the record, the broadcast and the settlement, so two
  callers cannot both pass an empty pending list. The record names the txid of the funded
  transaction, computed from its bytes before the broadcast, and only that exact transaction
  settles it; a record from an older build falls back to address and amount, and never to a
  transaction older than the record. If the stored record cannot be read at all, every send is
  refused and the screen says so, because the damaged record may describe a payment with an
  unknown outcome. A record that cannot be read at all has a way out that keeps that rule: the
  screen says the record is damaged, the user checks Transactions, and a confirmation clears it only
  after the wallet answers once more; the damaged text is kept under its own key instead of being
  deleted. The record stays until the wallet lists a matching transaction or the user confirms
  Transactions has no such payment. That confirmation names one payment's amount and address,
  asks the wallet once more, and clears only that record, and only when the node answers; a check
  that fails leaves every record and the warning in place. It
  survives a restart, so closing the screen cannot turn a payment that may exist into a payment
  the user has forgotten. A record the wallet never lists is retired 24 hours after the attempt,
  so one unknown payment cannot block sending forever; the screen states that window. The wait is
  measured against the monotonic clock, so moving the device clock forward does not retire a record
  early. A retired record is not deleted: the send screen still names its amount and address, says
  the payment may be on its way, and keeps that notice until the user dismisses it.
- App lock: the PIN is stored only as a salted PBKDF2-HMAC-SHA256 verifier (210k iterations, 16-byte
  random salt) inside `EncryptedSharedPreferences`; the old unsalted digest is still accepted but is
  rewritten on the first correct entry. Failed attempts are throttled with an exponential backoff
  after five failures, persisted across restarts, and measured against the monotonic clock as well
  as the wall clock, so winding the device clock forward or backward does not shorten a lockout.
  After a reboot the monotonic clock restarts, so the block is re-served from boot: uptime counts
  towards it regardless of what the wall clock says, which means rebooting and then moving the
  clock cannot cut a lockout short. The re-served block is capped at the delay the failure
  recorded, so a clock moved backwards cannot stretch it either. A reboot is recorded when it is
  first seen, so the pre-reboot elapsed deadline is never trusted again - not even once today's
  uptime passes the old anchor, which would otherwise re-arm the block part-way through being
  served and make one reboot cost two lockouts. The cost is that a reboot during a block makes the
  user wait out that block again (at most fifteen minutes). The delays start at thirty seconds and
  double to a fifteen-minute cap; `docs/APP_LOCK_DEVICE_MATRIX.md` is the plan for raising them.
  Biometric unlock cannot be enabled unless a PIN backs it (clearing the PIN clears biometric too).
- The lock gates cold start and every return from background after a configurable grace period
  (immediately / 30 seconds by default / 2 minutes), so a pocketed phone re-locks while a short trip
  into the biometric prompt, scanner or file picker does not bounce the user back to the lock.
  `FLAG_SECURE` is set on the activity, and the node-service notification is `VISIBILITY_SECRET`
  with a coarse public version, so neither wallet content nor node state leaks into screenshots,
  the recents thumbnail or the lock-screen shade.
- Runtime pins are not merely documented: `RuntimeBackendFactory` selects the native backend only
  when both native binaries match their `RuntimeManifest` pins, and a malformed or mismatched pin is
  a hard failure rather than a quiet fallback. The highest accepted manifest version is written
  beside the staged document and renamed into place, so a crash mid-write cannot leave a short mark
  that would refuse every later update.
- The wallet tool runs as a child process with a 120-second timeout, and both of its output streams
  are drained to the end but kept only up to 1 MiB each. A tool that prints without end is marked
  `[output truncated at …]` instead of growing the heap.
- Wallet encryption and locking are available through Stohn Core.

## Passkeys and passwords in memory

The wallet passkey and the backup password cross the app as a caller-owned `CharArray` and are
wiped as soon as their one use is over: the send path unlocks Core, sends and re-locks; the backup
path derives a key and drops the bytes; every UI path fills its array with NULs in a `finally`.
The scrypt KDF and `PinHasher` encode the characters straight to UTF-8 bytes instead of building a
`String`, through one shared helper (`Utf8Chars`), so those derivation paths add no further
immutable copy. This is depth, not protection: the `String` that Compose's text field hands over is
still the master copy of a typed passkey or PIN, it cannot be wiped, and it lives as long as the
field holds it. The helper only stops the derivations from making the count of unwipeable copies
worse, and keeps the malformed-input rule identical on both paths, so records and backup containers
written by earlier releases still derive the same bytes. After copying the bytes out, the helper
wipes the encoder's own intermediate buffer, so that second copy does not sit in the heap until the
collector happens to reclaim it.

Some boundaries unavoidably hold a `String`, and they are listed here rather than left to be
rediscovered:

- **Text input.** Compose's text fields take and return `String`, so a passkey being typed exists
  as an immutable `String` in composition state until it is cleared. The send screen keeps it in a
  plain `remember` (never `rememberSaveable`, which would persist it into the activity's saved-state
  bundle) and empties it on send, cancel and dismissal; the backup screen empties its password
  after every export, restore or verification.
- **The app-lock PIN.** `PinHasher` takes a `CharArray` and never holds the PIN as text: the
  PBKDF2 record, the legacy SHA-256 digest and the constant-time comparison all work from that
  array, which `AppAuthManager` converts once per attempt and wipes afterwards. The `String` that
  `submitPin`/`setPin` receive is the lock screen's text-field value, and the one copy that cannot
  be avoided while the user is typing. The send screen drops its `String` as soon as the writable
  copy exists, before the RPC starts; the backup password stays in composition until a restore is
  confirmed, because the confirmation dialog re-uses it without asking again.
- **JSON-RPC parameters.** `org.json` accepts only `String`, so `WalletRpc.unlock`,
  `encrypt` and `changePassphrase` each pass `String(passphrase)` into the request. Core's RPC
  protocol has no binary-safe alternative, so this copy is required for the operation to happen.
- **The request body.** `LocalRpc` serialises the request to JSON text and then to UTF-8 bytes, so
  the passkey also exists inside that body `String` and its byte array for the duration of the
  call.

What the client reads back is bounded: an RPC cookie over 4 KiB is refused before it is read, and a
response over 8 MiB is refused rather than buffered, so a wedged or replaced node on loopback cannot
set how much memory the app spends per call.

None of those copies can be wiped: a `String` is immutable and survives until the garbage
collector reclaims it, and the request body is owned by the HTTP client. The mitigation is to keep
them short-lived and few - no call site derives a passkey by keeping its own `String` around, and
repeated operations re-use the caller's mutable array rather than re-reading the UI `String`. A
process that is already compromised, or a memory dump taken before collection, defeats this; it is
depth in front of a local attacker with code execution, not a guarantee against one.

These controls address specific risks; they do not establish that the app or its build process is secure. In particular, app sandbox protections do not protect wallet files from a compromised or rooted device, and wallet encryption depends on the user choosing and protecting a strong passphrase.

## Lost device, forgotten PIN, wipe policy

There is deliberately no remote wipe and no in-app "wipe after N failed attempts" button: anything
reachable over the network is also reachable by an attacker, and the wallet has no server to phone
home to. The supported responses are local:

- **Forgot the PIN:** clear the app's data (Android Settings → Apps → Stohn Wallet → Storage →
  Clear storage) or uninstall the app, then restore the encrypted backup with the backup
  passphrase. The PIN protects local access only; it is not a wallet passphrase and it cannot
  recover funds.
- **Lost or stolen device:** the throttle allows five free attempts and then caps an attacker at
  one attempt per fifteen minutes, about 96 guesses a day. A six-digit PIN has 1,000,000 values, so
  that rate needs about 14 years to find it on average and about 29 years at worst. The verifier
  itself lives in `EncryptedSharedPreferences` under an Android
  Keystore key, so copying the preference file off a non-rooted device yields nothing usable.
  Re-importing the backup from a fresh install is the recovery path; consider the device's own
  remote-wipe facility for the hardware. A PIN set by an earlier release, when the app accepted
  four digits, still unlocks the app: the six-digit floor applies when a PIN is set, never when it
  is checked, so such a PIN keeps its weaker strength (about 52 days on average at this rate)
  until the user sets a new one.
- **Selling or recycling the device:** clear the app's data first. This removes the PIN verifier,
  the address book and the wallet files together, and nothing about the on-chain funds changes —
  they remain recoverable from the backup.

Documented here as the M0 decision: without a remote channel there is no code path to implement a
wipe-after-N, and adding one would weaken the offline threat model above.

## Backup container

Backups are a single self-describing file that never leaves app-private storage except when the user
shares it deliberately:

- The payload is `wallet.dat` plus the address book, and only those. `BackupManifest` walks the
  archive on restore and refuses any entry outside a three-name allowlist, so a crafted container
  cannot plant a file somewhere else in app storage.
- Every entry is read against its size limit while it streams, not after it is buffered. A
  `labels.json` past 1 MiB is refused before the extra bytes are held in memory, so a crafted
  archive cannot decide how much a restore allocates.
- Encryption is AES-GCM with a 128-bit tag. Format v3 derives the key with scrypt at N=2^16, so
  each guess costs 64 MiB of memory on top of a 16-byte random salt. Format v2 (32 MiB, N=2^15)
  stays readable so backups from the previous release keep restoring, and the legacy v1 path
  (PBKDF2-HMAC-SHA256, 600k iterations) stays readable too so no backup is bricked. A v1 container
  is held to its own GCM tag: a flipped bit or a cut-off tag is refused, and the test for that was
  added after the audit found the path untested. `Scrypt` clears its password bytes, its PBKDF2
  block buffer and each ROMix and Salsa stage as it finishes with them, so a derivation does not
  leave key material for the collector to reclaim.
- Migration is explicit rather than silent, and it is reachable: `BackupCrypto.containerVersion`
  reads the format without the passphrase and `needsMigration` says whether a file is older than
  v3. Test Backup reports the format of the file it just checked, and for an older file it offers
  **Save Upgraded Copy**, which calls `WalletBackupVerifier.upgrade` → `BackupCrypto.migrateToLatest`:
  the checked file is re-encrypted under the same passphrase as v3 and written where the user
  chooses, while the file they picked is left unchanged. A wrong passphrase fails before the new
  file is touched. Every export the app makes is already v3, so a re-export also upgrades the cost.
- A chunked header names its own KDF parameters, so they are hostile input. Only the profile of the
  container's own version is accepted (v3: N=2^16; v2: N=2^15; r=8, p=1 in both), the magic and the
  version byte must agree, and `Scrypt` refuses any parameter set above a 128 MiB budget before
  allocating, so a crafted backup cannot choose the work a restore does before the passphrase is
  checked.
- The stream is chunked, each chunk bound to the header and its own index as additional
  authenticated data, and the file ends with an explicit terminal chunk. Truncating or reordering
  a container therefore fails authentication rather than yielding a shorter wallet.
- Writes are atomic: the container is built beside the destination and moved into place, so an
  interrupted backup cannot replace a good one with a partial file.
- `scripts/verify-restore-path.sh` runs in CI and fails if the restore path stops matching the
  migration script, so the two cannot drift apart silently.
- A restore that imports the wallet but cannot open it in Core is reported as a finished restore,
  not as a failure: the wallet file is already on disk, so retrying the restore would be refused
  and the user would be told a restore failed when it did not. The same rule applies when the
  address-book labels cannot be re-applied. In both cases the user is told what is missing
  ("Wallet restored, but the app could not open it." or "Wallet restored. Your saved address
  labels could not be restored.") rather than that the restore failed.

The backup passphrase is the only thing protecting a written backup. It is never stored, never
recoverable in-app, and losing it means losing the backup.

## Known gaps

The controls above describe what the source does, not what has been proven. The open items are:

- No independent security review, and no on-device validation of the runtime, backup or app lock.
- Legacy unsalted PIN verifiers are still readable for compatibility until release 0.35: releases up to
  0.34 accept and migrate them on the next correct entry, and from 0.35 a legacy record is refused
  and reported as unset, so the user sets a fresh PIN. Tracked by `LEGACY_PIN_DEADLINE_VERSION`
  in `AppAuthManager`.
- App lock uses five free attempts then exponential backoff from thirty seconds capped at
  fifteen minutes. `docs/APP_LOCK_DEVICE_MATRIX.md` is the plan for raising those values once the
  on-device matrix has run; they are pinned by `PinThrottle` tests.
- Backup scrypt uses N=2^16 (64 MiB) in v3, and a v2 container keeps its 32 MiB cost until it is migrated. The 64 MiB derivation is the largest allocation the app makes, and its cost on a low-memory phone has not been measured, because no device is available here.
- No instrumented or device tests, so unlock, send and restore are exercised only by unit tests
  against fakes.
- The runtime update path (`RuntimeManifestTransport` plus `SignedRuntimeManifest`) is live:
  `RELEASE_PUBLIC_KEY` is published and `MANIFEST_URL` points at a signed v2 manifest, so a newer
  document is fetched, verified and staged on first run. The pins in force are still the ones
  compiled into the APK until that document applies.
- `RuntimeInstaller` still fetches the Debian rootfs even when the native backend would be chosen,
  and the bionic `stohncoind` build has not been produced, so PRoot remains the only live path.
- A rooted or compromised device defeats the app lock at runtime; the PIN is a local access
  control, not a defence against a hostile OS.
- Biometric unlock gates a Keystore-backed AES key via a CryptoObject: the prompt carries a cipher
  over that key, and access is granted only when the cipher the prompt returns completes an
  operation, which the Keystore allows only after a strong biometric authenticated it. A bypassed
  callback has no usable cipher. If the cipher still cannot complete after the prompt reports
  success, the app turns biometric unlock off, deletes the key and asks the user to set it up
  again. The PIN verifier in EncryptedSharedPreferences under a Keystore key remains the access
  control; on a compromised device the lock is defeated regardless.
  Supersedes the earlier advisory-only note and the dismissal of CodeQL alert #1. This path is
  compile-tested and JVM-tested only, not run on a device; `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`
  lists the open on-device checks (enrollment-change invalidation, upgrade from an older release,
  the device-credential message, normal unlock).
- See `docs/ROADMAP.md` for the full open-work list.

## Plaintext key export

The app never asks Stohn Core for an unencrypted key, seed, or `dumpwallet` file:

- The wallet tool is invoked only through an allowlist (`info`, `dump`, `createfromdump`) in
  `runtime/KeyExportGuard`, so `dumpwallet` cannot be reached from app code. The record `dump`
  used for migration carries encrypted key records, and its workspace is deleted afterwards.
- Every Core RPC call passes the same guard, which rejects `dumpwallet`, `dumpprivkey`,
  `dumphdinfo`, `dumpmasterprivkey` and `dumpmasterkey` before a request is sent.
- `scripts/verify-wallet-migration.sh` uses the same record `dump` and keeps its output in a
  temporary directory that the script removes on exit. `scripts/verify-restore-path.sh` runs
  in CI and fails when the restore path stops matching that script.

The rule is exercised by `KeyExportGuardTest`: a backup or migration copies only the encrypted
`wallet.dat`, so no code path can write plaintext key material into app storage.

## Release blockers

Before a release is recommended for real funds, the project needs an independent security review, a successful Android build and testing on supported physical devices, and verified repository and release-signing access controls. Source code and CI checks alone cannot enforce GitHub branch protection, require independent reviewers, or protect an offline signing key; those controls must be configured and verified by repository maintainers.

## Repository controls

Two controls live outside the source, because they are settings on GitHub rather than code on a
branch. Neither can be turned on by a commit, so both are listed here rather than left assumed:

- **Branch protection (F-10).** `main` must merge only a reviewed pull request that passed CI.
  `tools/verify-repository-controls.sh` reads the protection of `main` from the API and reports each
  missing setting, accepting either a classic protection rule or a ruleset. It fails while a review
  requirement, a code-owner review, stale-approval dismissal, the required checks, conversation
  resolution, a force-push block, a deletion block or the admin binding is missing.
  `.github/CODEOWNERS` names the security-sensitive paths, so "Require review from Code Owners"
  means something, and `.github/workflows/repository-controls.yml` runs the check weekly so a
  setting that is later switched off shows up instead of staying invisible.
- **Signed commits (F-11).** Every commit on `main` must carry a signature GitHub verifies, so a
  rewritten or injected commit cannot pass as one of ours. The release job pushes its own record
  commit, so that commit is signed with `STOHN_COMMIT_SIGNING_KEY`, checked with `git verify-commit`
  before the push, and the job asks the API before building whether the push can land at all. A
  main that requires pull requests blocks that push, and the job says so rather than failing after
  the build.
- **Code scanning.** `.github/workflows/codeql.yml` runs CodeQL weekly (Tuesdays), on every push to
  `main`, on every pull request to `main`, and on demand. It builds the Android app and uploads the
  results; findings do not fail the run, they are recorded in the repository's **Security** tab,
  which is where a new one is read.

`docs/REPOSITORY_CONTROLS.md` lists the exact settings a maintainer has to change, the three status
checks to require, and the key-registration steps. Until those settings are on, the weekly check is
red; that is the finding, not a broken workflow.

## Reporting

Please do not publish exploitable wallet vulnerabilities as public issues. Contact the project maintainers privately with a concise description, affected version or commit, and reproduction steps. No formal security response SLA is currently established.
