# Device-level security verification checklist

The audit recommends checks that a JVM unit test cannot prove: RPC isolation on a real device,
lock-screen behaviour, and recovery of real payments and backups when the node or app is killed.
This page is the plan for those checks and the results table. **None of these checks have been run
on a physical device yet.** Until they pass, `SECURITY.md` keeps them as known gaps. This includes
the legacy-PIN upgrade prompt (AUTH-03): its flag lifecycle is covered by JVM tests, but the
upgrade install, prompt and PIN-change flow have not run on a phone. It also includes the
storage-full (ENOSPC) and sync-recovery checks S1–S11: their JVM tests use fake RPC errors and
Robolectric preferences, not real Core, SQLite or Android storage.

The existing lock-screen and biometric plans are still the detailed reference for those areas:

- `docs/APP_LOCK_DEVICE_MATRIX.md` has the PIN throttle rows, clock-change steps and reboot steps.
- `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md` has checks B1–B9 for biometric unlock.
- `docs/RECOVERY.md` describes the expected recovery paths.

## Before you start

- Use a spare device with no real funds. For payment tests, use testnet or a controlled node and a
  very small amount. Back up the wallet first.
- Use the debug APK built from `main` (`./gradlew :app:assembleDebug`) for checks that inspect app
  files with `adb run-as`. A release APK is not debuggable. Write down the commit and versionName.
- Keep a second device on the same Wi-Fi network for the isolation checks.
- Do not record PASS for a check you did not see. Use `NOT RUN` when a fault cannot be reproduced.
- Clear the app's data between rows, except where persistence across restart or kill is the point.

Common setup:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop org.stohncoin.wallet
```

## Part 1 — RPC and P2P isolation

Expected from the code: Core RPC binds to `127.0.0.1` only, uses a fresh random loopback port on
each start, requires the per-instance `.cookie` for authentication, and disables inbound P2P by
default (`listen=0`). `rpcbind` is set in both the `[main]` and `[test]` sections of `stohn.conf`.

| ID | Check | How to run | Pass condition |
| --- | --- | --- | --- |
| R1 | Loopback-only configuration | Start the node. Read the config: `adb exec-out run-as org.stohncoin.wallet cat files/fullmode/stohn-data/stohn.conf` | `listen=0` by default, `rpcallowip=127.0.0.1`, and `rpcbind=127.0.0.1` under both `[main]` and `[test]`. No `0.0.0.0` or `::` bind. |
| R2 | Listening socket is loopback-only | Find Core's RPC port in the process arguments (`adb shell ps -A -o PID,ARGS \| grep stohncoind`, look for `-rpcport=<port>`). Inspect listening sockets with `adb shell ss -ltn` if available, or `adb shell cat /proc/net/tcp` and `/proc/net/tcp6` (`0100007F` is `127.0.0.1`). | The RPC port listens only on `127.0.0.1` or `::1`, never on a LAN or wildcard address. |
| R3 | Not reachable from the LAN | From the second device on the same Wi-Fi, try the phone's Wi-Fi IP and the RPC port: `nc -vz -w 3 <phone-wifi-ip> <rpc-port>` or `curl --max-time 3 http://<phone-wifi-ip>:<rpc-port>/` | Connection refused or timeout. Any HTTP response or successful connection is FAIL. |
| R4 | RPC requires cookie authentication | On the host, forward to the device's loopback RPC port: `adb forward tcp:18080 tcp:<rpc-port>`. Send a request without the cookie: `curl -i --max-time 3 -X POST http://127.0.0.1:18080/ -H 'Content-Type: application/json' -d '{"jsonrpc":"1.0","id":"test","method":"getblockchaininfo","params":[]}'`. Then run `adb forward --remove tcp:18080`. | HTTP 401 or 403, with no blockchain result. This checks authentication only; R3 checks LAN isolation. Do not leave the forward active. |
| R5 | RPC port changes each start and the old port closes | Stop and start the node from Node Status. Compare the `-rpcport` value and socket table before and after. | The port is different, the old port is no longer listening, and the new one is still loopback-only. |
| R6 | Inbound P2P is off by default | With the default setting, read `stohn.conf` (`listen=0`) and check Transactions/Node Status or `getpeerinfo` output for inbound peers. From the second LAN device, try to connect to the phone's Core P2P port. | No listening P2P socket is reachable from the LAN, and no peer reports `inbound: true`. |
| R7 | Inbound P2P opt-in is testable separately | If inbound P2P is enabled in Node Status, confirm `listen=1`. Find the actual listening P2P socket and try to connect from the second LAN device using the phone's Wi-Fi IP. Also record an outbound peer connection. Repeat from a different network (for example mobile data) to check carrier NAT and router firewall. | Record the listening socket and the external reachability result separately. A working outbound peer connection is **not** proof that inbound connections work. Turn inbound P2P off after the test. |

### RPC and P2P results

| Check | Device, Android, build | Result (PASS/FAIL/NOT RUN) | What you saw (socket, port, response, network path) |
| --- | --- | --- | --- |
| R1 Config |  |  |  |
| R2 Loopback bind |  |  |  |
| R3 LAN unreachable |  |  |  |
| R4 Cookie required |  |  |  |
| R5 Port rotation |  |  |  |
| R6 Inbound off |  |  |  |
| R7 Inbound opt-in |  |  |  |

## Part 2 — Lock-screen behaviour

The detailed steps are in `docs/APP_LOCK_DEVICE_MATRIX.md` (PIN throttle, clock changes, reboot) and
`docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md` (biometric checks B1–B9). This table is the combined device
pass for the behaviour the audit names.

| ID | Check | Reference and short procedure | Pass condition |
| --- | --- | --- | --- |
| L1 | Cold start is locked | Set a six-digit PIN. Force-stop and reopen the app. | Lock screen appears first; no wallet balance, addresses or transactions are visible before unlock. |
| L2 | Background grace works | Set Re-lock App to Immediately, 30 seconds and 2 minutes in turn. Background the app for less and more than each grace, then return. | Locked after the grace; not locked inside it. |
| L3 | Recents and screenshots are blocked | With the app open on wallet and backup screens, try a screenshot and open the recent-apps view. | Screenshot is blocked and the recents preview does not show wallet content (`FLAG_SECURE`). |
| L4 | Wrong PIN throttling, reboot and clock changes | Run the rows in `docs/APP_LOCK_DEVICE_MATRIX.md`: five free attempts, then the 30 s delay and doubling cap; force-stop, reboot and move the clock ±1 day during a block. | Throttle persists across kills and reboots; moving the clock either way neither shortens nor stretches the block. |
| L5 | Biometric cancel and failure | Run B2 in `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`. Cancel the prompt, then fail the biometric several times. | App stays locked, shows no wallet data, and the PIN still unlocks. |
| L6 | Enrollment change, upgrade and device credential | Run B5, B6 and B7 in `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`. | New enrollment does not let an old key open the app; upgrade does not require re-setup; device-credential-only case shows the expected message and keeps the PIN path. |
| L7 | Process death with biometric | Run B8 in `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`: force-stop on the lock screen and while the prompt is open. | Relaunch stays locked; no unlock is granted. |
| L8 | Reboot before first unlock | Run B9 in `docs/BIOMETRIC_ON_DEVICE_CHECKLIST.md`: reboot, unlock the phone's own lock screen, open the wallet. | Wallet stays locked until the app's own unlock succeeds. |
| L9 | Guided setup and an unencrypted wallet | Fresh install: name the wallet, skip the backup, the passkey and the app lock, then finish. Open the wallet screen and try to send. | The first wallet gets the name the user typed. The passkey offer can be declined with **Not now**, Back or a tap outside, and it returns on the next start while that wallet has no passkey. Sending from an unencrypted wallet is allowed only after a clear warning on the send screen and in setup; the wallet file stays unencrypted. |
| L10 | Passkey change locks the wallet | Set or change the wallet passkey, then try to send without unlocking. | The old unlocked session is gone; the next send requires the new passkey. |
| L11 | Legacy four-digit PIN still unlocks after upgrade | Install an older build, set a four-digit PIN, then install the current build over it without clearing data. Enter the four-digit PIN on the lock screen. | The four-digit PIN is accepted and opens the wallet. No upgrade prompt appears on the lock screen, and no wallet data is visible before unlock. |
| L12 | Legacy-PIN prompt appears after unlock and can be dismissed | Unlock with the legacy PIN and check the prompt text, buttons, dismissal and return after force-stop. | Prompt says the PIN is shorter than six digits, the current PIN still works and the user will not be locked out. **Later**, Back and tapping outside dismiss it. The old PIN still works. The prompt returns after a new unlock, activity recreation or process restart. |
| L13 | Upgrade now opens the six-digit PIN dialog and enforces the current PIN and six-digit rule | Tap **Upgrade now**, then test a wrong current PIN, short/mismatched new PINs and a valid six-digit change. | The **Change App Lock PIN** dialog opens directly and the prompt is dismissed. A wrong current PIN is refused and counts toward the throttle. New PIN must be six digits and match. A valid change saves the new PIN, clears the prompt, and the old four-digit PIN is refused. |
| L14 | Legacy PIN throttle still applies after upgrade | On the upgraded build before changing the PIN, enter a wrong four-digit PIN until blocked; force-stop during the block; then unlock with the correct legacy PIN after the block ends. | Five free wrong attempts, the sixth blocks; force-stop does not clear the block; correct legacy PIN works after the delay. A block is not bypassed by reopening the app. |
| L15 | Biometric-only unlock after upgrade reviews the PIN | Upgrade a build with a legacy four-digit PIN and biometric unlock on. Unlock only with biometric first, then lock and unlock with the legacy PIN, then change to six digits and unlock with biometrics again. | After the biometric-only unlock, **Review your PIN** appears; **Upgrade now** opens **Change App Lock PIN**. After a PIN unlock, a short PIN shows **Upgrade your PIN**. Changing to six digits clears the prompt, and the next biometric-only unlock shows no prompt. |

### Lock-screen results

| Check | Device, Android, build | Result (PASS/FAIL/NOT RUN) | What you saw (screen, message, seconds left) |
| --- | --- | --- | --- |
| L1 Cold start |  |  |  |
| L2 Grace period |  |  |  |
| L3 Recents/screenshots |  |  |  |
| L4 Throttle/reboot/clock |  |  |  |
| L5 Biometric cancel/fail |  |  |  |
| L6 Enrollment/upgrade/credential |  |  |  |
| L7 Process death |  |  |  |
| L8 Reboot |  |  |  |
| L9 Unencrypted-wallet warning |  |  |  |
| L10 Passkey change |  |  |  |
| L11 Legacy PIN unlocks after upgrade |  |  |  |
| L12 Prompt text and dismissal |  |  |  |
| L13 Upgrade now and PIN change |  |  |  |
| L14 Legacy PIN throttle |  |  |  |
| L15 Biometric-only upgrade review |  |  |  |

### Legacy-PIN upgrade checks — exact procedure

These checks cover AUTH-03. The unit tests pin the flag lifecycle only; they do not prove that an
older wallet upgrades in place, that the Keystore store survives the install, or that the Compose
dialog and Settings flow work on a phone.

Setup for L11–L14:

1. Build an older debug APK from 0ace1c9 up to just before `94789eb` (the last build with the
   four-digit PIN floor and the current salted PBKDF2 record), with the same debug signing key.
   Build the current debug APK from `main`. Write down both commits and `versionName` values.
2. Install the older APK, set the app-lock PIN to `1234` through Settings → Security → App Lock
   (PIN), and confirm that `1234` unlocks the app. Do not clear app data.
3. Install the current APK over it: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
4. Force-stop the app: `adb shell am force-stop org.stohncoin.wallet`. Open it again. The lock
   screen must be the first screen.

L11:

1. On the lock screen, confirm the Unlock button enables with four digits. A prompt must not be
   visible before unlock, and no balance, address or transaction may be visible.
2. Enter `1234` and unlock. Record the result.
3. **Pass:** the lock screen accepts four digits and `1234` opens the wallet. **FAIL:** a legacy
   four-digit PIN is refused, or the prompt or wallet data appears before unlock.

L12:

1. After the legacy PIN unlock, record the dialog title and text. **Pass:** title is **Upgrade
   your PIN**; the text says the PIN was set by an older version, is shorter than six digits,
   the current PIN still works until changed, and the user will not be locked out.
2. Press **Later**. **Pass:** the dialog closes, the wallet home screen is usable, and the legacy
   PIN still unlocks after locking the app.
3. Check that a screenshot is blocked and the recents preview hides wallet content while the
   prompt is open (the same `FLAG_SECURE` as L3).
4. Force-stop and relaunch, then unlock with `1234`. Also rotate the device after dismissing the
   prompt, if rotation is enabled. **Pass:** the prompt returns after the new unlock, after
   activity recreation and after process restart; dismissal is not stored permanently.
5. Background the app past the re-lock grace and return. **Pass:** the lock screen appears and the
   prompt is not shown until the app is unlocked again.
6. Repeat dismissal with Back and by tapping outside the dialog. **Pass:** each dismisses the
   prompt for that screen without changing the stored PIN.

L13:

1. Unlock with `1234`, then tap **Upgrade now** on the prompt. **Pass:** the prompt closes and
   the **Change App Lock PIN** dialog opens directly; Settings → Security is behind it.
2. Check the dialog title is **Change App Lock PIN** and it shows **Current PIN**, **New PIN (6
   digits)** and **Confirm PIN**. Cancel it and confirm the Security page is still open and the
   prompt does not return on its own.
3. Enter a wrong current PIN such as `0000` and a valid new PIN `123456` twice, then tap **Change
   PIN**. **Pass:** the dialog shows **Incorrect current PIN**, the PIN is not changed, and `1234`
   still unlocks. Five wrong current PINs must lead to **Too many attempts. Try again in N
   seconds.** and no change. After this block, wait for the delay or clear app data if you restart
   the whole pass.
4. Unlock again and open the same dialog. Enter the legacy current PIN `1234`. Try a five-digit
   new PIN, a seven-digit new PIN, mismatched entries, and letters or symbols. **Pass:** the
   fields accept digits only and stop at six digits; a short, long or mismatched new PIN shows
   **PINs must match and be 6 digits** and the PIN is not changed.
5. Enter current PIN `1234` and new PIN `654321` twice, then tap **Change PIN**. **Pass:** toast
   **PIN changed successfully**, the dialog closes, the App Lock row shows **Enabled · PIN
   ••••**, and the prompt does not return while the screen stays open.
6. Force-stop, reopen and try `1234`. **Pass:** the four-digit PIN is refused. Try `654321`.
   **Pass:** the new PIN unlocks, no **Upgrade your PIN** prompt appears, and it still does not
   appear after one more force-stop and unlock.

L14:

1. Start again from the upgraded build with the legacy four-digit PIN still active. On the lock
   screen enter a wrong four-digit PIN until the app blocks. **Pass:** five attempts show
   **Incorrect PIN**, the sixth shows **Too many attempts** with a delay of about 30 seconds.
2. Force-stop during the block and reopen. Enter `1234`. **Pass:** the correct legacy PIN is
   refused while the block remains, and works only after the block ends.
3. Do the clock and reboot steps from L4 once with the legacy PIN if the build supports them.
   **Pass:** the block is not shortened by a clock change or reboot, as in L4.

L15:

1. On the older build set PIN `1234`, turn Biometric Unlock on, and confirm biometric unlock
   works. Install the current build over it without clearing data.
2. Force-stop and unlock using only biometrics. **Pass:** **Review your PIN** appears, because
   the stored PIN has not yet been checked under the six-digit rule. Tap **Upgrade now** and
   confirm the **Change App Lock PIN** dialog opens directly, then dismiss it without changing.
3. Lock, choose the PIN fallback, and unlock with `1234`. **Pass:** the legacy PIN works and
   **Upgrade your PIN** appears after this PIN unlock. Lock and unlock with biometrics again.
   **Pass:** **Upgrade your PIN** still appears because the stored PIN is still short.
4. Tap **Upgrade now**, change the PIN to `654321`, then force-stop and unlock using only
   biometrics. **Pass:** no **Review your PIN** or **Upgrade your PIN** prompt appears.
5. Repeat steps 1–3 with a six-digit PIN on the older build (if that older build allows it).
   **Pass:** biometric-only unlock shows **Review your PIN** once; after a six-digit PIN unlock,
   the review prompt does not return.

## Part 3 — Real-node recovery scenarios

These checks exercise Core, the wallet file and app storage together. Unit tests cover the data
logic; these runs prove the full app path on a device. Use a spare wallet and small amounts. The
app never retries an ambiguous broadcast automatically, and a pending record is written before the
broadcast.

| ID | Scenario | Procedure | Pass condition |
| --- | --- | --- | --- |
| N1 | Kill before broadcast | Estimate the fee and open the confirmation dialog. Force-stop the app before pressing **Send**. Relaunch and check Transactions. | No payment left the wallet and no pending record appears. |
| N2 | Kill during or right after broadcast | Tap **Send**, then force-stop immediately (`adb shell am force-stop org.stohncoin.wallet`). Relaunch and open Transactions and Send. Repeat several times if needed to catch the window. | Either the wallet lists exactly one matching transaction and the record settles, or the send screen shows **Outcome unknown** and keeps sending blocked. No automatic second payment. If the timing cannot be hit, record `NOT RUN`, not PASS. |
| N3 | Timeout after Core accepted the payment | Use a controlled network-fault setup, or the kill window in N2, so Core accepts the transaction but the app never receives the reply. Check the wallet and the network. | Exactly one transaction exists. The form blocks a second send until the wallet reports the exact txid or the user resolves the record after checking Transactions. |
| N4 | Concurrent send attempts | Open Send, reach the confirmation, then tap **Send** twice as fast as possible (or run two callers against the same gateway in a test build). | Core finalizes and broadcasts once. The second attempt is refused by the lock/pending gate, and Transactions shows one payment. |
| N5 | RBF replacement and linkage | Confirm the dialog shows **Replaceable: Yes (RBF)**. Send a small payment and leave it unconfirmed. In Transaction details verify the RBF status is reported. Use **Increase fee** to replace it, then repeat with a second wallet or controlled Core node and force-stop the app during the replacement broadcast. | The original and replacement are linked; only one confirms; the pending record names both txids before broadcast and settles only by the replacement txid or a conflicted/abandoned original, never by a lookalike payment. An unknown replacement outcome keeps later sends blocked. |
| N6 | Chain reorg / confirmation change | On a disposable testnet or controlled node, confirm a small payment, then reorganize the chain so the transaction drops out or returns to unconfirmed. Watch the app through the change. | Confirmations update to match the node. A dropped transaction does not leave a false pending/settled state, and no automatic duplicate payment is created. Record the exact chain setup; if a reorg cannot be produced, record `NOT RUN`. |
| N7 | Restart while pending reconciles | With an unresolved pending payment on screen, force-stop and relaunch the app. Open Transactions, then return to Send. | The pending record survives the restart, still blocks a new send, and clears only when the wallet lists the exact txid or the user resolves it after the wallet answers. |
| N8 | Mixed valid and malformed pending entry | On a debug build, force-stop the app. Read `shared_prefs/stohn_wallet.xml` with `adb exec-out run-as org.stohncoin.wallet cat shared_prefs/stohn_wallet.xml`. In the pending value for the active wallet (`pending_send_intents_<NETWORK>_<wallet>`, or the older unsuffixed `pending_send_intents` when no scoped value exists), put one valid object and one malformed object, keeping valid XML escaping. Copy the file back under `run-as` and relaunch. | The send screen says **Payment record damaged** and sends are blocked. The original text is unchanged on disk. Clearing is offered only after the user confirms and the wallet answers; the damaged text is kept under the scoped `_damaged` key (or `damaged_send_intents` for an older unsuffixed record). |
| N9 | Truncated pending record | As in N8, set the pending value for the active wallet (or the older unsuffixed `pending_send_intents` when no scoped value exists) to a truncated JSON array such as `[{&quot;recipient&quot;:&quot;`. Relaunch. | Same damaged-record block as N8; no partial list is used; clearing keeps the raw text and unblocks only after the wallet answers. |
| N10 | Backup tamper and wrong password | Export a backup. Make copies and modify one byte, reorder or cut off the end of another. Try **Test Backup** and restore with a wrong password, a modified copy, a truncated copy and the good copy. | Every modified, truncated and wrong-password attempt fails without touching the live wallet; the good copy verifies and restores. |
| N11 | Restore merges labels and metadata | Save address labels and receive addresses, export, change the wallet (add a new label), then restore the backup. Check the restore result details. | Labels and receive addresses from the backup are applied to the restored wallet only; other wallets' labels and lists are unchanged. Later labels for other addresses in the restored wallet are kept, wallet name/creation height are shown, and any omission is reported rather than silently dropped. |
| N13 | Wallet and network separation | Create two wallets on one network. Add an address label, receive address and pending-send test record in each. Switch between them, then switch network and open Address Book, Receive, Transactions, Send and Backup. Also tap a payment notification from the inactive wallet. | Each wallet shows only its own balance, transactions, addresses, labels and pending-send warning. The backup reminder and creation height stay with each wallet. A notification from another wallet switches to that wallet before opening the transaction. The old shared labels appear in only one wallet after upgrade. |
| N12 | Temporary plaintext cleanup | After successful export, failed restore, a successful or failed setup backup verification, and a force-stopped export/restore/verification, inspect app cache on a debug build with `adb shell run-as org.stohncoin.wallet ls -la cache`. Relaunch after a force-stop to exercise cold-start cleanup. | No backup staging, `stohn-backup-verify-*` copy or plaintext wallet file remains after success, a handled failure or the next cold start. Record any leftover after a force-stop as a finding. |

### Real-node recovery results

| Scenario | Device, Android, network, build | Result (PASS/FAIL/NOT RUN) | What you saw (txid, confirmations, message, file state) |
| --- | --- | --- | --- |
| N1 Kill before broadcast |  |  |  |
| N2 Kill around broadcast |  |  |  |
| N3 Timeout after accept |  |  |  |
| N4 Concurrent sends |  |  |  |
| N5 RBF replacement |  |  |  |
| N6 Reorg / confirmations |  |  |  |
| N7 Restart reconciliation |  |  |  |
| N8 Mixed corrupt pending |  |  |  |
| N9 Truncated pending |  |  |  |
| N10 Backup tamper/password |  |  |  |
| N11 Restore labels/metadata |  |  |  |
| N12 Temp file cleanup |  |  |  |
| N13 Wallet and network separation |  |  |  |

## Part 4 — Storage-full (ENOSPC) and sync recovery

These checks exercise real Core, SQLite, Android storage and the app together. The JVM tests
cover detection and state rules with fake RPC failures and Robolectric preferences. They do not
prove that Android returns the expected errors, that Core uses wording the app recognises, or
that a database file stays valid after a failed write.

### Review findings that still need device proof

- **Detection uses error text.** The app matches storage words in exception messages. The exact
  Core RPC and log wording for a full chain or wallet database on a real phone is unknown.
  Startup quotes only the last 1,500 characters of this run's Core output, so an earlier storage
  line may be cut off. S2 and S3 must record the exact Core output.
- **Sync can stall without a failed status call.** The poll checks `getblockchaininfo` and wallet
  or payment calls. If Core keeps answering status while its chain write fails, the app can stay
  in SYNCING with no storage error. S2 tests this directly.
- **Preference writes now check the commit result (code-addressed).** `setAllowInboundPeers`, the
  custom peer setters, the payment-notification and privacy toggles, and `applyNetwork` now
  verify the commit, report a failure, keep the old value and (for network) leave a running node on
  the old network. Network switches, mainnet and testnet peer restarts, and prune-mode changes take
  the send and wallet locks before stopping or restarting Core; wallet operations capture the
  network and wallet together, and restore refuses a changed network. JVM tests cover these waits,
  the pending-send owner-write storage error and the commit failures with a failing preference
  store. S9 only proves the behaviour on real storage.
- **Prune-mode failure paths and serialization (JVM-tested).** `applyPruneMode` waits for an active
  wallet operation, has messages for a failed chain delete and a failed mode save, and those
  failure paths are covered by JVM tests in `NodeControllerPruneModeTest`. Deleting the chain frees
  space, so a full disk alone rarely reaches the mode-save failure. S7 and S8 cover the successful
  switch and crash cleanup; record the mode-save failure as `NOT RUN` unless it can be forced.
- **Storage measurement is best effort.** `NodeStorage.measure()` stops at an unreadable entry and
  returns a partial size. `freeBytes()` returns `0` when the device refuses to report free space,
  so the screen shows `0 B`, not `Unknown`. S1 checks both on the phone.
- **Payment checks run only when the node is READY.** A payment that arrives during the first sync
  is seen after READY. The storage failure path for the payment check is unit-tested with a fake
  RPC only. S6 checks both the full-disk error and the first-seen timing.
- **Backup, restore and import under a full disk are untested on a device.** N12 covers temporary
  file cleanup after handled failures; S10 adds real ENOSPC during backup export, restore and
  wallet import.

Use a spare phone or test device with no real funds. Filling the volume can make Android unstable;
keep the adb shell open and remove the fill file as soon as the check ends. On a debug build, fill
and free space inside app data with `run-as`:

```bash
# Fill the app data volume until ENOSPC
adb shell "run-as org.stohncoin.wallet dd if=/dev/zero of=files/fill.bin bs=1M"
# Free the space again
adb shell run-as org.stohncoin.wallet rm -f files/fill.bin
```

| ID | Check | How to run | Pass condition |
| --- | --- | --- | --- |
| S1 | Storage screen reads real chain size and free space | Open Node Status with the node stopped. Compare **Chain data** and **Free space** with `adb shell run-as org.stohncoin.wallet du -sb files/fullmode/stohn-data` and `adb shell run-as org.stohncoin.wallet df -k files`. Add a 64 MiB file under `files/`, reopen the screen, then remove it. If possible, make one test directory unreadable. | Values match device tools within rounding. Free space drops and returns as the file changes. The screen opens without crashing if an entry is unreadable. Record any `0 B` free-space reading. |
| S2 | Disk full during initial sync | Start the node and let it reach SYNCING with blocks growing. Fill the volume with the `dd` command. Watch Node Status for 30 seconds and capture Core output and logcat. Free space, stop and start the node. | The app leaves SYNCING and shows an ERROR that names storage or a failed database write, with no 20-try retry loop. After freeing space and restarting, sync resumes and the wallet and address list are unchanged. If the app stays SYNCING, record FAIL with the exact Core output. |
| S3 | Disk full at node start and runtime install | Stop the node and fill the volume. Press **Start node**. Record the message and Core output in Diagnostics. Free space and start again. On a fresh install with no runtime, fill the volume before the first start and repeat. | The first start leaves STARTING and shows an error that explains the full disk or database write, not only a generic “RPC did not become ready” message. After freeing space, the node or installer succeeds and the wallet opens. |
| S4 | Wallet writes and saved records under full disk | With the node READY and a test wallet backed up, fill the volume. Try to change the wallet passkey, create or regenerate a receiving address, and add an address-book label. Free space, force-stop, relaunch, and unlock with the old passkey. Repeat the actions after freeing space. | Every failed write reports a storage or database error. The wallet opens with the old passkey. The saved address list and labels stay exactly as before; no partial new address or lost old entry. After freeing space, the actions work. |
| S5 | Send path under full disk | Use a small funded testnet wallet. On Send, reach the confirmation dialog, then fill the volume. Press **Send**. Check Transactions, the send screen, Node Status and Diagnostics. Repeat with the lost-reply setup from N3 if it can be produced. | The failure is reported as storage. No payment leaves without a matching record. A definite refusal leaves no pending block; an ambiguous broadcast keeps the pending record and blocks a second send. After freeing space, no automatic retry happens. |
| S6 | Payment check and notification state under full disk | With a testnet wallet READY, fill the volume, send a small incoming payment from another wallet, and wait at least 30 seconds. Or restart the node while the volume is full to force the startup payment check. Also send a payment while the node is SYNCING and let it reach READY. | A failed payment-state write moves the node to ERROR with a storage message and does not save half the state. After freeing space and restarting, the payment is announced once and is not repeated on every poll. A payment received during sync is announced once after READY, not lost or replayed from old history. |
| S7 | Prune mode switch with low free space | With the node running and some chain data, note the wallet file, config, cookie and free space. Switch from **Full chain** to **Pruned · 550 MiB** in Node Status. Inspect the node folder and let the node restart and resync. Switch back when space allows. | The chain directories are removed, wallet/config/cookie are intact, no `.reset-*` folders remain, the new mode is saved and shown, free space increases, and the node restarts and resyncs. If the switch fails, the message names the failure and the wallet is unchanged. Record a mode-save failure as `NOT RUN` if it cannot be forced. |
| S8 | Interrupted prune reset cleanup | Stop the node or force-stop the app. On a debug build, rename `blocks` to `blocks.reset-1234` under `files/fullmode/stohn-data` and keep `chainstate` and `indexes`. Relaunch and start the node. Also try a real force-stop during a mode switch. | Startup removes both the staged `.reset-*` copy and the remaining chain folders, keeps the wallet, config and cookie, and starts Core with an empty chain. No `Unable to remove` error appears. |
| S9 | Settings and network writes under full disk | With the node READY and the volume full, toggle Inbound peers, save or clear a custom peer, and switch network. Also change the payment notification and privacy switches if visible. Record each toast, then force-stop and relaunch to see which value was saved. | A failed write reports an error and keeps the old setting in effect; a running node stays running on the old network. Inbound-peer, custom-peer, notification and network saves check the commit result in JVM tests with a failing preference store. Record any silent success, changed value or stopped node as a finding. |
| S10 | Backup, restore and wallet import under full disk | Prepare a backup and a destination first. Fill the volume, then try export, Test Backup, restore, upgrade an older backup and import a wallet `.dat`. Inspect `cache` and `files/fullmode/stohn-data` after each handled failure. Free space and retry each action. | Each failed action reports storage, leaves the live wallet and labels unchanged, and leaves no staging or plaintext file behind. After freeing space, a retry succeeds. If the system file picker cannot open while full, record that step `NOT RUN`. |
| S11 | Recovery after a storage failure | Cause an S2–S6 error. Free space and wait 30 seconds without restarting. Press **Stop node**, then **Start node**. Check Node Status, Transactions, Send and the saved address list. | The ERROR stays until the node is stopped or restarted; the app does not silently retry. After restart the node returns to SYNCING or READY, sync resumes, the wallet opens, and an unresolved pending send still blocks a new send. |

### Storage-full and sync results

| Check | Device, Android, build | Result (PASS/FAIL/NOT RUN) | What you saw (message, Core output, files, free space) |
| --- | --- | --- | --- |
| S1 Storage screen values |  |  |  |
| S2 Disk full during sync |  |  |  |
| S3 Disk full at start/install |  |  |  |
| S4 Wallet writes under full disk |  |  |  |
| S5 Send path under full disk |  |  |  |
| S6 Payment check under full disk |  |  |  |
| S7 Prune switch under low space |  |  |  |
| S8 Interrupted prune cleanup |  |  |  |
| S9 Settings/network under full disk |  |  |  |
| S10 Backup/restore/import under full disk |  |  |  |
| S11 Recovery after freeing space |  |  |  |

## Release rule

Run R1–R7, L1–L15, N1–N13 and S1–S11 on at least one arm64 physical device (and the second device
for R3, R6 and R7). A FAIL in L11 or L13 means stop: a legacy PIN can lock the user out or the new
six-digit rule is not enforced. A FAIL in R1–R3 means stop: the RPC endpoint or P2P listener is exposed. A FAIL in N2,
N3, N4, N7, N8 or N9 means stop: the wallet can lose or duplicate payment evidence. A FAIL in S4 or
S5 means stop: a storage failure can change wallet data or hide a payment. Any test that
could not be produced on the real chain (for example a reorg) stays `NOT RUN` until a controlled
node or testnet run is recorded.
