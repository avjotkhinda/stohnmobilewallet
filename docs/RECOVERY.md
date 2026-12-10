# Backup and recovery guide

## Backup container format

The wallet backup is an encrypted container stored at `filesDir/backup/`. Three versions exist.
Every export writes the current one; the older two still restore.

### Version 1 (`STOHN-BACKUP-1`)

- KDF: PBKDF2-HMAC-SHA256, 600k iterations, 16-byte random salt
- Symmetric cipher: AES-256-GCM
- Payload: zip archive containing:
  - `wallet.dat` (Core output, encrypted)
  - `labels.json` (address‑book labels, included since M2)
  - `MANIFEST.sha256` (first line: `app_version wallet_name creation_height checksum`)

### Version 2 (`STOHN-BACKUP-2`) — readable, no longer written

- KDF: scrypt N=2^15/r=8 (RFC 7914 vectors, 32 MiB per guess), 1 MiB AES‑256‑GCM chunks
- AAD per chunk: header || chunk-index || chunk-length
- Terminal chunk authenticates trailing data (truncation‑resistant)
- Payload structure:
  - Header: `magic` + `version` (2) + `kdf_id` + `logN` + `r` + `p` + `salt_len` + `salt`
  - Chunks: `length||ciphertext||tag` (AAD = header||index||length)
  - `MANIFEST.sha256` (same format as v1)

### Version 3 (`STOHN-BACKUP-3`) — current

- Same layout as v2, with two changes: the magic says `-3`, and the KDF cost is scrypt N=2^16/r=8,
  which costs 64 MiB per guess instead of 32 MiB
- A v3 file must name the v3 cost; a v2 file must name the v2 cost. A version byte that disagrees
  with the magic is refused
- The rest is unchanged: 1 MiB AES‑256‑GCM chunks, per-chunk AAD, terminal chunk, `MANIFEST.sha256`

### Migrating an older backup

A v2 (or v1) backup restores as it is. To raise it to the v3 cost without changing the passphrase:

1. Open **Settings → Backup**, enter the backup password and tap **Test Backup**.
2. Pick the older file. The result shows its format: v2 (or v1) instead of v3.
3. Tap **Save Upgraded Copy** and choose where the new file goes.

The upgrade uses `BackupCrypto.migrateToLatest`: it checks the format with `containerVersion`,
decrypts to a temporary file and re-encrypts as v3 under the same password. A wrong password leaves
the new file unwritten, and the file you picked is never changed - delete the old copy yourself once
the upgraded one is stored. Every new export is already v3, so exporting again also migrates.

## Creating a backup

### From the UI

1. Open **Settings → Backup**.
2. Tap **Export** (or **Create Backup**).
3. The `BackupReminder` records the timestamp and increments the send counter.
4. A prompt appears after N days (default 30) or M transactions (default 20).

### From the command line (dev)

```bash
# Via the BackupVerifier/KT helper; the exact command depends on the KT API.
# Typically: invoke the BackupManager which writes to filesDir/backup/
```

## Testing a backup before reliance

### From the UI

1. Open **Settings → Backup**.
2. Tap **Test Backup** next to the exported container.
3. `BackupVerifier` decrypts and unpacks into the app cache (never the wallet directory).
4. If the node is running, `CoreWalletMigration.inspect` opens the wallet via Core itself — "valid" means Core can read it.
5. Mismatches between the manifest (app version, wallet name, creation height, checksum) and the current app state are displayed; the user must resolve them before the backup is considered trustworthy.

### From the command line (dev)

```bash
# The test flow is exercised by the instrumented test
# BackupRestoreRoundTripTest — it creates a backup, tests it, and asserts validity.
```

## Restoring from a backup

1. Place the backup `.zip` (v1) or `.enc` (v2) file in `filesDir/backup/` (or select it via the UI).
2. The `BackupVerifier` attempts decryption using the user's PIN.
3. If decryption succeeds, the contents are unpacked into `app cache/` (v1) or restored through the `BackupRestoreManager` (v2).
4. **Never** restore directly into the wallet directory from untrusted sources — the verified path always uses the cache or the node‑assisted migration.
5. After restoration, the wallet service restarts with the recovered wallet. The `NodeController` may need to be restarted to pick up the new chain state.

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
  file lacks the chunked‑AEAD authenticity of `STOHN-BACKUP-2` and later.
- The PIN is required to both create and verify a backup. If the PIN is forgotten, there is no backdoor — the backup is unrecoverable without the PIN.
- Restore does NOT require the node to be running; it works offline. If the node IS running, `CoreWalletMigration.inspect` provides an extra validity check.