#!/usr/bin/env bash
#
# Fails when scripts/record-release-baseline.sh stops guarding its arguments or recording a release
# correctly.
#
# That script is a manual step run after a release is published, so nothing in the pipeline that
# builds an APK ever calls it, and its failure modes are quiet: a release recorded against the wrong
# certificate, or a baseline and history that describe different releases, only surface at the next
# preflight - or at the next update a user cannot install. So this drives the real script against a
# real APK in a copy of the tracked release files:
#
#   * every argument guard exits 1, --help exits 0, and none of them changes the two files;
#   * recording the fixture writes its package, versionCode, versionName and certificate into
#     runtime/release-baseline.json, adds the same release to runtime/release-history.json, and the
#     recorded baseline then accepts that APK in verify-upgrade-compatibility.sh check mode;
#   * recording it twice replaces its entry instead of adding the release a second time;
#   * an APK that cannot be read as a release exits 1 and leaves both files byte-identical, which is
#     the rollback that keeps a half-recorded release out of the baseline.
#
# The fixture is the debug APK this job already built, re-signed with a throwaway key: the
# certificate under test is then not the one the build happens to carry, so a script that read the
# wrong APK (or the baseline it already had) would not accidentally agree.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"

fail() {
  echo "RECORD BASELINE: FAIL: $*" >&2
  exit 1
}

sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
[[ -n "$sdk" ]] || fail "ANDROID_SDK_ROOT or ANDROID_HOME must be set; the release files are only readable with the SDK build-tools"
find_tool() {
  local name=$1 candidate
  candidate=$(find "$sdk/build-tools" -maxdepth 2 -type f -name "$name" 2>/dev/null | sort -V | tail -1)
  [[ -n "$candidate" ]] || fail "no $name in $sdk/build-tools"
  printf '%s' "$candidate"
}
apksigner=$(find_tool apksigner)
aapt2=$(find_tool aapt2)
command -v keytool >/dev/null 2>&1 || fail "keytool is required to sign the fixture"

fixture_source=$(ls app/build/outputs/apk/debug/*.apk 2>/dev/null | head -1)
[[ -n "$fixture_source" ]] || fail "no debug APK to build a fixture from; run ./gradlew assembleDebug first"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The script derives its paths from its own location, so a copy of everything it reads and writes
# records into the copy's runtime/ and the tracked files are never touched.
repo="$work/repo"
mkdir -p "$repo"
cp -a scripts tools runtime "$repo/"

keystore="$work/fixture.jks"
password=record-fixture
keytool -genkeypair -keystore "$keystore" -storetype PKCS12 -storepass "$password" \
  -keypass "$password" -alias record-fixture -keyalg RSA -keysize 2048 -validity 1 \
  -dname "CN=record-fixture" -noprompt >/dev/null 2>&1 ||
  fail "could not create the fixture signing key"
fixture="$work/fixture.apk"
# apksigner's own message is the only useful thing when either step breaks, so it is kept and
# shown: a bare "does not verify" reads as a bug in this check rather than in what it signed.
if ! sign_output=$("$apksigner" sign --ks "$keystore" --ks-pass "pass:$password" \
  --key-pass "pass:$password" --out "$fixture" "$fixture_source" 2>&1); then
  printf '%s\n' "$sign_output" >&2
  fail "could not sign the fixture APK"
fi
if ! verify_output=$("$apksigner" verify --print-certs "$fixture" 2>&1); then
  printf '%s\n' "$verify_output" >&2
  fail "the fixture APK does not verify, so it cannot stand in for a release"
fi

# The expected certificate comes from the keystore that signed it, not from apksigner's report of
# the APK: then the record under test is compared against an independently derived digest rather
# than against another reading of the same file by the same tool.
if ! keytool -exportcert -keystore "$keystore" -storepass "$password" -alias record-fixture \
  -rfc > "$work/cert.pem"; then
  fail "could not read the fixture certificate back out of the keystore"
fi
signer=$(python3 - "$work/cert.pem" <<'PY'
import base64
import hashlib
import sys

pem = open(sys.argv[1], encoding="utf-8").read()
der = base64.b64decode("".join(line for line in pem.splitlines() if not line.startswith("-----")))
print(hashlib.sha256(der).hexdigest())
PY
)
[[ -n "$signer" ]] || fail "could not derive the fixture certificate's SHA-256 digest"
badging=$("$aapt2" dump badging "$fixture" 2>/dev/null)
package=$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1)
version_code=$(printf '%s\n' "$badging" | sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p" | head -1)
version_name=$(printf '%s\n' "$badging" | sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" | head -1)
[[ -n "$package" && -n "$version_code" ]] || fail "cannot read package/versionCode from the fixture APK"
echo "fixture: $package $version_name ($version_code), signed by $signer"

snapshot() {
  (cd "$repo" && sha256sum runtime/release-baseline.json runtime/release-history.json)
}

# <label> <expected exit> <text the output must contain> [arguments...]
expect() {
  local label=$1 want=$2 text=$3
  shift 3
  local output status
  set +e
  output=$(cd "$repo" && bash scripts/record-release-baseline.sh "$@" 2>&1)
  status=$?
  set -e
  if [[ $status -ne $want ]]; then
    printf '%s\n' "$output" >&2
    fail "$label: exit $status, wanted $want"
  fi
  if ! grep -qF -- "$text" <<<"$output"; then
    printf '%s\n' "$output" >&2
    fail "$label: output does not mention '$text'"
  fi
  echo "  ok  $label"
}

before=$(snapshot)
expect "no arguments is a usage error" 1 "usage: record-release-baseline.sh <release-apk>"
expect "--help explains itself" 0 "usage: record-release-baseline.sh <release-apk>" --help
# The withdrawn --run/--repo mode must not come back silently: an option it no longer understands is
# an error, not an ignored positional argument.
expect "an unknown option is refused" 1 "unknown option: --run" --run 7
expect "a second APK is refused" 1 "only one APK can be recorded at a time" "$fixture" "$fixture"
expect "a missing path is refused" 1 "no such APK" "$work/does-not-exist.apk"
[[ "$before" == "$(snapshot)" ]] || fail "an argument guard changed the tracked release files"

# <label> <expected exit> <text the output must contain>, running the upgrade check on the fixture.
sdk_check() {
  local label=$1 want=$2 text=$3 output status
  set +e
  output=$(cd "$repo" && bash scripts/verify-upgrade-compatibility.sh "$fixture" 2>&1)
  status=$?
  set -e
  if [[ $status -ne $want ]]; then
    printf '%s\n' "$output" >&2
    fail "$label: exit $status, wanted $want"
  fi
  if ! grep -qF -- "$text" <<<"$output"; then
    printf '%s\n' "$output" >&2
    fail "$label: output does not mention '$text'"
  fi
  echo "  ok  $label"
}

echo "recording the fixture"
if ! output=$(cd "$repo" && bash scripts/record-release-baseline.sh "$fixture" 2>&1); then
  printf '%s\n' "$output" >&2
  fail "recording the fixture failed"
fi
printf '%s\n' "$output" | sed 's/^/  /'

python3 - "$repo/runtime/release-baseline.json" "$repo/runtime/release-history.json" \
  "$package" "$version_code" "$version_name" "$signer" <<'PY' || exit 1
import json
import sys

baseline_path, history_path, package, code, name, signer = sys.argv[1:7]
code = int(code)
baseline = json.load(open(baseline_path, encoding="utf-8"))
history = json.load(open(history_path, encoding="utf-8"))


def fail(message):
    print(f"RECORD BASELINE: FAIL: {message}", file=sys.stderr)
    sys.exit(1)


wanted = {
    "package": package,
    "versionCode": code,
    "versionName": name,
    "signerSha256": signer,
}


def check(record, where, fields):
    for field in fields:
        if record.get(field) != wanted[field]:
            fail(
                f"{where} records {field}={record.get(field)!r}, "
                f"the fixture carries {wanted[field]!r}"
            )


# The baseline names the app; a history entry is one release of that same app, so it carries no
# package field of its own.
check(baseline, "runtime/release-baseline.json", wanted)

releases = history.get("releases", [])
matching = [release for release in releases if release.get("versionCode") == code]
if len(matching) != 1:
    fail(f"runtime/release-history.json holds {len(matching)} entries for versionCode {code}, wanted 1")
check(
    matching[0],
    f"the versionCode {code} entry in runtime/release-history.json",
    ("versionCode", "versionName", "signerSha256"),
)
if max(release.get("versionCode", 0) for release in releases) != code:
    fail("the recorded baseline is not the newest entry in runtime/release-history.json")
print(f"  ok  baseline and history both record {name} ({code})")
PY

echo "checking the recorded baseline is the one the upgrade check compares against"
# The recorded release is this APK, so re-checking it has to be refused for the version it already
# is - which only happens if the check is reading what was just recorded.
sdk_check "the recorded baseline refuses the same versionCode again" 1 "is not greater than the released"

echo "recording the same APK again"
if ! output=$(cd "$repo" && bash scripts/record-release-baseline.sh "$fixture" 2>&1); then
  printf '%s\n' "$output" >&2
  fail "recording the fixture a second time failed"
fi
python3 - "$repo/runtime/release-history.json" "$version_code" <<'PY' || exit 1
import json
import sys

history_path, code = sys.argv[1], int(sys.argv[2])
releases = json.load(open(history_path, encoding="utf-8")).get("releases", [])
matching = [release for release in releases if release.get("versionCode") == code]
if len(matching) != 1:
    print(
        f"RECORD BASELINE: FAIL: recording the same APK twice left {len(matching)} entries for "
        f"versionCode {code}; a re-record must replace its entry, not append a second one",
        file=sys.stderr,
    )
    sys.exit(1)
print(f"  ok  a second record still leaves one entry for versionCode {code}")
PY

# An APK that cannot be read as a release is refused before anything is written.
before=$(snapshot)
printf 'this is not an APK\n' > "$work/not-an-apk.apk"
expect "an unreadable APK is refused" 1 "could not be read as a release" "$work/not-an-apk.apk"
[[ "$before" == "$(snapshot)" ]] || fail "a refused APK changed the tracked release files"

# And a release that records fine but leaves the two files disagreeing must take them both back: a
# history that names a newer release than the baseline stops the next preflight from running at all.
# Recording this APK against a history that already holds a later release is that situation.
python3 - "$repo/runtime/release-history.json" "$signer" "$version_code" <<'PY' || exit 1
import json
import sys

path, signer, code = sys.argv[1], sys.argv[2], int(sys.argv[3])
history = json.load(open(path, encoding="utf-8"))
# Drop the fixture's own entry, so recording it again really rewrites both files: otherwise the
# failed run is a no-op and an absent rollback would go unnoticed.
history["releases"] = [r for r in history["releases"] if r.get("versionCode") != code]
history["releases"].append({"versionCode": 999, "versionName": "9.9", "signerSha256": signer})
with open(path, "w", encoding="utf-8") as out:
    json.dump(history, out, indent=2)
    out.write("\n")
PY
before=$(snapshot)
expect "a history that is ahead of the baseline is refused" 1 \
  "do not describe the same release" "$fixture"
[[ "$before" == "$(snapshot)" ]] ||
  fail "a half-recorded release was left in place; the rollback did not restore both files"
echo "  ok  both files are byte-identical again"

echo "RECORD BASELINE: PASS: argument guards, record/validate and the rollback path hold against a re-signed fixture APK"
