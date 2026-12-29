# Backup and recovery guide

## Backup container format

The wallet backup is a single encrypted container. The UI does not keep a fixed backup folder:
**Export Encrypted Backup** opens Android's document picker and writes to the location the user
chooses, with the suggested name `stohn-wallet-backup.dat`. The app builds the container in
its private cache first, copies it to the chosen destination, and deletes the cache copy. A restore
or Test Backup copies the chosen file into app cache and deletes that copy when the operation ends.

Three versions exist. Every export writes version 3; versions 1 and 2 still restore.

### Version 1 (`STOHN-BACKUP-1`)

- KDF: PBKDF2-HMAC-SHA256, 600k iterations, 16-byte random salt
- Symmetric cipher: AES-256-GCM, single stream
- Payload: zip archive containing:
  - `wallet.dat` (Core output, encrypted by the wallet passkey)
  - `labels.json` (address-book labels, included since M2 when labels exist)
  - `MANIFEST.sha256` (wallet details and checksum)

### Version 2 (`STOHN-BACKUP-2`) — readable, no longer written

- KDF: scrypt N=2^15, r=8, p=1 (RFC 7914 vectors, 32 MiB per guess), 16-byte salt
- Cipher: AES-256-GCM in 1 MiB chunks
- Header: `magic` + `version` (2) + `kdf_id` + `logN` + `r` + `p` + `salt_len` + `salt` +
  `nonce_prefix` + `chunk_size` + `plaintext_length`
- Chunks: `ciphertext||tag` (16-byte tag), with AAD = header || chunk-index || last-flag ||
  plaintext length
- A terminal chunk authenticates the end of the stream, so truncation and trailing data are
  refused
- Payload inside the decrypted stream: zip archive with `wallet.dat`, `MANIFEST.sha256`, and
  `labels.json` when labels exist

### Version 3 (`STOHN-BACKUP-3`) — current

- Same layout as v2, with two changes: the magic says `-3`, and the KDF cost is scrypt N=2^16,
  r=8, p=1, which costs 64 MiB per guess instead of 32 MiB
- New exports also include `receive-addresses.json` in the payload when the saved receive address
  list has addresses
- A v3 file must name the v3 cost; a v2 file must name the v2 cost. A version byte that disagrees
  with the magic is refused
- Every export writes v3. The manifest records `app_version`, `wallet_name`,
  `creation_height` and `sha256` of `wallet.dat` as `key=value` lines. Older backups with a bare
  checksum still restore without wallet details

### Migrating an older backup

A v2 or v1 backup restores as it is. To raise it to the v3 cost without changing the password:

1. Open **Settings → Backup**, enter the backup password and tap **Test Backup**.
2. Pick the older file. The result shows its format: v2 or v1 instead of v3.
3. Tap **Save Upgraded Copy** and choose where the new file goes.

The upgrade uses `BackupCrypto.migrateToLatest`: it checks the format with `containerVersion`,
decrypts to a temporary file and re-encrypts as v3 under the same backup password. A wrong password
leaves the new file unwritten, and the file you picked is never changed - delete the old copy
yourself once the upgraded one is stored. Every new export is already v3, so exporting again also
migrates.

## Creating a backup

### From the UI

1. Open **Settings → Backup**.
2. Enter a **backup password** of at least 10 characters. Letters, digits, spaces and symbols are
   allowed. A long random passphrase is stronger; the field warns about short or simple passwords.
   This password is separate from the app-lock PIN and the wallet passkey. It cannot be recovered.
3. Tap **Export Encrypted Backup** and pick where to save the file. The suggested file name is
   `stohn-wallet-backup.dat`. The backup uses the `.dat` extension because the desktop Stohn wallet
   accepts `.dat` files only. The app refuses to save a backup whose file name does not end in
   `.dat`, or whose name hides a path, a control character or a Windows device name.
4. On success, the app records the backup time and resets the sends-since-backup counter. The
   `BackupReminder` prompts again after the configured interval (default 30 days or 20 sends).

### From the command line (dev)

There is no fixed `filesDir/backup/` directory. The UI uses Android's document picker. For
development and tests, call `WalletBackupManager` and `WalletBackupVerifier` with temporary files;
see `WalletBackupManagerTest`, `WalletBackupVerifierTest` and `BackupRestoreRoundTripTest`.

## Testing a backup before reliance

### From the UI

1. Open **Settings → Backup**, enter the backup password and tap **Test Backup**.
2. Pick a `.dat` backup file in the document picker. Only safe `.dat` file names are accepted. The
   app reads the first bytes before it copies the file and refuses one that does not start with the
   Stohn backup magic, so a renamed executable, archive or text file fails early. It then checks the
   rest of the container, so a damaged file still fails.
3. `BackupVerifier` decrypts and unpacks into the app cache and verifies the container, archive
   entries and manifest checksum. It never touches the live wallet directory.
4. If the node is running, `CoreWalletMigration.inspect` asks Core itself to open the unpacked
   wallet. "Valid" then means Core can read it.
5. The result shows the container format, wallet size, checksum, address-label count, and the
   manifest details (app version, wallet name, creation height). Differences from the current app
   or active wallet are shown as notes, not as blockers. An older format also offers
   **Save Upgraded Copy**.

### From the command line (dev)

`BackupRestoreRoundTripTest` creates a backup, verifies it and checks the restored wallet on the
JVM.

## Restoring from a backup

1. Open **Settings → Backup**, enter the backup password for that file, and tap
   **Restore from Backup**.
2. Pick a `.dat` backup file in the document picker. Only safe `.dat` file names are accepted, and
   the file must start with the Stohn backup magic. The app copies the file into app cache and
   verifies it with the backup password; the container magic decides the format, not the extension.
3. On success, a confirmation dialog shows the wallet details recorded in the manifest and any
   notes. Nothing is installed until the user taps **Restore**.
4. The app decrypts into app-private cache, checks the archive entry allowlist and size limits,
   then imports the wallet through Core's official migration path into
   `filesDir/fullmode/stohn-data/restored-wallet` on mainnet, or
   `filesDir/fullmode/stohn-data/testnet3/wallets/restored-wallet` on testnet, so a running node on
   that network can load it. When that name is already taken, the app uses `restored-wallet-2`,
   `restored-wallet-3` and so on, so several wallets can be restored side by side. The live wallet
   is not changed unless the import succeeds. wallet.dat imports use the same free-name rule with
   `migrated-wallet`.
5. Address-book labels from the backup are merged with existing labels after the import. The backup
   wins for the same address; labels saved after the backup for other addresses are kept. The
   saved receive address list from the backup is merged into the restored wallet's list too, so
   old receiving addresses stay visible under Wallet Address Aggregation.
6. The restored wallet is then loaded and becomes the active wallet. If the wallet was installed
   but Core could not open it, the previous active wallet stays active and saved; the restored
   wallet remains on disk and can be opened from the wallet list later. The app reports a finished
   restore with the missing part named. If the labels or receive address list could not be written,
   it reports the same way. Retrying is refused because the restored wallet already exists.

## Recovering from a locked data directory

A start can fail with `Stohn Core RPC did not become ready; Core exited` while Core's own output ends with

```
Error: Cannot obtain a lock on data directory /home/stohn/.stohn. Stohn Core is probably already running.
```

Nothing is broken in that case: an earlier Core is still running and owns the data directory lock. PRoot runs Core as a child process, so a Core can outlive the launcher that started it — the app process being killed, or a start abandoned before Core opened its RPC port, is enough. Waiting does not clear it, because that Core is not shutting down: it keeps running and keeps the lock.

`NodeController` handles this one failure automatically and leaves every other start failure alone.

### What it stops

- It scans `/proc`, because the process that launched the stale Core is long gone. A process matches only when its arguments name Core's binary (`stohncoind`, or the native `libstohncoind.so`) **and** it was started with `-datadir=` naming this app's data directory, in the spelling the running runtime uses: the real app path for the native backend, `/home/stohn/.stohn` for the PRoot backend.
- Another wallet's Core, the `stohncoin-wallet` tool and the app's own process never match, so no unrelated instance is ever signalled.
- Each match is sent `SIGTERM` first, which is Core's ordinary shutdown: it flushes and releases the lock as it exits. A process still alive after 5 seconds is sent `SIGKILL`, and up to 2 more seconds are spent waiting for it to go.

### When it retries once

Only once every matched process has disappeared from `/proc`, which is the point at which the lock is free. The start is then repeated exactly once. The failed attempt's output is not reused: the retry marks the log again, so a second failure quotes only the retry's own lines.

### When it gives up

- No process matched, so the lock belongs to something this app did not start. It is reported as it was rather than killed.
- A matched process outlived `SIGKILL`, so the lock is still held and a retry would fail the same way.

In both cases the original message stands, the node stays in **Error**, and nothing is retried again until the user starts the node. To clear that state, restart the device: force-stopping the app may not help, because the Core it left behind is no longer one of its tracked processes.

### What the diagnostics record

The recovery writes its outcome as one line in the node diagnostics log (**Settings → Node diagnostics**):

- `data directory lock recovery: SIGTERM to pids 41, 57; all exited, so the lock is free`
- `data directory lock recovery: SIGTERM to pids 41, 57; SIGKILL to pids 41; still alive: 41`
- `data directory lock recovery: no stale Core process was found`

## Known limitations

- v1 and v2 backups still restore. A v2 file keeps the 32 MiB KDF cost until it is migrated; a v1
  file uses PBKDF2-HMAC-SHA256 (600k iterations) and a single AES-GCM stream.
- The backup password protects the backup file. It is not the app-lock PIN and not the wallet
  passkey, and the app never stores it. If the backup password is forgotten, there is no backdoor —
  the backup is unrecoverable. Clearing or forgetting the PIN does not affect the backup password.
- The backup password field accepts letters, digits, spaces and symbols. Control characters are
  removed. Passwords shorter than 10 characters are not accepted in the UI.
- Restore requires the backup password and uses Core's migration path. Test Backup asks Core to
  open the unpacked wallet only when the local node runtime is running; otherwise it checks the
  container, archive entries and checksum only.
