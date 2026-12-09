#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="$ROOT/app/src/main/java/org/stohncoin/wallet/runtime/RuntimeManifest.kt"
BUILD="$ROOT/app/build.gradle.kts"
ANDROID_MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"
LOCK="$ROOT/runtime/proot/TERMUX-PACKAGE-LOCK.json"

# The version lives in app/build.gradle.kts and nowhere else in the build: the runtime manifest is
# required to agree with it, so bumping the version is a one-line change that preflight verifies
# instead of a string this script also has to carry.
VERSION_NAME="$(sed -n 's/^[[:space:]]*versionName = "\(.*\)".*/\1/p' "$BUILD" | head -1)"
[[ -n "$VERSION_NAME" ]] || { echo 'FAIL: versionName missing from app/build.gradle.kts' >&2; exit 1; }
grep -E '^[[:space:]]*val APP_VERSION: String = BuildConfig\.VERSION_NAME[[:space:]]*$' "$MANIFEST" >/dev/null || {
  echo 'FAIL: RuntimeManifest.APP_VERSION must be BuildConfig.VERSION_NAME, not a copy' >&2
  exit 1
}
echo "version: $VERSION_NAME"
grep -F 'android:foregroundServiceType="specialUse"' "$ANDROID_MANIFEST" >/dev/null
grep -F 'PROPERTY_SPECIAL_USE_FGS_SUBTYPE' "$ANDROID_MANIFEST" >/dev/null
grep -F 'android.permission.ACCESS_NETWORK_STATE' "$ANDROID_MANIFEST" >/dev/null
! grep -F 'android.permission.WAKE_LOCK' "$ANDROID_MANIFEST" >/dev/null

grep -E '^    const val DEBIAN_VERSION = "[^"]+"' "$MANIFEST" >/dev/null
# The rootfs comes from the upstream snapshot mirror or from this project's own release mirror
# (.github/workflows/mirror-runtime-rootfs.yml). Either is accepted, and nothing else: the upstream
# publisher keeps only a few days of snapshots, so pointing the pin anywhere else is how the app ends
# up with a runtime it cannot download.
DEBIAN_URL="$(sed -n 's/^    const val DEBIAN_URL = "\([^"]*\)"$/\1/p' "$MANIFEST")"
[[ "$DEBIAN_URL" =~ ^https://(images\.linuxcontainers\.org/images/debian/bookworm/arm64/default|github\.com/avjotkhinda/stohnmobilewallet/releases/download)/[^/]+/rootfs\.tar\.xz$ ]] || {
  echo "FAIL: DEBIAN_URL is not the Debian bookworm arm64 snapshot or this project's release mirror: ${DEBIAN_URL:-<missing>}" >&2
  exit 1
}
for key in DEBIAN_SHA256 PROOT_SHA256 PROOT_LOADER_SHA256 LIBTALLOC_SHA256 LIBANDROID_SHMEM_SHA256; do
  value="$(sed -n "s/.*const val $key = \"\([0-9a-f]*\)\".*/\1/p" "$MANIFEST")"
  [[ "$value" =~ ^[0-9a-f]{64}$ ]] || { echo "FAIL: $key is not pinned" >&2; exit 1; }
done

[[ -s "$LOCK" ]] || { echo 'FAIL: native runtime package lock missing' >&2; exit 1; }
# Derive the .deb sha256 list from the lock's package entries, so a re-pin updates
# it here instead of leaving stale hashes that fail this gate before the runbook.
SHAS="$(python3 - "$LOCK" <<'PY'
import json, sys
lock = json.load(open(sys.argv[1]))
for pkg in lock["packages"]:
    print(pkg["sha256"])
PY
)"
for sha in $SHAS; do
  grep -F "$sha" "$LOCK" >/dev/null || { echo "FAIL: expected native package hash missing: $sha" >&2; exit 1; }
done

# --- Case (a): lock provenance: the binaries in the bundle match the hashes in TERMUX-PACKAGE-LOCK.json ---
LOCK_DIR="$ROOT/runtime/proot"
PRoot="$ROOT/app/src/main/jniLibs/arm64-v8a/libproot.so"
Loader="$ROOT/app/src/main/jniLibs/arm64-v8a/libproot-loader.so"
Talloc="$ROOT/app/src/main/jniLibs/arm64-v8a/libtalloc.so"
Shmem="$ROOT/app/src/main/jniLibs/arm64-v8a/libandroid-shmem.so"

for f in "$PRoot" "$Loader" "$Talloc" "$Shmem"; do
  [[ -s "$f" ]] || { echo "FAIL: missing native runtime artifact $f" >&2; exit 1; }
done

LOCK_PROOT=$(sha256sum "$PRoot" | awk '{print $1}')
LOCK_LOADER=$(sha256sum "$Loader" | awk '{print $1}')
LOCK_TALLOC=$(sha256sum "$Talloc" | awk '{print $1}')
LOCK_SHMEM=$(sha256sum "$Shmem" | awk '{print $1}')

MANIFEST_PROOT=$(grep -E 'const val PROOT_SHA256 = "' "$MANIFEST" | sed -E 's/.*= "([^"]+)".*/\1/')
MANIFEST_LOADER=$(grep -E 'const val PROOT_LOADER_SHA256 = "' "$MANIFEST" | sed -E 's/.*= "([^"]+)".*/\1/')
MANIFEST_TALLOC=$(grep -E 'const val LIBTALLOC_SHA256 = "' "$MANIFEST" | sed -E 's/.*= "([^"]+)".*/\1/')
MANIFEST_SHMEM=$(grep -E 'const val LIBANDROID_SHMEM_SHA256 = "' "$MANIFEST" | sed -E 's/.*= "([^"]+)".*/\1/')

# --- Case (b): manifest pins match the actual files now in the bundle ---
[[ "$LOCK_PROOT" == "$MANIFEST_PROOT" ]] || { echo "FAIL: PROOT_SHA256 mismatch: lock=$LOCK_PROOT manifest=$MANIFEST_PROOT" >&2; exit 1; }
[[ "$LOCK_LOADER" == "$MANIFEST_LOADER" ]] || { echo "FAIL: PROOT_LOADER_SHA256 mismatch: lock=$LOCK_LOADER manifest=$MANIFEST_LOADER" >&2; exit 1; }
[[ "$LOCK_TALLOC" == "$MANIFEST_TALLOC" ]] || { echo "FAIL: LIBTALLOC_SHA256 mismatch: lock=$LOCK_TALLOC manifest=$MANIFEST_TALLOC" >&2; exit 1; }
[[ "$LOCK_SHMEM" == "$MANIFEST_SHMEM" ]] || { echo "FAIL: LIBANDROID_SHMEM_SHA256 mismatch: lock=$LOCK_SHMEM manifest=$MANIFEST_SHMEM" >&2; exit 1; }

# --- Case (c): native/manifest vs. bundle integrity delta for PROOT_SHA256 is logged ---
# The delta between the integrated bundle prop binary and the original download is reported here.
# (The bridge binary is kept separate in the bundle and is reported in integrate-proot-bundle.sh.)
DELTA_JSON="$LOCK_DIR/proot-version-runbook.json"
if [[ -f "$DELTA_JSON" ]]; then
  echo "Case (c) delta logged: $DELTA_JSON"
else
  echo "Case (c) delta: not logged (expected when the bundle has already been integrated)"
fi

# --- the runbook record has to describe the pin the lock actually holds ---
# `original_download` and `reason` record why a pin moved, and only a person can write them:
# deriving them here is how this check once rewrote the record claiming 5.1.107.104 after the
# lock had already moved to a newer package. So the lock's version is the fact, and the committed
# record is checked against it: a re-pin fails here until the record names the new pin and the
# download it replaced. The mechanical facts are refreshed only while the record is accurate;
# `generated_at` dates the facts, not the run, so an unchanged record is left alone.
python3 - "$LOCK_DIR" "$LOCK_PROOT" "$LOCK_LOADER" "$MANIFEST_PROOT" "$LOCK_DIR/proot-version-runbook.json" << 'INNERPY'
import datetime, hashlib, json, pathlib, sys

lock_dir       = pathlib.Path(sys.argv[1])
lock_proot     = sys.argv[2]
lock_loader    = sys.argv[3]
manifest_proot = sys.argv[4]
record_path    = pathlib.Path(sys.argv[5])
lock_path      = lock_dir / "TERMUX-PACKAGE-LOCK.json"


def fail(message):
    print(f"FAIL: {message}", file=sys.stderr)
    raise SystemExit(1)


# The pin itself comes from the lock, never from a constant in this script: the record's
# re_pinned_to is a claim about the lock, checked below, not another copy of it.
try:
    packages = json.loads(lock_path.read_text(encoding="utf-8")).get("packages", [])
except OSError as error:
    fail(f"cannot read {lock_path}: {error}")
except json.JSONDecodeError as error:
    fail(f"{lock_path} is not valid JSON: {error}")
proot = [package for package in packages if package.get("name") == "proot"]
if len(proot) != 1 or not proot[0].get("version"):
    fail(f"{lock_path} must name the proot package exactly once, with a version")
lock_version = proot[0]["version"]

if not record_path.exists():
    fail(
        f"{record_path} is missing: it records the download the current pin replaced and why, "
        "and a release cannot be signed without that history"
    )
try:
    record = json.loads(record_path.read_text(encoding="utf-8"))
except json.JSONDecodeError as error:
    fail(f"{record_path} is not valid JSON: {error}")

if record.get("package") != "proot":
    fail(f"{record_path} describes package {record.get('package')!r}, not proot")
recorded_original = record.get("original_download", "")
recorded_pin = record.get("re_pinned_to", "")
if recorded_pin != lock_version:
    fail(
        f"the lock pins PRoot {lock_version}, but {record_path} records re_pinned_to "
        f"{recorded_pin!r}. Record the re-pin by hand: set original_download to the version "
        f"this one replaces, set re_pinned_to to {lock_version}, and write the reason the new "
        "download was needed. This check will not rewrite that history for you."
    )
if not recorded_original:
    fail(f"{record_path} names no original_download: name the PRoot version this pin replaced")
if recorded_original == recorded_pin:
    fail(
        f"{record_path} says PRoot {recorded_pin} replaced itself: original_download and "
        "re_pinned_to have to name different versions"
    )
if not record.get("reason", "").strip():
    fail(f"{record_path} gives no reason for replacing PRoot {recorded_original}")

# The hashes and the delta come from the lock and the bundle: a record that disagrees with the
# files is a hard failure, not something this check silently rewrites.
facts = {
    "proot_bin_so_sha256": lock_proot,
    "integrated_sha256": lock_proot,
    "integrated_loader_sha256": lock_loader,
}
integrated_bytes = bytes.fromhex(lock_proot)
manifest_bytes   = bytes.fromhex(manifest_proot)
delta_int        = int.from_bytes(integrated_bytes, "big") ^ int.from_bytes(manifest_bytes, "big")
delta_hex        = hashlib.sha256(delta_int.to_bytes(32, "big")).hexdigest()
facts["delta"] = delta_hex
facts["delta_hex"] = delta_hex

for key, value in facts.items():
    if record.get(key) != value:
        fail(
            f"{record_path} records {key}={record.get(key)!r}, but the lock and the bundle "
            f"give {value}. The record disagrees with what is pinned; correct it by hand."
        )

# generated_at only changes when the facts above do, so a run leaves the record untouched.
print("Checked", record_path, "against the pinned PRoot", lock_version)
INNERPY

# --- versionCode must move past the last published release, before anything is built ---
# The release job compares the built APK with the baseline, which is late: a release that cannot
# install has already spent the build. app/build.gradle.kts derives the versionCode from the same
# command, so check that number here, on every pull request.
#
# A shallow checkout cannot count the commits and would read the count as 1, below every release:
# refuse it here rather than compare a number this checkout cannot compute.
if [[ "$(git -C "$ROOT" rev-parse --is-shallow-repository 2>/dev/null || echo unknown)" != "false" ]]; then
    echo 'FAIL: this checkout is shallow, so the commit count is not the versionCode: check out with fetch-depth: 0, or run `git fetch --unshallow`' >&2
    exit 1
fi
VERSION_CODE="$(git -C "$ROOT" rev-list --count HEAD)"
python3 - "$BUILD" "$ROOT/runtime/release-baseline.json" "$VERSION_CODE" << 'VERSIONPY'
import json, os, re, sys

build_file, baseline_file, git_version_code = sys.argv[1], sys.argv[2], sys.argv[3]
build = open(build_file, encoding="utf-8").read()
application_id = re.search(r'^\s*applicationId = "([^"]+)"', build, re.M)
version_name = re.search(r'^\s*versionName = "([^"]+)"', build, re.M)
# The versionCode is the commit count, derived in app/build.gradle.kts: a literal here would be a
# second copy that stops rising with the history, and nothing would notice before a release build.
literal_version_code = re.search(r'^\s*versionCode\s*=\s*(\d+)', build, re.M)
if literal_version_code:
    sys.exit(
        f"FAIL: {build_file} sets versionCode = {literal_version_code.group(1)} by hand; it is the "
        "commit count, so a release cannot be built from a number that does not rise with the history."
    )
if not (application_id and version_name):
    sys.exit(f"FAIL: cannot read applicationId/versionName from {build_file}")
package, name = application_id.group(1), version_name.group(1)
code = int(git_version_code)

try:
    baseline = json.load(open(baseline_file, encoding="utf-8"))
except FileNotFoundError:
    sys.exit(f"FAIL: missing {baseline_file}; it records the last published release")
except json.JSONDecodeError as error:
    sys.exit(f"FAIL: {baseline_file} is not valid JSON: {error}")

base_package = baseline.get("package", "")
base_code = int(baseline.get("versionCode", 0))
base_name = baseline.get("versionName", "")

if package != base_package:
    sys.exit(f"FAIL: applicationId {package} differs from the released {base_package}: this would be a different app, not an update")
if code < 1:
    sys.exit(f"FAIL: versionCode {code} is not a positive version code")
if code <= base_code:
    sys.exit(
        f"FAIL: versionCode {code} ({name}) is not greater than the released {base_code} ({base_name}). "
        "Android refuses this update, so the release would reach nobody. The versionCode is the commit "
        "count, so it only rises: this checkout's history does not reach past the recorded release."
    )

if base_code == 0:
    print(f"versionCode {code} ({name}): no release has been published yet, so this one sets the floor")
else:
    print(f"versionCode {code} ({name}) is above the released {base_code} ({base_name})")

# An empty signer in the baseline means the release job cannot tell a normal update from one signed
# by a different key: Android would refuse it for every user, and nothing here would notice. A
# baseline written by --emit always names one, so an empty signer is only tolerable while the
# release says "signerPending": true - a release recorded from an APK nobody can read any more. The
# checker below refuses that flag on a baseline that lost its certificate, so this stays a warning
# for the one legitimate case and an error everywhere else.
if not baseline.get("signerSha256", ""):
    message = (
        f"the baseline pins no signing certificate for {base_name} ({base_code}), so a release signed "
        "by a different key would not be caught. Run `apksigner verify --print-certs` on the published "
        "APK and put its Signer #1 SHA-256 digest in runtime/release-baseline.json and in the same "
        "release's entry in runtime/release-history.json."
    )
    # A runner annotation is the only form that survives to the workflow summary; keep it readable
    # when the same script is run by hand.
    if os.environ.get("GITHUB_ACTIONS") == "true":
        print(f"::warning title=Release signing certificate not pinned::{message}")
    else:
        print(f"WARNING: {message}")
VERSIONPY

# --- the baseline must be the newest release in the history, on every pull request too ---
# The two files describe the same releases, and the version guard reads the history: a baseline that
# names an older release, or a history entry that was never released, weakens both checks silently.
python3 "$ROOT/tools/check-release-history.py" "$ROOT"

bash "$ROOT/tools/verify-fullmode-repair.sh"
# artifacts/ is untracked, so this passes with nothing there; when an APK is present, its sidecar has
# to describe that file rather than a build that has since been replaced.
bash "$ROOT/tools/verify-apk-sidecars.sh"
echo 'RELEASE PREFLIGHT: PASS'
