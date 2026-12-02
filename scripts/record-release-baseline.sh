#!/usr/bin/env bash
# Records the release signing certificate in the two tracked release files.
#
# usage: record-release-baseline.sh <release-apk>
#        record-release-baseline.sh --run <run-id> --repo <owner/name> [--artifact <name>]
#
# runtime/release-baseline.json records the last release that actually went out, including the
# SHA-256 of the certificate that signed it. scripts/verify-upgrade-compatibility.sh --emit writes
# that record from the APK, and the release job runs it and uploads the result; this script is the
# step in between: take the emitted record - from the artifact of the run that produced it, or
# straight from the APK - and put it in the two tracked files, then validate them.
#
# Until the baseline names a certificate it carries "signerPending": true, and the release preflight
# warns on every build that a release signed by a different key would not be caught. Recording a
# real release here is what clears that warning for good: the emitted baseline never carries the
# exemption, so once a digest is in place tools/check-release-history.py keeps the two files from
# drifting back.
#
# With --run the artifact is fetched with gh, so gh must be installed and authenticated, and the run
# must have succeeded. With an APK the SDK build-tools must be reachable through ANDROID_SDK_ROOT or
# ANDROID_HOME, the same requirement as verify-upgrade-compatibility.sh.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
baseline="$root/runtime/release-baseline.json"
history="$root/runtime/release-history.json"

usage() {
  cat >&2 <<'TXT'
usage: record-release-baseline.sh <release-apk>
       record-release-baseline.sh --run <run-id> --repo <owner/name> [--artifact <name>]

Records a release APK's signing certificate in runtime/release-baseline.json and appends the
release to runtime/release-history.json, then validates the two files.

  <release-apk>   an APK signed with the release keystore (downloaded, or built locally with it)
  --run <id>      a successful android-build run whose artifact holds the emitted files
  --repo <name>   owner/name of the repository, required with --run
  --artifact      artifact name, default stohn-wallet-release-apk
TXT
}

apk=""
run_id=""
repo=""
artifact="stohn-wallet-release-apk"
while (( $# )); do
  case $1 in
    --run)
      run_id=${2:?--run needs a run id}
      shift 2
      ;;
    --repo)
      repo=${2:?--repo needs owner/name}
      shift 2
      ;;
    --artifact)
      artifact=${2:?--artifact needs a name}
      shift 2
      ;;
    -h | --help)
      usage
      exit 0
      ;;
    -*)
      echo "unknown option: $1" >&2
      usage
      exit 1
      ;;
    *)
      [[ -z "$apk" ]] || {
        echo "only one APK can be recorded at a time" >&2
        exit 1
      }
      apk=$1
      shift
      ;;
  esac
done

[[ -n "$apk" || -n "$run_id" ]] || {
  usage
  exit 1
}
[[ -z "$apk" || -z "$run_id" ]] || {
  echo "give either an APK or --run, not both" >&2
  exit 1
}
[[ -z "$run_id" || -n "$repo" ]] || {
  echo "--run also needs --repo owner/name" >&2
  exit 1
}

verifier="$root/scripts/verify-upgrade-compatibility.sh"
checker="$root/tools/check-release-history.py"
[[ -f "$verifier" && -f "$checker" ]] || {
  echo "this script has to run inside the repository checkout" >&2
  exit 1
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$baseline" "$work/baseline.bak"
cp "$history" "$work/history.bak"

restore() {
  cp "$work/baseline.bak" "$baseline"
  cp "$work/history.bak" "$history"
}

# Every failure past this point takes the tracked files back with it: a half-recorded release is
# worse than none, because the history would name a version the baseline does not, and the next
# preflight would refuse to run at all.
fail() {
  echo "FAIL: $*" >&2
  restore
  echo "runtime/release-baseline.json and runtime/release-history.json were left as they were" >&2
  exit 1
}

record_apk() {
  local file=$1
  echo "reading the signing certificate out of $file"
  if ! bash "$verifier" "$file" --emit "$work/baseline.json"; then
    fail "the APK could not be read as a release; nothing was recorded"
  fi
  cp "$work/baseline.json" "$baseline"
}

if [[ -n "$run_id" ]]; then
  command -v gh >/dev/null 2>&1 || {
    echo "gh is required for --run: install the GitHub CLI and authenticate it" >&2
    exit 1
  }
  # A failed or cancelled run can still leave an artifact behind, and one from a run that never
  # published would record a version nobody can install over.
  conclusion=$(gh run view "$run_id" --repo "$repo" --json conclusion --jq '.conclusion' 2>/dev/null || true)
  if [[ -n "$conclusion" && "$conclusion" != "success" ]]; then
    echo "FAIL: run $run_id concluded '${conclusion}'; record only a successful release run" >&2
    exit 1
  fi
  echo "downloading artifact '$artifact' from $repo run $run_id"
  if ! gh run download "$run_id" --repo "$repo" --name "$artifact" --dir "$work/artifact"; then
    echo "FAIL: could not download '$artifact' from run $run_id; check that the run succeeded and the artifact has not expired" >&2
    exit 1
  fi
  apk_file=$(find "$work/artifact" -type f -name '*.apk' | head -n1 || true)
  baseline_file=$(find "$work/artifact" -type f -name 'release-baseline.json' | head -n1 || true)
  history_file=$(find "$work/artifact" -type f -name 'release-history.json' | head -n1 || true)
  sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
  if [[ -n "$apk_file" && -n "$sdk" ]]; then
    # The APK is the thing that was signed, so it beats the JSON beside it when the tools are here
    # to read it. The JSON path below exists for a machine without the SDK.
    record_apk "$apk_file"
  elif [[ -n "$baseline_file" && -n "$history_file" ]]; then
    echo "no SDK build-tools here, so the emitted files are installed as they were written"
    cp "$baseline_file" "$baseline"
    cp "$history_file" "$history"
  else
    echo "FAIL: the artifact holds neither a signed APK nor the emitted baseline and history; was that run built with the keystore secrets?" >&2
    exit 1
  fi
else
  [[ -f "$apk" ]] || {
    echo "no such APK: $apk" >&2
    exit 1
  }
  record_apk "$apk"
fi

signer=$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8")).get("signerSha256", ""))' "$baseline")
[[ -n "$signer" ]] || fail "the recorded baseline names no signing certificate, which means that build was never signed with the release keystore"

if ! python3 "$checker" "$root" >"$work/history-check.txt" 2>&1; then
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
echo
(
  cd "$root"
  git diff --stat -- runtime/release-baseline.json runtime/release-history.json
) || true
