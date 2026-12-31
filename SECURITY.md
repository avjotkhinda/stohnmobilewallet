# Security status

Stohn Wallet is an experimental, pre-release Android full-node wallet prototype. It has not received an independent security audit and has not been validated on its target Android device. **Do not use it to store or transfer real funds or production wallet keys.**

## Controls present in the source

- Android app-data backup is disabled in the manifest.
- PRoot, its loader, native dependencies, and downloaded runtime artifacts have pinned SHA-256 values and are checked by the installer/runtime before use. The four PRoot library digests are computed once per process and reused by the launcher, keyed on path, size and modification time, so a replaced file is hashed again and the pin is still compared every time.
- Core RPC binds to `127.0.0.1` and uses Core's per-instance `.cookie` authentication. The app reads that cookie from its private data directory, and its client dials the `127.0.0.1` literal rather than `localhost`, so a hosts-file or resolver change cannot redirect a call that carries that cookie. The network security config permits cleartext HTTP only for loopback hosts: `localhost` and `127.0.0.1`.
- Wallet state is separated per network and wallet. Pending sends, receive addresses, address
  labels, payment-notification seen and confirmed sets, notification baselines, backup-reminder
  counters and backup creation height each use a network-and-wallet key or directory. Switching a
  wallet or network clears the displayed balance, transactions, receive addresses, selected
  transaction and pending-send records before the new wallet loads. Switching and network changes
  wait for an in-flight send, and a wallet can only be switched to if Core lists it as loaded or on
  disk. A payment notification carries its network and wallet scope, so a tap opens the wallet that
  produced it and never searches another wallet for the transaction. Older shared keys belong to
  one fixed wallet: the saved active wallet on MAINNET, else the saved active wallet on TESTNET,
  else the default wallet. That wallet moves the old records into its own keys, so an upgrade
  keeps them without sharing them again.
- Address-book labels are encrypted at rest with an Android Keystore key and live only in
  app-private storage (`filesDir/addressbook/<NETWORK>/<wallet>/labels.json`); they also travel
  inside the same password-encrypted backup container as `wallet.dat`. Each wallet's labels are
  packaged and restored only for that wallet. An older shared `filesDir/addressbook/labels.json` is
  copied only into the fixed owner wallet, and the old file is deleted only after the complete
  copy is in place. If the Keystore key is unavailable a save is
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
  callers cannot both pass an empty pending list.   The record names the txid of the funded
  transaction, computed from its bytes before the broadcast, and only that exact transaction
  settles it; a record from an older build falls back to address and amount, and never to a
  transaction older than the record. The txid is computed as BIP141/144 defines it: a legacy
  transaction hashes its full bytes, and a SegWit transaction has the marker, flag and witness
  removed before the double SHA-256, so it matches Core's txid (not the wtxid). The raw
  transaction is parsed with strict bounds, and malformed hex is refused instead of hashed. A
  pending record also settles when Core reports the transaction as conflicted or abandoned, so
  an RBF replacement or abandoned original cannot block later sends forever, and the send screen
  shows that state instead of leaving it looking pending. If the stored record cannot be read at all, every send is
  refused and the screen says so, because the damaged record may describe a payment with an
  unknown outcome. A record that cannot be read at all has a way out that keeps that rule:   the screen says the record is damaged, the user checks Transactions, and a confirmation clears it only
  after the wallet answers once more; the damaged text is kept under its own key instead of being
  deleted. Clearing the damaged record reports failure if the commit fails and leaves the damaged
  text in place; recording a send also throws when the commit fails, so a send cannot continue
  without its durable record. If claiming an older shared pending record fails to commit, the
  record stays unclaimed, pending reads record a storage error and return safe values, and the
  Send screen shows that error instead of crashing. The record stays until the wallet lists a matching transaction or the user confirms
  Transactions has no such payment. That confirmation names one payment's amount and address,
  asks the wallet once more, and clears only that record, and only when the node answers; a check
  that fails leaves every record and the warning in place. It
  survives a restart, so closing the screen cannot turn a payment that may exist into a payment
  the user has forgotten. A record is cleared only when Core reports its exact transaction (looked
  up by txid, not limited to the latest 25 history entries) or when the user resolves it after
  checking Transactions. Time alone never retires a record: a silent wallet is not proof that a
  payment failed. Records retired by older builds are still named on the send screen until the
  user dismisses them.
- App lock: a new PIN must be exactly six digits, and the PIN fields accept digits only. The PIN is
  stored only as a salted PBKDF2-HMAC-SHA256 verifier (210k iterations, 16-byte random salt) inside
  `EncryptedSharedPreferences`; `PinHasher` accepts only this record and refuses the old unsalted
  digest (no public release stored it). Checking a PIN does not enforce the six-digit length, so a
  four-digit PIN set by an earlier release still unlocks the app until the user sets a new one.
  The lock screen submits any non-empty PIN length, so a four-digit PIN set by an earlier release
  can still be entered on the current screen.
  Failed attempts are throttled with an exponential backoff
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
  Every commit for the PIN, biometric unlock, clear-PIN and re-lock grace settings reports failure.
  Settings and setup change their shown state, delete the biometric key or show success only after
  the commit succeeds; a failed attempt or throttle write returns `Unavailable` and grants nothing.
  A failed biometric reset on the lock screen leaves the preference and key unchanged and asks for
  the PIN.
- The lock gates cold start and every return from background after a configurable grace period
  (immediately / 30 seconds by default / 2 minutes), measured with the monotonic `elapsedRealtime`
  clock, so moving the wall clock cannot shorten the grace. A reboot resets that clock, so a stored
  timestamp larger than the current clock locks the app instead of granting grace. The grace keeps
  a short trip into the biometric prompt, scanner or file picker from bouncing the user back to the
  lock. A return from a scanner or file picker uses the same grace check as any other return from
  the background; it never unlocks unconditionally.
- A new wallet starts a guided setup: the app asks for the wallet name before Core creates the
  wallet, then offers a backup location (the system file picker), a wallet passkey and the app
  lock (PIN, and biometric unlock when the device supports it). The passkey, the app lock and the
  biometric unlock are optional, and each step says why it is recommended; Settings keeps the
  same options later. A wallet without a passkey stays unencrypted by Core, and the wallet screen
  offers the passkey again for that wallet until one is set. Sending from an unencrypted wallet is
  allowed, but only after a clear warning on the send screen and in the setup flow, because the
  wallet file stays unencrypted. The app-lock PIN does not encrypt the wallet database.
- The RPC cookie read for authentication is copied into the `Authorization: Basic` header and
  both the cookie bytes and the base64 bytes are wiped right after the header is built.
- Wallet locking is verified, not assumed: after `walletlock`, and after every passkey use
  (send, passkey change), the app reads `getwalletinfo` and treats the wallet as locked only when
  it is unencrypted or `unlocked_until` is not in the future. The lock is tried twice. A send
  whose lock cannot be confirmed still reports its txid (the payment may be out), sets a lock
  warning shown on the wallet screen, and a failed lock after a passkey change throws
  `WalletLockException` and restarts Core so the wallet opens locked; the manual Lock button
  reports success or failure in a toast.
- The address-poisoning check warns when an address matches a saved contact's visible ends at
  any length, is a confusable-character lookalike, or has the same length as a saved contact
  with at most four differing characters in the middle; an address that differs only in
  confusable characters is a lookalike, not the saved contact.
- Inbound P2P listening is off by default (`listen=0`, outbound-only). Node Status can turn it on
  and explains that inbound peers may reach the phone and learn its network address.
  `FLAG_SECURE` is set on the activity and never cleared on any wallet screen, and the node-service
  notification is `VISIBILITY_SECRET` with a coarse public version, so neither wallet content nor
  node state leaks into screenshots, the recents thumbnail or the lock-screen shade. Payment notifications ignore conflicted and
  abandoned transactions, so an RBF-replaced original is not announced as a second payment.
- Runtime pins are not merely documented: `RuntimeBackendFactory` selects the native backend only
  when both native binaries match their `RuntimeManifest` pins, and a malformed or mismatched pin is
  a hard failure rather than a quiet fallback. The highest accepted manifest version is written
  beside the staged document and renamed into place, so a crash mid-write cannot leave a short mark
  that would refuse every later update.
- The wallet tool runs as a child process with a 120-second timeout, and both of its output streams
  are drained to the end but kept only up to 1 MiB each. A tool that prints without end is marked
  `[output truncated at …]` instead of growing the heap.
- Wallet passkey and backup password are separate secrets, different from the app-lock PIN. The UI
  accepts letters, digits, spaces and symbols (control characters are removed). A new wallet
  passkey must be at least eight characters and a backup password at least ten in the UI, with a
  strength warning for short or simple passwords. A new wallet passkey must differ from the current
  one, and a successful passkey change locks the wallet so the old unlocked session cannot spend.
  The backup password is never stored by the app in any form.

- The app checks for common root indicators on start, on resume and while the node runs (superuser binaries, Magisk paths, root manager packages and test-key builds) and shows a blocking screen instead of the wallet. In the node's 3-second sync poll, the root manager package scan is reused for 30 seconds, so the app does not ask Android for installed packages on every poll. The `su` binary paths, Magisk paths and build tags are still checked on every poll: a root binary or directory that appears during sync is caught on the next poll, and a root manager package is caught within 30 seconds. Other checks, on start and resume, still do a full fresh scan. When root is found while the app is running, the app also stops the node service and refuses later node starts and wallet operations. Detection is best effort and can be bypassed by a concealed root, so Android Keystore-backed keys and biometric authentication remain the real protection for secrets.

## Passkeys and passwords in memory

The wallet passkey and the backup password cross the app as a caller-owned `CharArray` and are
wiped as soon as their one use is over: the send path unlocks Core, sends and re-locks; the backup
path derives a key and drops the bytes; every UI path and backup check fills its array with NULs in
a `finally`, including validation failures before any work starts.
`PinHasher` passes its `CharArray` to `PBEKeySpec` and clears the spec's copy afterwards. The
scrypt KDF encodes the characters to UTF-8 bytes through `Utf8Chars` instead of building a
`String`, then wipes those bytes. Neither derivation path adds an immutable `String` copy. This is depth, not protection: the `String` that Compose's text field hands over is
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
  PBKDF2 record and the constant-time comparison all work from that
  array, which `AppAuthManager` converts once per attempt and wipes afterwards. The `String` that
  `submitPin`/`setPin` receive is the lock screen's text-field value, and the one copy that cannot
  be avoided while the user is typing. The send screen drops its `String` as soon as the writable
  copy exists, before the RPC starts; the backup password stays in composition until a restore is
  confirmed, because the confirmation dialog re-uses it without asking again.
- **Passphrase RPCs.** `WalletRpc.unlock`, `encrypt` and `changePassphrase` hand the
  `CharArray` to the backend instead of converting it to a `String`. `LocalRpc` writes the
  passphrase directly from the array into the JSON request as UTF-8 bytes, with JSON escaping
  applied in place, and wipes the temporary byte buffer and request body after the write. Core's
  RPC protocol still receives the passphrase as JSON text, so the bytes exist in the HTTP output
  stream for the duration of the call; the `org.json`-based `String` copy is gone.

What the client reads back is bounded: an RPC cookie over 4 KiB is refused before it is read, and a
response over 8 MiB is refused rather than buffered, so a wedged or replaced node on loopback cannot
set how much memory the app spends per call.

The remaining `String` copies cannot be wiped: a `String` is immutable and survives until the
garbage collector reclaims it, and the HTTP client keeps the serialized request while it is being
sent. The mitigation is to keep them short-lived and few - no call site derives a passkey by
keeping its own `String` around, and repeated operations re-use the caller's mutable array rather
than re-reading the UI `String`. The RPC request body bytes the app builds are wiped right after
the socket write. A
process that is already compromised, or a memory dump taken before collection, defeats this; it is
depth in front of a local attacker with code execution, not a guarantee against one.

These controls address specific risks; they do not establish that the app or its build process is secure. In particular, app sandbox protections do not protect wallet files from a compromised or rooted device, and wallet encryption depends on the user choosing and protecting a strong wallet passkey.

## Lost device, forgotten PIN, wipe policy

There is deliberately no remote wipe and no in-app "wipe after N failed attempts" button: anything
reachable over the network is also reachable by an attacker, and the wallet has no server to phone
home to. The supported responses are local:

- **Forgot the PIN:** clear the app's data (Android Settings → Apps → Stohn Wallet → Storage →
  Clear storage) or uninstall the app, then restore the encrypted backup with the separate backup
  password. The PIN protects local access only; it is not a wallet passkey or backup password and
  it cannot recover funds.
- **Lost or stolen device:** the throttle allows five free attempts and then caps an attacker at
  one attempt per fifteen minutes, about 96 guesses a day. A six-digit PIN has 1,000,000 values, so
  that rate needs about 14 years to find it on average and about 29 years at worst. The verifier
  itself lives in `EncryptedSharedPreferences` under an Android
  Keystore key, so copying the preference file off a device yields nothing usable.
  Re-importing the backup from a fresh install is the recovery path; consider the device's own
  remote-wipe facility for the hardware. A new PIN must be exactly six digits, but that rule
  applies when a PIN is set, not when it is checked: a four-digit PIN set by an earlier release
  still unlocks the app, so it keeps its weaker strength (about 52 days on average at this rate)
  until the user sets a new one.
- **Selling or recycling the device:** clear the app's data first. This removes the PIN verifier,
  the address book and the wallet files together, and nothing about the on-chain funds changes —
  they remain recoverable from the backup.

Documented here as the M0 decision: without a remote channel there is no code path to implement a
wipe-after-N, and adding one would weaken the offline threat model above.

## Backup container

Backups are a single self-describing file that never leaves app-private storage except when the user
shares it deliberately. An export writes a temporary container in app cache, copies it to the
location the user chooses in Android's document picker, then deletes the temporary file. A restore
copies the chosen file into app cache for verification and removes it afterwards:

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
  reads the format without the backup password and `needsMigration` says whether a file is older
  than v3. Test Backup reports the format of the file it just checked, and for an older file it
  offers **Save Upgraded Copy**, which calls `WalletBackupVerifier.upgrade` →
  `BackupCrypto.migrateToLatest`: the checked file is re-encrypted under the same backup password
  as v3 and written where the user chooses, while the file they picked is left unchanged. A wrong
  backup password fails before the new file is touched. Every export the app makes is already v3, so a re-export also upgrades the cost.
- A chunked header names its own KDF parameters, so they are hostile input. Only the profile of the
  container's own version is accepted (v3: N=2^16; v2: N=2^15; r=8, p=1 in both), the magic and the
  version byte must agree, and `Scrypt` refuses any parameter set above a 128 MiB budget before
  allocating, so a crafted backup cannot choose the work a restore does before the backup
  password is checked.
- The stream is chunked, each chunk bound to the header and its own index as additional
  authenticated data, and the file ends with an explicit terminal chunk. Truncating or reordering
  a container therefore fails authentication rather than yielding a shorter wallet.
- A v3 stream reuses one plaintext buffer and one ciphertext buffer for the whole export or
  restore, and `Scrypt` reuses its working buffers, so the 64 MiB ROMix array is the only large
  allocation in the round trip. `BackupHeapFootprintTest` runs export, Test Backup verification
  and restore in a fixed 128 MiB SerialGC JVM: on 2026-12-24 (JDK 17) the sampled peak heap was
  83 to 90 MiB across the three phases, with most phases taking about 1 s. This is a JVM baseline,
  not a low-memory phone measurement.
- Writes are atomic: the container is built beside the destination and moved into place, so an
  interrupted backup cannot replace a good one with a partial file.
- `scripts/verify-restore-path.sh` runs in CI and fails if the restore path stops matching the
  migration script, so the two cannot drift apart silently.
- The address book reports explicit load states: Loaded, Empty, KeystoreUnavailable, Corrupted and
  DecryptionFailed. A normal save refuses to replace an unreadable encrypted book, and the send and
  address-book screens say when saved-contact checks are unavailable instead of showing an empty
  book. A backup refuses to run when an existing encrypted book cannot be read, so labels are not
  silently left out.
- A restore that imports the wallet but cannot open it in Core is reported as a finished restore,
  not as a failure: the wallet file is already on disk, so retrying the restore would be refused
  and the user would be told a restore failed when it did not. The previous active wallet stays
  active and saved; the restored wallet stays on disk for later use. The same rule applies when the
  address-book labels cannot be re-applied. In both cases the user is told what is missing
  ("Wallet restored, but the app could not open it." or "Wallet restored. Your saved address
  labels could not be restored.") rather than that the restore failed.

- The send confirmation shows the full recipient address, says whether it exactly matches a saved
  contact, warns when it does not match any saved contact, states whether the payment is
  replaceable (RBF), and requires a second acknowledgement when the fee is above 10 percent of the
  amount. Transaction details show the RBF status, mark Abandoned or Conflicted transactions and
  list conflicting txids.
- Backup and import staging uses app-private cache entries with a fixed allowlist of prefixes
  (`stohn-backup-`, `stohn-restore-`, `stohn-verify-`, `wallet-import-`, `backup-verify`).
  Each operation removes its own entry in `try/finally`; cold start purges stale entries left by
  a force-stop or crash, including the hidden BackupCrypto temporary files
  (`.output.<uuid>.part` and `.output.<uuid>.migrate`), skips symlinks, and logs cleanup failures. Backup verification also
  wipes its password array on success and failure. At cold start and before Core starts, stale
  Core wallet snapshots named `backup-*.dat` and wallet-tool workspace directories
  (`migration-inspect-*`, `migration-import-*`) are also purged from the node data directory.

The backup password is the only thing protecting a written backup. It is never stored (not even
hashed), never recoverable in-app, and losing it means losing the backup. It is separate from the
wallet passkey and the app-lock PIN.

## Known gaps

The controls above describe what the source does, not what has been proven. The open items are:

- No independent security review, and no on-device validation of the runtime, backup or app lock.
- Play Integrity was considered and rejected: it adds a hosted dependency and does not protect wallet funds. No client-side attestation runs.
- App lock uses five free attempts then exponential backoff from thirty seconds capped at
  fifteen minutes. `docs/APP_LOCK_DEVICE_MATRIX.md` is the plan for raising those values once the
  on-device matrix has run; they are pinned by `PinThrottle` tests.
- Backup scrypt uses N=2^16 (64 MiB) in v3, and a v2 container keeps its 32 MiB cost until it is migrated. The 64 MiB derivation is the largest allocation the app makes. A constrained fixed 128 MiB SerialGC JVM test   (`BackupHeapFootprintTest`, run by `:app:backupHeapFootprintTest`) measured an 83 to 90 MiB peak and about 1 s per v3 export, verification and restore phase on the build host; the cost on a low-memory phone has not been measured, because no device is available here.
- Compose instrumented tests (`:app:connectedDebugAndroidTest`) ran on an API 30 x86_64
  emulator: lock-screen unlock, wrong PIN, sixth-failure block, the unencrypted-wallet dialog and
  the send flow against a fake RPC. They have not run on a physical device. Unlock with Keystore,
  biometric and restore are not exercised end to end on hardware. The remaining device-level
  checks for RPC/P2P isolation, lock-screen behaviour and real-node recovery are listed in
  `docs/DEVICE_SECURITY_CHECKLIST.md`; none have been run on a physical device yet. The legacy
  PIN upgrade prompt is also unverified on a phone: L11–L15 cover the upgrade install over an
  older build, four-digit unlock, prompt text and dismissal, **Upgrade now** and the six-digit
  change, failed-PIN throttle, and biometric-only unlock. The stored verifier has no PIN
  length, so an upgraded PIN cannot be classified before a PIN check. After a biometric-only
  unlock, a PIN not yet checked under the six-digit rule shows **Review your PIN**; after a PIN
  check, only a short PIN shows **Upgrade your PIN**. Storage-full (ENOSPC) and sync recovery are also
  unverified on a phone: S1–S11 in `docs/DEVICE_SECURITY_CHECKLIST.md` cover real chain size and
  free space, disk full during sync and at startup, wallet and send writes, payment checks, prune
  mode changes, settings and network writes, backup/restore/import, and recovery. JVM tests use
  fake RPC failures, and the app matches storage errors by their message text. A Core that keeps
  answering status while its chain write fails can stay in SYNCING. Settings writes for inbound peers, custom peers, payment notifications and network switches check the commit result; a
  failed save reports an error and keeps a running node on its old network. Network switches, peer
  restarts and prune-mode changes hold the send and wallet locks, wallet operations capture the
  network and wallet together, and a restore is refused when the active network changed after the
  backup was selected.
- The runtime update path (`RuntimeManifestTransport` plus `SignedRuntimeManifest`) is live:
  `RELEASE_PUBLIC_KEY` is published and `MANIFEST_URL` points at the signed v2 manifest
  (`runtime/manifest.txt`). At app start the app fetches it over HTTPS, verifies its ECDSA P-256
  signature, refuses downgrades through the built-in version and a stored high-water mark, and
  stages a newer document for the next start. The manifest can update the Core and Debian
  URL/SHA-256 pins and pinned peers. Runtime archive downloads use the same manual redirect
  policy as the manifest: platform redirect following is disabled, every HTTPS hop is checked
  before connection, redirects are capped at three, and the pinned SHA-256 is checked after
  download. A changed Debian pin re-extracts the rootfs. A changed Core archive pin re-downloads
  and re-extracts Core even when the old binary still matches its own stored digest. Bundled
  PRoot library pins still come from `RuntimeManifest` in the APK.
- The bionic `stohncoind` build has not been produced, so the native pins stay blank and PRoot
  remains the only live path. `RuntimeInstaller` returns early when the native backend is ready and
  does not download the Debian rootfs in that case.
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

## Release provenance and reproducible-build checks

The release path is documented in `docs/BUILD.md` and enforced by the `android-build` workflow:

- The `release` job builds an APK only from the pushed commit on `main`. It verifies the APK payload
  against the runtime pins with `scripts/verify-apk-artifact.sh`, checks the installed APK over the
  previous release, writes an SBOM and `SHA256SUMS`, signs the checksums with
  `scripts/sign-release-checksums.sh`, and records the release in `runtime/release-baseline.json`
  and `runtime/release-history.json`.
- The `reproducibility` job rebuilds the same commit on a second clean runner, and
  `reproducibility-compare` runs `scripts/verify-reproducible-build.sh` to compare the APK entry
  contents and SBOM component list. APK signatures differ by construction because `apksigner`
  randomises its nonce; the unsigned entry contents must match.
- Dependency resolution is pinned by `gradle/verification-metadata.xml`; the `metadata-minimal` job
  fails on an unpinned or unresolved component.
- The offline release-signing key and checksum key are checked with
  `scripts/verify-identity-archive.sh` and `scripts/verify-identity-archive-prompt.sh` against the
  committed signer baseline before the archive is relied on.

These checks make a release traceable to reviewed source and build inputs. They do not replace
independent verification of repository branch protection, reviewer policy or the offline signing
key; those controls must be configured and checked by the maintainers.

## Release blockers

Before a release is recommended for real funds, the project needs an independent security review, a successful Android build and testing on supported physical devices, and verified repository and release-signing access controls. Source code and CI checks alone cannot enforce GitHub branch protection, require independent reviewers, or protect an offline signing key; those controls must be configured and verified by repository maintainers.

## Code scanning

`.github/workflows/codeql.yml` runs CodeQL weekly (Tuesdays), on every push to `main`, on every pull
request to `main`, and on demand. It builds the Android app and uploads the results; findings do not
fail the run, they are recorded in the repository's **Security** tab, which is where a new one is
read.

CodeQL analyses the Kotlin files that `:app:assembleDebug` compiles, which is the whole
`app/src/main` source set: 56 files. That set is the shipped app, and it is where every
security-sensitive path lives, so all of it is scanned:

- `security/` (7): `AddressBookKey`, `AppAuthManager`, `BiometricKey`, `LockGate`, `PinHasher`,
  `PinThrottle`, `Utf8Chars`.
- `wallet/` (15): backup crypto, manifest, verifier, backup manager, address book, address
  poisoning, amounts, scrypt, storage failures, migration, RPC (`WalletRpc`).
- `runtime/` (16): core log/shutdown, embedded Linux runtime, key export guard, local RPC,
  native runtime, process runner, runtime backend/installer/manifest/transport/temp, signed
  manifest, stale core, testnet peer, wallet tool args.
- `core/` (9): app update, node controller/service/storage, payment notifier, pending send,
  seed connection self-test, send gateway, sync progress.
- `ui/` (8): coins, lock, node status, send/receive, settings, main screen, transactions,
  common UI helpers.
- `MainActivity` (1).

The remaining 98 Kotlin files in the repository are not compiled by `assembleDebug` and are
expected exclusions:

- 92 files under `app/src/test/` (unit tests, including Robolectric tests).
- 3 files under `app/src/androidTest/` (instrumented tests).
- 3 Gradle build scripts (`build.gradle.kts`, `app/build.gradle.kts`, `settings.gradle.kts`).

These are not shipped code: they are compiled only by the test tasks or by Gradle itself, and
they are covered by the test suites, detekt and the verification tasks instead. No
security-sensitive path is skipped by this, because all of it lives in `app/src/main`; the check
above (every one of the 56 main files produces a class in `compileDebugKotlin`) confirms that.
No CodeQL config or build change is needed for coverage. Native libraries under
`app/src/main/jniLibs` and the shell scripts under `scripts/` and `tools/` are outside CodeQL's
`java-kotlin` language and are covered by their own pins and verification scripts.

## Runtime-manifest signing key

The runtime-manifest signing key is a trust anchor: a compromised private key lets an attacker
publish a correctly signed manifest redirecting runtime downloads to attacker-controlled content
with attacker-selected hashes, and signature verification cannot compensate for that. The key is
therefore kept outside the repository and outside ordinary CI logs, signing runs only from a
protected environment with approval gates, and its invocations are audited. Key backup, rotation,
revocation and emergency response, together with how a client receives a replacement trust
anchor, are documented in the release runbook. Rotation is not automatic: the built-in manifest
version floor and the stored high-water mark keep a downgraded or replayed document from being
accepted, and a replacement anchor reaches clients only through a signed update they can verify
against the previous one.

## Reporting

Please do not publish exploitable wallet vulnerabilities as public issues. Contact the project maintainers privately with a concise description, affected version or commit, and reproduction steps. No formal security response SLA is currently established.
