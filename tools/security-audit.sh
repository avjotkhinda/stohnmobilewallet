#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
fail(){ echo "SECURITY AUDIT: FAIL: $*" >&2; exit 1; }
pass(){ echo "SECURITY AUDIT: PASS: $*"; }
MANIFEST="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/RuntimeManifest.kt"
EMBED="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/EmbeddedLinuxRuntime.kt"
BACKEND="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/RuntimeBackend.kt"
NATIVE="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/NativeRuntime.kt"
WALLET_ARGS="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/WalletToolArgs.kt"
INSTALL="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/RuntimeInstaller.kt"
RPC="$ROOT/app/src/main/java/org/stohncoin/wallet/wallet/WalletRpc.kt"
NODE="$ROOT/app/src/main/java/org/stohncoin/wallet/core/NodeController.kt"
UI="$ROOT/app/src/main/java/org/stohncoin/wallet/ui/StohnWalletScreen.kt"
UIDIR="$ROOT/app/src/main/java/org/stohncoin/wallet/ui"
AM="$ROOT/app/src/main/AndroidManifest.xml"
BUILD="$ROOT/app/build.gradle.kts"
AUTH="$ROOT/app/src/main/java/org/stohncoin/wallet/security/AppAuthManager.kt"
PIN="$ROOT/app/src/main/java/org/stohncoin/wallet/security/PinHasher.kt"
THROTTLE="$ROOT/app/src/main/java/org/stohncoin/wallet/security/PinThrottle.kt"
MAIN="$ROOT/app/src/main/java/org/stohncoin/wallet/MainActivity.kt"
SERVICE="$ROOT/app/src/main/java/org/stohncoin/wallet/core/NodeService.kt"
[[ -f "$MANIFEST" && -f "$EMBED" && -f "$INSTALL" && -f "$RPC" && -f "$NODE" && -f "$UI" ]] || fail "required source file missing"
[[ -f "$AUTH" && -f "$PIN" && -f "$THROTTLE" && -f "$MAIN" && -f "$SERVICE" ]] || fail "app-lock source file missing"
! grep -R "v1.10.1\|termux/proot-distro/releases/download/v1.10.1" "$ROOT/app" "$ROOT/scripts" "$ROOT/.github" >/dev/null 2>&1 || fail "obsolete Debian source remains"
! grep -F 'android:usesCleartextTraffic="true"' "$AM" >/dev/null || fail "global cleartext traffic enabled"
NETSEC="$ROOT/app/src/main/res/xml/network_security_config.xml"
grep -F '<base-config cleartextTrafficPermitted="false"' "$NETSEC" >/dev/null || fail "network security config permits cleartext traffic by default"
grep -F '<domain includeSubdomains="false">127.0.0.1</domain>' "$NETSEC" >/dev/null || fail "local RPC cleartext is not permitted for 127.0.0.1"
grep -F 'android.permission.ACCESS_NETWORK_STATE' "$AM" >/dev/null || fail "network-state permission missing"
grep -F 'android:allowBackup="false"' "$AM" >/dev/null || fail "Android backup is enabled"
grep -F 'android:exported="false"' "$AM" >/dev/null || fail "foreground service exported"
! grep -E 'LD_LIBRARY_PATH.*nativeDir|nativeDir.*LD_LIBRARY_PATH' "$EMBED" >/dev/null || fail "Android native library directory leaked into glibc runtime"
grep -F 'PROOT_LOADER' "$EMBED" >/dev/null || fail "PRoot loader not configured"
grep -F 'RuntimeTemp.prepare' "$EMBED" >/dev/null || fail "PRoot temp directory is not scoped to its own cache folder"
grep -F 'RuntimeTemp.purge' "$EMBED" >/dev/null || fail "PRoot temp directory is never cleaned up"
# The installer hashes the four PRoot libraries and the launcher checked them again on every start.
# The digest is shared now, so the removal of the second read is guarded here: a revert to
# artifactSha256() in either place would read tens of megabytes twice per start again.
grep -F 'RuntimeArtifactDigests.sha256' "$EMBED" >/dev/null \
  || fail "the launcher re-reads the PRoot libraries the installer already hashed"
grep -F 'RuntimeArtifactDigests.sha256' "$INSTALL" >/dev/null \
  || fail "the installer does not share its native-library digest with the launcher"
grep -F 'is NativeLaunch.Ready' "$BACKEND" >/dev/null || fail "backend factory does not gate the native runtime on a verified binary"
grep -F 'NativeLaunch.requireReady' "$NATIVE" >/dev/null || fail "native backend does not re-verify its pins before exec"
grep -F 'KeyExportGuard.requireWalletToolCommand' "$WALLET_ARGS" >/dev/null || fail "key export guard is not in the shared wallet tool argument builder"
grep -F 'rpcallowip=127.0.0.1' "$BACKEND" >/dev/null || fail "RPC allowlist is not loopback-only"
grep -F 'rpcbind=127.0.0.1' "$BACKEND" >/dev/null || fail "RPC bind is not loopback-only"
grep -F 'RuntimeManifestTransport.isAllowedDownloadUrl' "$INSTALL" >/dev/null \
  || fail "runtime installer lacks the shared HTTPS URL policy"
grep -F 'instanceFollowRedirects = false' "$INSTALL" >/dev/null \
  || fail "runtime installer lets the platform follow redirects unchecked"
grep -F 'redirect left HTTPS' "$INSTALL" >/dev/null \
  || fail "runtime installer accepts a redirect off HTTPS"
grep -F 'Integrity check failed' "$INSTALL" >/dev/null || fail "runtime integrity verification missing"
grep -F 'safeArchivePath' "$INSTALL" >/dev/null || fail "archive path validation missing"
grep -F 'safeLinkTarget' "$INSTALL" >/dev/null || fail "symlink containment validation missing"
grep -F 'MAX_EXTRACTED_BYTES' "$INSTALL" >/dev/null || fail "extraction size limit missing"
grep -F 'MAX_ARCHIVE_ENTRIES' "$INSTALL" >/dev/null || fail "archive entry limit missing"
grep -F 'walletpassphrasechange' "$RPC" >/dev/null || fail "wallet passphrase change RPC missing"
grep -F 'encryptwallet' "$RPC" >/dev/null || fail "wallet encryption RPC missing"
grep -F 'passphrase.fill' "$RPC" >/dev/null || fail "RPC passphrase wipe missing"
grep -R -E 'replace\(0, length, ""\)' "$UIDIR" >/dev/null || fail "UI passphrase clearing missing"
# A damaged pending record refuses every send, so it needs a way out that is the user's decision
# and not a lookup's: the clear asks the wallet once more and keeps the raw text instead of
# deleting the only evidence that a payment may exist.
PENDING="$ROOT/app/src/main/java/org/stohncoin/wallet/core/PendingSend.kt"
grep -F 'discardCorruptPendingSends' "$NODE" >/dev/null \
  || fail "a damaged pending record has no user-confirmed way out"
grep -F 'fun discardCorrupt()' "$PENDING" >/dev/null \
  || fail "clearing a damaged pending record does not keep the damaged text"
grep -F 'store.recordReplacement(pending)' "$NODE" >/dev/null \
  || fail "a fee bump does not persist its replacement relationship before broadcast"
BACKUPCLEAN="$ROOT/app/src/main/java/org/stohncoin/wallet/wallet/BackupStagingCleanup.kt"
for prefix in 'stohn-backup-' 'stohn-restore-' 'stohn-verify-' 'wallet-import-' 'backup-verify'; do
  grep -F "\"$prefix\"" "$BACKUPCLEAN" >/dev/null \
    || fail "backup staging cleanup misses the $prefix temp prefix"
done
grep -F '(?:part|migrate)' "$BACKUPCLEAN" >/dev/null \
  || fail "hidden BackupCrypto temp cleanup is missing"
grep -F 'purgeCoreSnapshots' "$BACKUPCLEAN" >/dev/null \
  || fail "Core wallet snapshot cleanup is missing"
grep -F 'purgeMigrationWorkspaces' "$BACKUPCLEAN" >/dev/null \
  || fail "wallet migration workspace cleanup is missing"
grep -F 'BackupStagingCleanup.purgeCoreSnapshots' "$MAIN" >/dev/null \
  || fail "MainActivity never purges stale Core wallet snapshots"
grep -F 'BackupStagingCleanup.purgeMigrationWorkspaces' "$MAIN" >/dev/null \
  || fail "MainActivity never purges stale wallet migration workspaces"
grep -F 'BackupStagingCleanup.purgeMigrationWorkspaces' "$NODE" >/dev/null \
  || fail "NodeController never purges stale wallet migration workspaces before Core starts"
UI_SEND="$ROOT/app/src/main/java/org/stohncoin/wallet/ui/SendReceiveScreens.kt"
grep -F 'Clear the damaged record' "$UI_SEND" >/dev/null \
  || fail "the send screen offers no way to clear a damaged pending record"
grep -F 'walletMutex' "$NODE" >/dev/null || fail "wallet operation serialization missing"
! grep -F 'edit { putString(walletNameKey' "$NODE" >/dev/null \
  || fail "a failed restored-wallet load overwrites the active wallet"
grep -F 'password.fill' "$NODE" >/dev/null || fail "backup password wipe missing in NodeController"
grep -F 'scopeLock' "$NODE" >/dev/null || fail "network and wallet scope is not captured together"
grep -F 'expectedNetwork' "$NODE" >/dev/null || fail "restore does not check the network selected with the backup"
grep -F 'pending.network' "$UI" >/dev/null || fail "restore UI does not refuse a changed network"
grep -F 'keepDebugSymbols += "**/*.so"' "$BUILD" >/dev/null || fail "native packaging hardening missing"
if grep -R -nE 'TODO|FIXME|XXX' "$ROOT/app/src/main/java" >/tmp/stohn_todos.txt 2>/dev/null; then
  echo "SECURITY AUDIT: NOTICE: TODO/FIXME markers remain:"
  head -20 /tmp/stohn_todos.txt
fi
grep -F 'PBKDF2WithHmacSHA256' "$PIN" >/dev/null || fail "app-lock PIN is not PBKDF2-HMAC-SHA256"
grep -F 'SecureRandom' "$PIN" >/dev/null || fail "app-lock PIN salt is not randomly generated"
grep -F 'MessageDigest.isEqual' "$PIN" >/dev/null || fail "app-lock PIN comparison is not constant time"
grep -F 'PinThrottle.afterFailure' "$AUTH" >/dev/null || fail "app-lock PIN throttling is not persisted"
grep -F 'PinThrottle.isBlocked' "$AUTH" >/dev/null || fail "app-lock PIN throttling is not enforced"
grep -F 'if (enabled && !hasPin(store))' "$AUTH" >/dev/null || fail "biometric unlock can be enabled without a PIN"
# The guard lives in the store-based core, so the Context entry point must delegate to it rather
# than developing a second, unchecked path.
grep -F 'setBiometricEnabled(prefs(context), enabled)' "$AUTH" >/dev/null \
  || fail "context entry point bypasses the biometric PIN guard"
grep -F 'FLAG_SECURE' "$MAIN" >/dev/null || fail "FLAG_SECURE missing: wallet content would appear in recents"
! grep -F 'clearFlags' "$UI" >/dev/null || fail "a wallet screen clears FLAG_SECURE: content could appear in screenshots or recents"
! grep -F 'systemDialogInFlight' "$MAIN" >/dev/null \
  || fail "MainActivity unlocks unconditionally after a picker or scanner instead of using the grace check"
grep -F 'VISIBILITY_SECRET' "$SERVICE" >/dev/null || fail "node notification is not redacted on the lock screen"
[[ ! -f "$ROOT/app/src/main/java/org/stohncoin/wallet/security/WalletKeystore.kt" ]] || fail "unused WalletKeystore class reappeared"
[[ ! -f "$ROOT/app/src/main/java/org/stohncoin/wallet/wallet/WalletManager.kt" ]] || fail "unused WalletManager class reappeared"
grep -F 'android:authorities="${applicationId}.fileprovider"' "$AM" >/dev/null || fail "FileProvider authority missing"
grep -F 'android:exported="false"' "$AM" >/dev/null || fail "manifest has an exported component"
[[ -f "$ROOT/app/src/main/res/xml/file_paths.xml" ]] || fail "FileProvider paths file missing"
grep -F 'path="qr-share/"' "$ROOT/app/src/main/res/xml/file_paths.xml" >/dev/null || fail "QR share path is not confined to its cache directory"
UPDATER="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/SignedRuntimeManifest.kt"
[[ -f "$UPDATER" ]] || fail "runtime manifest updater missing"
grep -F 'SignedRuntimeManifest.effective' "$BACKEND" >/dev/null || fail "backend factory does not resolve pins through the signed update path"
grep -F 'SignedRuntimeManifest.effective' "$INSTALL" >/dev/null || fail "runtime installer does not use the staged pins"
grep -F 'Signature.getInstance' "$UPDATER" >/dev/null || fail "runtime manifest is not signature-checked"
grep -F 'is not newer than the built-in' "$UPDATER" >/dev/null || fail "runtime manifest downgrade is not refused"
grep -F 'Runtime manifest release key is not configured' "$UPDATER" >/dev/null || fail "unconfigured release key must refuse documents"
TRANSPORT="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/RuntimeManifestTransport.kt"
[[ -f "$TRANSPORT" ]] || fail "runtime manifest transport missing"
grep -F 'RuntimeManifest.MANIFEST_URL' "$TRANSPORT" >/dev/null || fail "manifest transport does not take its endpoint from RuntimeManifest"
grep -F 'instanceFollowRedirects = false' "$TRANSPORT" >/dev/null || fail "manifest transport lets the platform follow redirects unchecked"
grep -F 'redirect left HTTPS' "$TRANSPORT" >/dev/null || fail "manifest transport accepts a redirect off HTTPS"
grep -F 'MAX_REDIRECTS' "$TRANSPORT" >/dev/null || fail "manifest redirect limit missing"
grep -F 'SignedRuntimeManifest.verifyDocument' "$TRANSPORT" >/dev/null || fail "manifest transport does not verify before staging"
grep -F 'SignedRuntimeManifest.stage' "$TRANSPORT" >/dev/null || fail "manifest transport bypasses the verified staging path"
! grep -F 'UPDATE_FILE' "$TRANSPORT" >/dev/null || fail "manifest transport writes the staged manifest itself"
grep -F 'RuntimeManifestTransport.refresh' "$MAIN" >/dev/null || fail "app never attempts a runtime manifest update"
# App updates must adapt app-managed state without ever reaching the data directory that holds
# wallets, chain and backups. The update path takes preferences and cache only, and it runs on
# every start before the node reads stored state.
APP_UPDATE="$ROOT/app/src/main/java/org/stohncoin/wallet/core/AppUpdate.kt"
[[ -f "$APP_UPDATE" ]] || fail "app update migration source missing"
grep -F 'AppUpdate.apply' "$MAIN" >/dev/null || fail "app update migration steps never run"
grep -F 'KEY_LAST_VERSION_CODE' "$APP_UPDATE" >/dev/null || fail "app update does not record the installed build"
grep -F 'cacheDir' "$APP_UPDATE" >/dev/null || fail "app update steps do not target the disposable cache"
! grep -F 'filesDir' "$APP_UPDATE" >/dev/null || fail "app update steps can reach the wallet files directory"

# Findings SMA-04, SMA-05, SMA-06 and SMA-08 from the 2026-12-09 repeat audit. Each guard reads the
# line that makes the control real, so a rewrite that drops it fails here rather than in the next
# audit: the read limits are applied while reading, the encoder buffer is cleared, and the ordinary
# jobs declare read-only permissions instead of inheriting whatever the repository default is.
LOCALRPC="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/LocalRpc.kt"
UTF8="$ROOT/app/src/main/java/org/stohncoin/wallet/security/Utf8Chars.kt"
BACKUPFILE="$ROOT/app/src/main/java/org/stohncoin/wallet/wallet/WalletBackupManager.kt"
WORKFLOW="$ROOT/.github/workflows/android-build.yml"
grep -F 'MAX_COOKIE_BYTES' "$LOCALRPC" >/dev/null || fail "RPC cookie size cap missing"
# Findings F-04 to F-09 from the deep audit. The RPC client must dial the loopback literal (a name
# is resolved before connecting), child-process output must be capped, the high-water mark must be
# renamed into place, and the address-book key log must not claim a plaintext fallback it refuses.
grep -F 'URL("http://127.0.0.1:' "$LOCALRPC" >/dev/null || fail "RPC client does not dial the loopback literal"
! grep -F 'http://localhost:' "$LOCALRPC" >/dev/null || fail "RPC client still dials the localhost name"
PROCESS="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/ProcessRunner.kt"
ADDRESSKEY="$ROOT/app/src/main/java/org/stohncoin/wallet/security/AddressBookKey.kt"
grep -F 'MAX_CAPTURED_BYTES' "$PROCESS" >/dev/null || fail "child-process output is not bounded"
grep -F 'HIGH_WATER_FILE.part' "$UPDATER" >/dev/null || fail "runtime manifest high-water mark is not written atomically"
grep -F 'encrypted writes are refused' "$ADDRESSKEY" >/dev/null \
  || fail "address-book key log still claims a plaintext fallback"
grep -F 'readLimited(it, MAX_RESPONSE_BYTES)' "$LOCALRPC" >/dev/null || fail "RPC response size cap is not applied"
grep -F 'wipe(encoded)' "$UTF8" >/dev/null || fail "UTF-8 encoder buffer is not cleared"
grep -F 'copyLimited(zip, baos, MAX_LABELS_BYTES, "Backup labels.json")' "$BACKUPFILE" >/dev/null \
  || fail "labels size limit is not enforced while streaming"
# Container v3 is the scrypt N=2^16 (64 MiB) work factor. A drop back to 2^15, a v2 file the reader
# no longer dispatches on, or a lost migration path would silently undo the hardening.
BACKUPCRYPTO="$ROOT/app/src/main/java/org/stohncoin/wallet/wallet/BackupCrypto.kt"
grep -F 'private const val LOG_N_V3 = 16' "$BACKUPCRYPTO" >/dev/null || fail "backup container v3 work factor is not 2^16"
grep -F 'private const val LOG_N_V2 = 15' "$BACKUPCRYPTO" >/dev/null || fail "backup container v2 work factor changed"
grep -F 'magic.contentEquals(MAGIC_V2)' "$BACKUPCRYPTO" >/dev/null || fail "v2 backup containers are no longer readable"
grep -F 'fun migrateToLatest(' "$BACKUPCRYPTO" >/dev/null || fail "older backup containers can no longer be migrated"
# A migration nothing can reach is dead code: an old v2 file on a phone would stay at 32 MiB per
# guess forever. Test Backup is the path, so both the app-layer call and its button must exist.
grep -F 'fun upgradeWalletBackup(' "$NODE" >/dev/null || fail "the app has no path that upgrades an older backup"
grep -R -F 'backupUpgradeLauncher.launch' "$UIDIR" >/dev/null || fail "the backup upgrade has no button in the UI"
readonly_jobs=$(grep -c '^      contents: read$' "$WORKFLOW" || true)
(( readonly_jobs == 5 )) || fail "only $readonly_jobs of the five read-only jobs declare permissions: contents: read"
# Only the release job may write contents: when STOHN_RELEASE_RECORD_TOKEN is unset it pushes the
# record branch and opens the record pull request with the runner's token. No other job may write.
writable_jobs=$(grep -c '^      contents: write$' "$WORKFLOW" || true)
(( writable_jobs == 1 )) || fail "$writable_jobs jobs ask for contents: write; only the release job may, for the record branch"
# The block is read into a variable first: "awk | grep -q" lets grep exit early, and pipefail then
# turns awk's SIGPIPE into a failure that depends on timing rather than on the file.
release_block=$(awk '/^  [A-Za-z0-9_-]+:$/ { in_release = ($0 == "  release:") } in_release' "$WORKFLOW")
grep -q '^      contents: write$' <<<"$release_block" \
  || fail "contents: write is not on the release job, which needs it only for the record branch"
# The new gates (doc names and script modes) are only effective if the workflow still runs them;
# a step dropped from android-build.yml would let a renamed or non-executable script land uncaught.
for required_gate in tools/security-audit.sh tools/verify-doc-names.sh tools/verify-script-modes.sh; do
  grep -F "$required_gate" "$WORKFLOW" >/dev/null || fail "$required_gate is not wired into android-build.yml"
done
pass "security and containment checks"
