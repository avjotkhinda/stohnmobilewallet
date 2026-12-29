# Threat model

## Trust boundaries

| Boundary | Trusted | Reason |
|---|---|---|
| **App storage** (shared prefs, files dir) | Partial | On a compromised or rooted device, an attacker with file-system access can read app-private files and memory, including the encrypted app-lock store, backup containers, address book, and wallet data. This is why the app is classified "not for real funds." |
| **Keystore PIN verifier** | High | The app stores a salted PBKDF2-HMAC-SHA256 record (210k iterations, 16-byte salt) inside `EncryptedSharedPreferences` under an Android Keystore key. No old unsalted digest is accepted. A new PIN must be exactly six digits and the input fields accept digits only; checking a PIN does not enforce the length, so a legacy four-digit PIN still unlocks until replaced. Verification happens in the app after decrypting the record, constant-time and followed by attempt throttling persisted across restarts with wall and monotonic clocks. On a rooted or compromised device the lock can still be bypassed. |
| **Runtime backend (PRoot / native)** | Medium | Bundled PRoot, loader and supporting `.so` files are hash-pinned in `RuntimeManifest` in the APK. Downloaded Core and Debian rootfs files are hash-pinned by the built-in pins or by a signed runtime manifest that updates them. A hash mismatch is a hard failure. PRoot runs with the same UID as the app; a rooted device can intercept its I/O. |
| **Network/RPC** | Low | RPC traffic travels over loopback only. The cookie-based auth scheme prevents unauthorized access, but a kernel-level network attacker on the same host could potentially intercept. |
| **Backup container** | Medium | AES-256-GCM encrypted. The encryption key derives from the user's separate backup password with scrypt (N=2^16, 64 MiB per guess, in v3; N=2^15 in the readable v2, PBKDF2 600k in the readable v1). The backup password is not the PIN and not the wallet passkey; the UI accepts letters, digits, spaces and symbols and requires at least ten characters, with a strength warning for short or simple passwords. The format is versioned (`STOHN-BACKUP-1` / `-2` / `-3`), and a header may only name the cost of its own version. Truncation and trailing-data authentication are enforced in `BackupCrypto` and `BackupVerifier`. Writes are atomic, and temporary cache copies are deleted after export, Test Backup and restore. |
| **Signing keys** | Offline | The APK release signing key is not stored on the device; it is kept offline and copied into CI only for a release job. The runtime manifest is signed with a separate ECDSA P-256 release key whose public half is pinned in `RuntimeManifest`. A key on the device would defeat these controls. |

## Attack surface summary

- **Rooted or compromised device**: an attacker can read app-private files and memory, bypass the
  app-lock UI, unzip backup containers, and intercept PRoot I/O. PIN verification and encryption
  provide defense-in-depth but cannot be relied upon against a hostile OS.
- **Malicious `.so` or runtime swap**: bundled PRoot libraries are pinned by SHA-256 in the APK's
  `RuntimeManifest`. Downloaded Core and Debian rootfs files are checked against the built-in pins
  or a newer signed runtime manifest. The update path is live: `RuntimeManifestTransport` fetches
  the signed v2 document over HTTPS (at most three redirects, each re-checked), and runtime
  archive downloads use the same manual redirect policy and shared HTTPS URL check.
  `SignedRuntimeManifest` verifies the ECDSA P-256 signature before parsing any field. Versions must
  rise above both the built-in version and the stored high-water mark, so an old signed document
  cannot roll pins back. A failed fetch or check declines the update and leaves the current pins
  unchanged; an invalid staged document is fatal where pins are resolved. A changed Debian pin
  re-extracts the rootfs, and a changed Core archive pin re-downloads and re-extracts Core even when
  the old binary still matches its stored digest.
- **Backup restoration**: the user picks a file through Android's document picker. `Test Backup`
  copies it to app cache, decrypts and unpacks there (never the wallet directory), checks the
  entry allowlist and size limits, and asks Core to inspect the wallet when the node runtime is
  running. A real restore verifies and shows the manifest details first, then imports through Core's
  migration path only after the user confirms. Labels are merged after the wallet import. A wrong
  password or damaged container fails before the destination is touched. Restore takes the send
  and wallet locks and refuses if the active network no longer matches the network selected with
  the backup.
- **Wallet passkey and backup password**: the wallet passkey protects spending in Core; the backup
  password protects the exported backup file; the PIN only gates the app UI. The UI accepts letters,
  digits, spaces and symbols for the passkey and backup password. A new wallet passkey must differ from the
  current one, and a successful change locks the wallet so the old unlocked session cannot spend.
  The old passkey no longer works after the change.
- **Notification content**: notification visibility is gated by `VISIBILITY_SECRET`; sensitive node sync details are redacted.

## Security goals (why the app is "not for real funds")

- PIN storage is KDF-hardened and encrypted in app-private prefs, but a rooted or compromised device
  can bypass the app lock or read data after decryption.
- Runtime downloads and artifacts are hash-pinned, and the signed runtime manifest covers new Core,
  Debian and peer pins; the bundled PRoot libraries are pinned in the APK. A compromised release
  signing key or a compromised device is outside what the app can prevent.
- Backup containers are encrypted under a separate backup password. A weak backup password can be
  guessed offline; losing the backup password makes the backup unrecoverable; a compromised device
  can read plaintext while a restore or backup is in progress.
- The wallet passkey is separate from the backup password and the app-lock PIN. Changing the wallet
  passkey requires the current passkey in the UI and locks the wallet afterwards.
- No remote signer or cloud sync; all state is local. This is a local-full-node prototype, not a
  production custody product.
