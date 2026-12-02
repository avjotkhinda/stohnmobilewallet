#!/usr/bin/env bash
# Records a published release's signing certificate in the two tracked release files.
#
# usage: record-release-baseline.sh <release-apk>
#
# runtime/release-baseline.json records the last release that actually went out, including the
# SHA-256 of the certificate that signed it, and runtime/release-history.json lists every release.
# scripts/verify-upgrade-compatibility.sh --emit writes both from an APK, and the release job uploads
# them with the artifact. This is the step after publishing: read the released APK - the release
# download, or the copy in that run's artifact - and commit the two files it rewrites.
#
# A build this cannot read a certificate from is refused, so an unsigned APK is never recorded as a
# release. Recording a real release is also what clears the preflight's "baseline pins no
# certificate" warning for good: the emitted baseline carries no exemption, so
# tools/check-release-history.py keeps the two files from drifting back.
#
# The SDK build-tools must be reachable through ANDROID_SDK_ROOT or ANDROID_HOME, the same
# requirement as verify-upgrade-compatibility.sh.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
baseline="$root/runtime/release-baseline.json"
history="$root/runtime/release-history.json"

usage() {
  cat >&2 <<'TXT'
usage: record-release-baseline.sh <release-apk>

Records a release APK's signing certificate in runtime/release-baseline.json and appends the
release to runtime/release-history.json, then validates the two files.

  <release-apk>   an APK signed with the release keystore (downloaded, or built locally with it)
TXT
}

case ${1:-} in
  -h | --help)
    usage
    exit 0
    ;;
  "")
    usage
    exit 1
    ;;
  -*)
    echo "unknown option: $1" >&2
    usage
    exit 1
    ;;
esac

apk=$1
shift
[[ $# -eq 0 ]] || {
  echo "only one APK can be recorded at a time" >&2
  exit 1
}
[[ -f "$apk" ]] || {
  echo "no such APK: $apk" >&2
  exit 1
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$baseline" "$work/baseline.bak"
cp "$history" "$work/history.bak"

# Every failure past this point takes the tracked files back with it: a half-recorded release is
# worse than none, because the history would name a version the baseline does not, and the next
# preflight would refuse to run at all.
fail() {
  echo "FAIL: $*" >&2
  cp "$work/baseline.bak" "$baseline"
  cp "$work/history.bak" "$history"
  echo "runtime/release-baseline.json and runtime/release-history.json were left as they were" >&2
  exit 1
}

echo "reading the signing certificate out of $apk"
bash "$root/scripts/verify-upgrade-compatibility.sh" "$apk" --emit "$work/baseline.json" ||
  fail "the APK could not be read as a release; nothing was recorded"
cp "$work/baseline.json" "$baseline"

if ! python3 "$root/tools/check-release-history.py" "$root" >"$work/history-check.txt" 2>&1; then
  cat "$work/history-check.txt" >&2
  fail "runtime/release-baseline.json and runtime/release-history.json do not describe the same release"
fi
cat "$work/history-check.txt"

python3 - "$baseline" <<'PY'
import json
import sys

record = json.load(open(sys.argv[1], encoding="utf-8"))
print(
    f"recorded {record['versionName']} ({record['versionCode']}), signed by {record['signerSha256']}"
)
PY

echo
echo "commit both files: the release artifact expires, and the record of this release goes with it."
echo "  git add runtime/release-baseline.json runtime/release-history.json"
echo "  git commit -m 'Record the release signing certificate'"
