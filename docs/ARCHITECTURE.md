# Architecture

## High-level layout

The Stohn Wallet is a self-contained Android application with no third-party telemetry or remote signer. Its three logical layers are:

| Layer | Responsibility |
|---|---|
| **UI** | Compose-based screens: lock screen, send/receive, settings, transaction detail. All state is owned locally; RPC calls go through the embedded node. |
| **Runtime** | An isolated execution environment for the Bitcoin full node and wallet tools. Currently provided by **PRoot** (user-space emulation of arm64 Linux) or a future **native backend** (`libstohncoind.so`). The runtime is selected via `RuntimeBackendFactory`, which resolves effective pins through `SignedRuntimeManifest` (built-in `RuntimeManifest` values or a newer signed manifest) and verifies them before switching. |
| **Node** | A loopback RPC-enabled `stohncoind` instance managed by `NodeController`. Foreground service, single-instance, cookie auth, ephemeral port. Start/stop controls live in the node screen. |

## Runtime backend interface

`RuntimeBackend` (interface in `runtime/RuntimeBackend.kt`) defines the contract the app needs from a node environment:

- `rpcConnection()` → connection config (host, port, cookie path)
- `walletToolArgs()` → arguments for `stohnd` wallet commands
- `backupSnapshot()` → path to a backup snapshot archive
- `inspectWallet(path)` → open a wallet via the core tool

Two implementations exist:

- **`EmbeddedLinuxRuntime`** — wraps PRoot + a Debian rootfs. The PRoot, loader and supporting `.so` files ship in the APK and are verified against the built-in pins in `RuntimeManifest` (`PROOT_SHA256`, `PROOT_LOADER_SHA256`, `LIBTALLOC_SHA256`, `LIBANDROID_SHMEM_SHA256`). The Debian rootfs (`.tar.xz`) and Core archive are downloaded at runtime by `RuntimeInstaller`, checked against the effective pins from `SignedRuntimeManifest` (built-in or a newer signed manifest), and extracted with path and size guards. The release pipeline builds the bundled PRoot libraries with `scripts/build-proot-android-bundle.sh` and `scripts/integrate-proot-bundle.sh`.
- **`NativeRuntime`** — ships as `arm64-v8a/libstohncoind.so`. When both native binaries match their effective pins from `SignedRuntimeManifest.effective()` the factory selects it; otherwise PRoot is used. The native backend is the long-term goal to eliminate glibc/PRoot overhead and enable store distribution.

## Hash pinning discipline

Bundled PRoot artifacts are hash-pinned in `app/src/main/java/org/stohncoin/wallet/runtime/RuntimeManifest.kt`:

- `PROOT_SHA256` / `PROOT_LOADER_SHA256` — the PRoot binary and loader `.so`
- `LIBTALLOC_SHA256` / `LIBANDROID_SHMEM_SHA256` — the supporting `.so` files

The built-in Core and Debian URL/SHA-256 pins and peer lists also start in `RuntimeManifest.kt`, but `RuntimeBackendFactory`, `RuntimeInstaller` and `NodeController` resolve them through `SignedRuntimeManifest.effective()`. A newer signed manifest staged at `filesDir/fullmode/runtime-update/manifest.txt` can change those pins and peer lists; its ECDSA P-256 signature is checked before parsing, and its version must be above both `BUILTIN_MANIFEST_VERSION` and the stored high-water mark. `RELEASE_PUBLIC_KEY` and `MANIFEST_URL` are live, `RuntimeManifestTransport` fetches the signed v2 document over HTTPS at app start, and a changed Debian or Core pin downloads and extracts that artifact again. Bundled PRoot pins still change only with a new APK and a new pin.

The release pipeline (`build-proot-android-bundle.sh` → `integrate-proot-bundle.sh`) downloads the exact `.deb` versions pinned in `runtime/proot/TERMUX-PACKAGE-LOCK.json`, extracts the `.so` files, re-patches `libproot.so` with `patchelf --replace-needed libproot.so \`$ORIGIN\``, and verifies `readelf -d` DT_NEEDED for `$ORIGIN`. A hash mismatch is a hard failure — the pipeline will not proceed.

New artifacts require a **new pin** and a proven hash; there is no silent swap path.

### Publishing a peer in the signed manifest

A peer that works can be published without shipping an APK: `mainnet-peer` and `testnet-peer` lines
in the signed runtime manifest are dialled as `-addnode` on every start. They ride inside the
payload of the same document and under the same signature as the pins, so the release side reaches
them the same way:

```
stohn-runtime-manifest/1
version 3
core-version 3.2
core-url https://…
core-sha256 <64 hex>
debian-version …
debian-url https://…
debian-sha256 <64 hex>
native-core-sha256 -
native-wallet-tool-sha256 -
mainnet-peer 64.23.178.66
mainnet-peer node.example.org:37218
testnet-peer [2001:db8::1]:47218
signature <base64 ECDSA P-256 over every byte above>
```

The rules a release has to meet are the ones `SignedRuntimeManifest.parse` enforces; a document
that breaks one is refused whole, not corrected:

- Both fields are optional and may repeat. Each line adds one peer for that network, and the order
  is kept when Core is told what to dial.
- At most `SignedRuntimeManifest.MAX_PINNED_PEERS` (8) lines per field, and the same value cannot
  appear twice in one field.
- A value must already be in the form `TestnetPeer.normalize` returns: `host`, `host:port`, or a
  bracketed literal IPv6 address with an optional port. Host and port follow the same rules as the
  **Set custom peer** field — port 1–65535, 255 characters at most, no whitespace and none of
  `/ \ @ =`. This is deliberate: a value such as `-addnode=…`, a stray key=value pair or an
  unbracketed IPv6 address is refused rather than rewritten, because the line is handed to Core's
  own `-addnode` parser unchanged.
- Peer lines go after the fixed fields and before the `signature` line, which is where
  `SignedRuntimeManifest.canonical()` puts them. Every byte above the signature is signed, so
  adding, removing or correcting a peer always means a new signature.
- `version` must be strictly above both the built-in version and the highest version the install
  has already accepted. A peer-only update still bumps it: a changed peer list under an unchanged
  version is not applied. The document published today is version 2 and the built-in version is 1,
  so the next peer-only document is version 3.

The release-side step is therefore:

1. Write the peer lines into the canonical payload, in the order they should be dialled. Keep them
   in their normalised form; the release side should not rely on the app tidying them up.
2. Sign the payload with the release key, which never enters the repository, using
   `tools/sign-runtime-manifest.sh` — it emits the payload followed by the `signature` line.
3. Publish the result as `runtime/manifest.txt` on `main`. That is the path
   `RuntimeManifest.MANIFEST_URL` serves, so committing the signed document is the publish step;
   the next start's `RuntimeManifestTransport` fetches, verifies and stages it.

On the device the pinned peers are dialled beside the two compiled-in fixed mainnet peers, every
bundled mainnet seed and any saved custom peer, de-duplicated in that order (fixed peers, bundled
seeds, saved peer, then manifest entries). Core dials every `-addnode` entry at once and retries each
peer on its own: when both fixed peers answer, blocks download from both at the same time; when one
fails, Core keeps the working peer and retries the failed one automatically, with no user action.
An entry that no longer validates is skipped rather than fatal, so one bad line cannot keep the node
from starting, but it also cannot help it: removing a peer means publishing a new version without
that line.

**Node Status** names that bootstrap: a **Manifest peers** fact lists the pinned addresses, comma
separated, next to **Fixed peers** and **Custom peer** — an entry that no longer validates is marked
`(ignored)` there. `NodeController` records the list where Core's arguments are decided, so the row
describes the run in front of the user; a document staged while that run is up belongs to the next
start and does not rewrite it. With no run it falls back to the document's pins, so the addresses a
start would dial are visible before anything has been probed.

## Node lifecycle

- `NodeController` foreground service owns the `stohncoind` process.
- UI `MainActivity` binds to the service and displays sync progress (`syncPercent`).
- `LockGate` gates the app UI on cold start and on return from background after the configured grace, measured with monotonic `elapsedRealtime` (a reset clock after reboot locks); it does not check a PIN for Start/Stop. `NodeController.startUnlessStopped()` auto-starts the node on app open unless the user stopped it in this process.
- Normal node stop only stops Core. Changing prune mode calls `NodeController.applyPruneMode`, which holds the send and wallet locks, stops the node, clears only `blocks`, `chainstate` and `indexes` through the tested `NodeStorage` allowlist (never `wallets` or config), saves the new mode, and restarts. Network switches and peer restarts use the same lock order.

## Core start-up and shutdown

### The config each start writes

`RuntimeBackend.coreConfig(inboundListen)` rewrites `stohn.conf` on every start, so a config fix applies on the next run without the user clearing anything. RPC stays loopback-only, `rpcbind` sits under each network's section, and `listen=0` is the default so the node is outbound-only unless the user enables inbound peers in Node Status:

```ini
[main]
rpcbind=127.0.0.1
assumevalid=94b261ebd60ca8b6120a33fc3cc6921e45a8cf70b15df3342f1929fe5b09ac12

[test]
rpcbind=127.0.0.1
```

The config no longer enables `txindex`: the wallet never calls `getrawtransaction`, the unused index slows the first sync, and Core refuses to start a pruned node while `txindex` is on. On mainnet, `assumevalid` names the height 185000 checkpoint already built into Stohn Core v3.2, so the first sync can skip script checks for blocks up to that checkpoint. Testnet does not get that mainnet hash.

`rpcbind` is a network-only option. At the top level Core applies it to mainnet alone and refuses a `-testnet` start with "Config setting for -rpcbind only applied on test network when in [test] section.", which is what made every testnet start fail. The port is deliberately not in the file: each start reserves a fresh random loopback port and passes it as `-rpcport`, so no other app on the device can pre-bind a known port.

### Stopping a run

PRoot only traces Core; it is not a parent the system kills together with it. Destroying the launcher while Core runs leaves Core behind, and a Core left behind keeps the data directory lock, so every later start dies on `Cannot obtain a lock on data directory …`. A stop therefore never destroys the launcher first:

- It asks Core to shut down over RPC (`stop`), retrying for up to two seconds. A stop or a network switch that arrives while Core is starting finds no port yet — Core opens RPC only after loading its chain index — and that early stop is exactly what the retry exists for. The retry is a coroutine delay, not a blocking sleep, so a stop that a switch cancels releases at once and the other network starts as soon as the request is refused or accepted; a stop that is cancelled still finishes its teardown before the cancellation continues, so no Core is left holding the lock.
- A stop Core accepted is only waited for. Core flushes its chainstate as it exits and its launcher exits with it, so nothing is destroyed or signalled during that: destroying the launcher abandons the Core it traces, and a signal would cut the flush off mid-write. If the wait runs out, Core is left to finish on its own and the next start's lock recovery deals with it.
- How long that wait is comes from this device's own stops, not a constant. Every accepted stop times Core's exit from the moment the request was taken and logs the whole stop's duration split by outcome (`Stop (accepted): total 1320 ms; Core exited 1240 ms after accepting; wait was 3720 ms`, or `Stop (signalled): total 480 ms` for a Core that never answered), and the next wait is three times the longest exit seen, doubled for each stop that outlived its wait, held between three seconds and thirty. The first stop, with nothing measured yet, gets six seconds. A measurement is what widens the wait, so a device whose Core flushes quickly no longer holds **Stopping** for half a minute.
- Only a stop Core never accepted is signalled: Core's own process is stopped (SIGTERM first, SIGKILL only for a survivor) while the launcher is still alive. This match is narrower than the lock recovery's: the PRoot launcher's command line names Core's binary, so the recovery rule accepts it, and signalling it here would destroy the process that is still tracing Core. Only `argv[0]` naming Core separates the two.
- The launcher is never signalled. It is waited for and, only if it still has to go, destroyed.
- One sweep then runs with the lock recovery's full rule, so a Core that outlived both steps is stopped instead of holding the lock. It belongs to this path alone, because nothing in a stop signals the same process twice and a Core that took the shutdown request is never swept.
- The output drain thread is joined after Core is gone, so this run's last lines are written before the next run's marker rather than after it.

The node screen shows **Stopping** for the whole of that sequence, and a network switch waits for it before starting the other network, because both runs share one data directory lock.

### When RPC never becomes ready

Core writes its RPC cookie and opens its port only when it is ready, which on a cold start takes longer than a user expects. `waitForRpc` follows the process rather than a fixed deadline: a Core that exited is reported at once, and a Core that is still initializing is given 120 seconds.

The message says which of the two happened ("while Core was still starting" or "; Core exited") and quotes what this run's Core printed rather than the shared log's tail. `CoreLog.beginRun` writes a `=== Stohn Core run started ===` marker before every launch, and `tailSinceRunStart` reads only what follows the last marker, so an earlier run's wallet loading or shutdown chatter can never be quoted as the cause of this run's failure. The quote is the last 1500 characters of this run's output.

### The `data directory lock recovery` line

One start failure is distinguishable from the rest: `isDataDirectoryLockFailure` matches Core's own `Cannot obtain a lock on data directory` line after Core has exited. That means an earlier Core is still alive and owns the lock, so `NodeController` stops it and retries the start once. The outcome is recorded in the node diagnostics log as one line:

- `data directory lock recovery: SIGTERM to pids 41, 57; all exited, so the lock is free` — the Cores found for this app's data directory all exited on SIGTERM, so the lock is free and the start was retried.
- `data directory lock recovery: SIGTERM to pids 41, 57; SIGKILL to pids 41; still alive: 41` — one process ignored SIGTERM and needed SIGKILL, and one was still alive afterwards. The original failure is reported instead of a retry, because a retry would meet the same lock.
- `data directory lock recovery: no stale Core process was found` — nothing matched this app's data directory, so the lock belongs to something this app did not start and is left alone.

A process matches only when its arguments name Core's binary (`stohncoind`, or `libstohncoind.so` natively) **and** carry `-datadir=` in one of the two spellings this app launches with: the real path natively, `/home/stohn/.stohn` under PRoot. Another wallet's Core, the `stohncoin-wallet` tool and the app's own process never match. The line appearing at all means a Core outlived the app's control of it; with the stop described above that should be rare, and it is the last resort, not a routine step.

Before it signals anything the recovery records a dry run as `staleCoreDryRun`: every process whose command line names Core's binary or one of this app's data directories, each labelled `Core` (the stop's signal pass signals it), `launcher only` (accepted by the recovery rule but not by the stop's narrower one, so it is left to the wait-and-destroy path) or `no match`, together with the `argv[0]` the label was decided on. The labels are the whole point of the line: the stop separates Core from the launcher tracing it only by `argv[0]`, and only a device's `/proc` shows what `argv[0]` really is under PRoot, so one recovery log answers whether the rule recognises a real Core there. A listing with no `Core` candidate ends with its own line saying the signal pass would stop nothing and the launcher would be destroyed first, which is what a wrong `argv[0]` answer looks like.

## Network and peers

Stohn Core's testnet chain parameters clear both its DNS seeds and fixed seeds, so a fresh testnet node has no bootstrap peer and normally shows **0 peers**. That is a property of the Stohn network, not an app fault.

- **Mainnet** uses dynamic peer discovery through its DNS seeder `seed.stohnpool.com` (nameserver `vps.stohnpool.com`, mainnet P2P port 37218) and two fixed IP peers: `64.23.178.66` and `146.190.125.233` (`RuntimeBackend.FIXED_MAINNET_PEERS`, also probed by the connection self-test). Stohn Core's chain parameters name no DNS seeds, so `dnsseed` stays off; instead both fixed peers and the seeder hostname (from `RuntimeBackend.BUNDLED_MAINNET_SEEDS`) are passed as `-addnode` on every start (Core applies the default mainnet port, 37218), never one instead of another. Core dials every `-addnode` at once and retries each one on its own: when both fixed peers answer, blocks download from both simultaneously for speed; when one fails, the other keeps the node connected and the failed peer is retried automatically without user action. Core resolves the seeder hostname again on each connection attempt, so peers the seeder publishes are dialled without an app update. Dead entries only cost a retry — a stale seed never blocks the node. If the node stays at 0 peers, every seed may be stale; supply a reachable peer manually.
- **Optional peers**: open **Node Status**, tap **Set custom peer**, and enter one or more `host` or `host:port` values separated by commas (bracket literal IPv6 addresses, e.g. `[2001:db8::1]:37218`). Up to eight are kept, de-duplicated, and every one is passed to Core as its own `-addnode`, so a saved list adds peers to the bundled seeds instead of replacing them. Save with a blank field to clear them; the node returns to the fixed mainnet peers and bundled seeds automatically. The list is stored per network for the active chain, and a running node restarts to apply the change.
- **Testnet** remains at 0 peers until a reachable testnet peer is entered this way, unless the
  signed manifest pins one (`testnet-peer`) — see **Publishing a peer in the signed manifest** above.

A run that reports 0 peers is described as such rather than as progress: the node's message says it cannot download the chain until a peer connects. Half a minute into that state the controller runs the seed self-test by itself — the same probe **Test connection** runs, but with only the first saved peer, so a list of eight cannot hold the background for eight connect timeouts — and shows its one-sentence answer inline on **Node Status**, so the screen explains DNS failures, refused ports and stale seeds without the user having to ask. The answer is dropped when a peer connects or the run ends.

Connection and DNS failures are captured in **Settings → Node diagnostics** under the Core output section (`core_output.log`).