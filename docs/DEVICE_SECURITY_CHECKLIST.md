# Device-level security verification checklist

The audit recommends checks that a JVM unit test cannot prove: RPC isolation on a real device,
lock-screen behaviour, and recovery of real payments and backups when the node or app is killed.
This page is the plan for those checks and the results table. **None of these checks have been run
on a physical device yet.** Until they pass, `SECURITY.md` keeps them as known gaps.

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
| L9 | Unencrypted wallet blocks normal use | Fresh install, open the wallet setup. The dialog says the wallet is not encrypted and has only **Set wallet passkey**. Try to dismiss it with Back, tap outside, and try to send. | Dialog cannot be dismissed without setting a passkey; the controller also refuses a send from an unencrypted wallet. |
| L10 | Passkey change locks the wallet | Set or change the wallet passkey, then try to send without unlocking. | The old unlocked session is gone; the next send requires the new passkey. |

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
| L9 Encrypted-wallet gate |  |  |  |
| L10 Passkey change |  |  |  |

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
| N5 | RBF replacement and linkage | Confirm the dialog shows **Replaceable: Yes (RBF)**. Send a small payment and leave it unconfirmed. In Transaction details verify the RBF status is reported. Replace it from a second wallet or controlled Core node with a higher fee using the same input. | The original and replacement are linked; only one confirms; the pending record is settled only by its exact txid, never by a lookalike payment. |
| N6 | Chain reorg / confirmation change | On a disposable testnet or controlled node, confirm a small payment, then reorganize the chain so the transaction drops out or returns to unconfirmed. Watch the app through the change. | Confirmations update to match the node. A dropped transaction does not leave a false pending/settled state, and no automatic duplicate payment is created. Record the exact chain setup; if a reorg cannot be produced, record `NOT RUN`. |
| N7 | Restart while pending reconciles | With an unresolved pending payment on screen, force-stop and relaunch the app. Open Transactions, then return to Send. | The pending record survives the restart, still blocks a new send, and clears only when the wallet lists the exact txid or the user resolves it after the wallet answers. |
| N8 | Mixed valid and malformed pending entry | On a debug build, force-stop the app. Read `shared_prefs/stohn_wallet.xml` with `adb exec-out run-as org.stohncoin.wallet cat shared_prefs/stohn_wallet.xml`. In the `pending_send_intents` value, put one valid object and one malformed object, keeping valid XML escaping. Copy the file back under `run-as` and relaunch. | The send screen says **Payment record damaged** and sends are blocked. The original text is unchanged on disk. Clearing is offered only after the user confirms and the wallet answers; the damaged text is kept under `damaged_send_intents`. |
| N9 | Truncated pending record | As in N8, set `pending_send_intents` to a truncated JSON array such as `[{&quot;recipient&quot;:&quot;`. Relaunch. | Same damaged-record block as N8; no partial list is used; clearing keeps the raw text and unblocks only after the wallet answers. |
| N10 | Backup tamper and wrong password | Export a backup. Make copies and modify one byte, reorder or cut off the end of another. Try **Test Backup** and restore with a wrong password, a modified copy, a truncated copy and the good copy. | Every modified, truncated and wrong-password attempt fails without touching the live wallet; the good copy verifies and restores. |
| N11 | Restore merges labels and metadata | Save address labels and receive addresses, export, change the wallet (add a new label), then restore the backup. Check the restore result details. | Labels and receive addresses from the backup are applied, later labels for other addresses are kept, wallet name/creation height are shown, and any omission is reported rather than silently dropped. |
| N12 | Temporary plaintext cleanup | After successful export, failed restore and a force-stopped export/restore, inspect app cache on a debug build with `adb shell run-as org.stohncoin.wallet ls -la cache`. | No backup staging or plaintext wallet file remains after success or a handled failure. Record any leftover after a force-stop as a finding. |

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

## Release rule

Run R1–R7, L1–L10 and N1–N12 on at least one arm64 physical device (and the second device for R3,
R6 and R7). A FAIL in R1–R3 means stop: the RPC endpoint or P2P listener is exposed. A FAIL in N2,
N3, N4, N7, N8 or N9 means stop: the wallet can lose or duplicate payment evidence. Any test that
could not be produced on the real chain (for example a reorg) stays `NOT RUN` until a controlled
node or testnet run is recorded.
