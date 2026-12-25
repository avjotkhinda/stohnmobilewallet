# Build guide

## Prerequisites

- **JDK 17** (or JDK 21 as used in CI) — `export JAVA_HOME=/path/to/jdk`
- **Gradle 9.9.3** wrapper (`gradlew`) — AGP 9.4.0 (it needs 9.6.0 or newer)
- **Android SDK** — `ANDROID_SDK_ROOT` must point to a valid SDK installation, with
  **platform 37** for `compileSdk` (`sdkmanager "platforms;android-37.0"`; the minor-level
  package name is what the SDK manager publishes, not `android-37`)
- **Termux repo access** (for PRoot bundle builds) — the release job pulls `proot`, `libtalloc`, `libandroid-shmem`, and `libtalloc` from `https://packages.termux.dev/apt/termux-main`; pinned versions must still be published there

## Daily development

```bash
# Compile debug APK (including unit tests)
./gradlew :app:assembleDebug --console=plain

# Run unit tests
./gradlew :app:testDebugUnitTest --console=plain

# Full debug build + tests
./gradlew :app:assembleDebug :app:testDebugUnitTest --console=plain
```

## Release pipeline (CI)

The `android-build` GitHub Actions workflow runs on every push to `main` and every pull request, and has six jobs:

1. **`build`** — the gate every push and every pull request goes through. The list below is the gate's checks in order (runner setup, checkout, Gradle caching and the artifact upload are omitted as plumbing):
   - Full-mode runtime manifest check (`tools/verify-fullmode-repair.sh`)
   - Source security audit (`tools/security-audit.sh`)
   - Alert-channel guidance against `docs/ALERTS.md` (`tools/verify-alert-guidance.sh`)
   - Files-drift gate (`tools/verify-files-list.sh`, the step "Check FILES.txt matches the tracked files") — fails when `FILES.txt` no longer matches `git ls-files`; regenerate it with `git ls-files | sed 's|^|./|' | LC_ALL=C sort > FILES.txt`
   - Workflow CRLF gate (`tools/verify-workflow-crlf.sh`, the step "Check workflow files have no CRLF line endings") — fails when any file under `.github/workflows` contains a CR byte
   - Script-modes gate (`tools/verify-script-modes.sh`, the step "Check tracked scripts are executable") — fails when a tracked `scripts/*.sh` or `tools/*.sh` is not mode 100755 in the index, so a lost executable bit is caught here instead of as "Permission denied" for the reader who types `./scripts/...`
   - Pinned actions on a supported Node.js runtime (`tools/verify-action-runtimes.sh`)
   - Docs name scripts, workflows and steps that exist (`tools/verify-doc-names.sh`)
   - The two transient-failure retry lists still agree (`tools/verify-transient-regex.sh`)
   - Both retry lists still match the plugin-marker wording Gradle prints, and the wrapper's Gradle version is the one that wording was captured on (`tools/verify-plugin-marker-retry.sh`)
   - Both schedule scripts against a stub `gh` (`tools/verify-schedule-watch-errors.sh`)
   - Restore path cross-check against the wallet-migration script (`scripts/verify-restore-path.sh`)
   - APK sidecar check (`tools/verify-apk-sidecars.sh`, which passes with no sidecars present because `artifacts/` is untracked)
   - `./gradlew test`, then the coverage floor (`./gradlew :app:jacocoDebugUnitTestCoverage`)
   - `./gradlew detekt` and `./gradlew :app:lintDebug`
   - RuntimeManifest pin validation (inline: the four 64-char hex hashes must be set and valid)
   - Release preflight (`scripts/release-preflight.sh`)
   - `./gradlew assembleDebug`, uploaded as the `stohn-wallet-debug-apk` artifact
   - `tools/verify-record-release-baseline.sh` — drives `scripts/record-release-baseline.sh` against that debug APK re-signed with a throwaway key, in a copy of the tracked release files: every argument guard, the record-then-validate path, a re-record that must not duplicate the release, and the rollback that leaves both files untouched when the APK cannot be read. Nothing else runs that script: the `release` job writes its own record, so this one is the path for a release built outside the pipeline

   This job does not build or inspect a release APK: it runs the sidecar check, **not** `scripts/verify-apk-artifact.sh`. Release-APK verification happens in `release-smoke` and `release`.

2. **`metadata-minimal`** ("Verification metadata is minimal and complete") — runs without `setup-gradle` on purpose, so it resolves from an empty dependency cache. It installs the API 37 platform, runs `tools/resolve-every-configuration.sh` under strict verification, then `tools/verify-metadata-minimal.sh`, which regenerates `gradle/verification-metadata.xml` with `--refresh-dependencies` and fails on a pinned component this build never resolves, a resolved one that is unpinned, or a checksum the build does not resolve.

3. **`release-smoke`** — pull requests only. Creates a throwaway signing key that dies with the runner, builds `assembleRelease`, verifies the payload with `scripts/verify-apk-artifact.sh` and generates the SBOM with `scripts/generate-sbom.sh`. This is how R8, the release manifest and packaging are exercised without the real keystore.

4. **`release`** — pushes to `main` only, after `build`. It installs `binutils dpkg-dev` and the patchelf pinned by `scripts/install-patchelf.sh`, runs the step "Build pinned PRoot Android bundle" (`scripts/build-proot-android-bundle.sh`), verifies it against `RuntimeManifest` (`scripts/integrate-proot-bundle.sh` in its read-only mode), runs `scripts/release-preflight.sh`, and checks that the previous release's baseline was committed (`scripts/verify-baseline-committed.sh`). It then decodes the keystore secret: when no keystore is set, the remaining steps are skipped and the job emits a notice instead of failing. With a keystore it builds `assembleRelease`, verifies the payload against `RuntimeManifest` (`scripts/verify-apk-artifact.sh`), checks the APK installs over the last release (`scripts/verify-upgrade-compatibility.sh`), generates the SBOM and `SHA256SUMS`, signs the checksums (`scripts/sign-release-checksums.sh`), verifies them the way a downloader would, and uploads the APK, SBOM, checksums, signature and the emitted `release-baseline.json` with `runtime/release-history.json`. Its last step then copies that baseline into `runtime/release-baseline.json`, commits it with the history, and pushes both to `main` — with `STOHN_RELEASE_RECORD_TOKEN` when that secret is set, with the runner's `GITHUB_TOKEN` otherwise. Only when `main` refuses the push (a protected branch) does the step push a `release-record/` branch and open a pull request with the record, which needs the repository setting that lets GitHub Actions create pull requests; its checks run only after a maintainer closes and reopens it, because a push made with `GITHUB_TOKEN` starts no workflow run. When `main` moved during the run it rebuilds the record on top of the current `main` and retries the push; a `main` that already records the same or a newer release is left alone, and it fails with an annotation only when the record still cannot land. The `release` job declares `contents: write` and `pull-requests: write` for the record branch and pull request. Every other job declares `permissions: contents: read`, so a permissive repository default is never the ceiling for a job that only reads the checkout and runs tools. The signing key is removed on every path.

5. **`reproducibility`** — only when `release` actually published a signed APK. It rebuilds the same commit on a second clean runner, repeating the bundle, pin and keystore steps, and uploads the result as `reproducibility-rebuild`.

6. **`reproducibility-compare`** — only when a signed release exists. It downloads both APKs and both SBOMs and compares them with `scripts/verify-reproducible-build.sh`: entry contents and the SBOM component list must match, while the APK signatures differ by construction because `apksigner` randomises its nonce.

The scheduled `pin-liveness` and `schedule-watchdog` workflows report into a chat channel that is configured outside the repository, in a repository secret or variable. [ALERTS.md](ALERTS.md) covers adding it, what a red run or a "no alert channel" warning means, and how to prove delivery with `alert-test`.

## Release identity archive

One encrypted archive holds the offline keystore, its passwords and the checksum signing key. Before anyone relies on that archive, list its contents:

```bash
scripts/verify-identity-archive.sh stohn-release-identity-2026-12-11.tar.gz.enc /path/to/passphrase
```

The script decrypts the archive, names any required file that is missing, and compares the certificate with the committed baseline signer and the key with the recorded fingerprint. It refuses a passphrase file that group or others can read.

When you hold the passphrase yourself, do not write it to a file by hand. `scripts/verify-identity-archive-prompt.sh` asks for it on the terminal with echo off, passes it to the check through a mode-600 temporary file that it deletes on exit, and defaults to the canonical archive in `artifacts/release-signing/`. It refuses to run when stdin is not a terminal, so the passphrase cannot be piped in from a script. Its name and its mode are both checked: `tools/verify-doc-names.sh` fails if no page here names it, and `tools/verify-script-modes.sh` fails if it is not executable, so a rename or a lost `chmod +x` fails the `build` job.

## Adding a new runtime artifact pin

Core, Debian rootfs and pinned peer updates do not change the bundled PRoot pins in the APK. They
go through a new signed runtime manifest version: raise `version` above both
`BUILTIN_MANIFEST_VERSION` and the stored high-water mark, update the Core, Debian or peer fields,
sign with `tools/sign-runtime-manifest.sh`, and publish the result as `runtime/manifest.txt` on
`main`. `RuntimeManifestTransport` fetches it at app start and stages it for the next start.

When a new PRoot version (or any of the four pinned `.so` packages) must be updated:

1. **Update `runtime/proot/TERMUX-PACKAGE-LOCK.json`** — change the `version`, `path`, and `sha256` for the affected package.
2. **Rebuild the bundle**:
   ```bash
   T=$(mktemp -d)
   bash scripts/build-proot-android-bundle.sh "$T/proot-build" "$T/proot-bundle"
   ```
   The bundle's hashes are patchelf's output, so the build refuses any version but the pinned
   0.18.0. Install that one with `bash scripts/install-patchelf.sh` (it downloads the pinned
   release binary and checks its sha256) and put its `bin` on `PATH` first.
3. **Re-integrate pins**:
   ```bash
   bash scripts/integrate-proot-bundle.sh "$T/proot-bundle" --write
   ```
   This rewrites `RuntimeManifest.PROOT_SHA256`, `PROOT_LOADER_SHA256`, `LIBTALLOC_SHA256`, `LIBANDROID_SHMEM_SHA256` and copies the new `.so` files into `app/src/main/jniLibs/arm64-v8a/`.
4. **Update provenance and notices**:
   - `runtime/proot/proot-version-runbook.json` — set `original_download` to the version this
     re-pin replaces, `re_pinned_to` to the new version and `reason` to why it was needed;
     `scripts/release-preflight.sh` fails until the record agrees with the lock
   - `scripts/build-proot-android-bundle.sh` — update the "PRoot upstream source:" line
   - `app/src/main/assets/legal/third_party_runtime_notices.md` — update the version tag
   - `THIRD_PARTY_NOTICES/README.md` — same
5. **Commit and push** — the two required footers are `🤖 Generated with Codebuff` and `Co-Authored-By: Codebuff <noreply@codebuff.com>`.

## Local verification checklist (run after any pin change)

```bash
# 0. The pinned patchelf: the bundle's hashes are its output
bash scripts/install-patchelf.sh
export PATH="${RUNNER_TEMP:-/tmp}/patchelf-0.18.0/bin:$PATH"

# 1. Bundle + integrate
bash scripts/build-proot-android-bundle.sh "$T/proot-build" "$T/proot-bundle"
bash scripts/integrate-proot-bundle.sh "$T/proot-bundle" --write

# 2. All checks pass
bash tools/verify-fullmode-repair.sh    # PRESUMED PASS
bash scripts/release-preflight.sh       # should exit 0
bash tools/security-audit.sh            # should exit 0
bash scripts/verify-restore-path.sh     # should exit 0
./gradlew :app:testDebugUnitTest --console=plain  # BUILD SUCCESSFUL, 0 failures
bash scripts/verify-apk-artifact.sh app/build/outputs/apk/debug/app-debug.apk  # PASS
bash tools/verify-files-list.sh         # should exit 0
bash tools/verify-apk-sidecars.sh       # should exit 0
```
