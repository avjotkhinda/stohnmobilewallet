#!/usr/bin/env bash
# Syncs runtime/release-baseline.json and runtime/release-history.json from the
# newest *successful* release artifact, so a release record never has to be copied
# by hand.
#
# usage: tools/sync-release-baseline.sh [--commit] [--force] [--repo owner/name] [--artifact name]
#
# --commit   stage and commit the two files when they change.
# --force    overwrite even when the artifact is not newer than the committed baseline.
# Without --commit the files are written and checked, but not committed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REPO="${GITHUB_REPOSITORY:-avjotkhinda/stohnmobilewallet}"
ARTIFACT="stohn-wallet-release-apk"
COMMIT=0
FORCE=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --commit) COMMIT=1; shift ;;
        --force) FORCE=1; shift ;;
        --repo) REPO="${2:?--repo needs owner/name}"; shift 2 ;;
        --artifact) ARTIFACT="${2:?--artifact needs a name}"; shift 2 ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done

command -v gh >/dev/null || { echo "gh is required" >&2; exit 1; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 1; }
command -v unzip >/dev/null || { echo "unzip is required" >&2; exit 1; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

tracked="$ROOT/runtime/release-baseline.json"
tracked_history="$ROOT/runtime/release-history.json"
[ -f "$tracked" ] || { echo "no baseline at $tracked" >&2; exit 1; }
[ -f "$tracked_history" ] || { echo "no history at $tracked_history" >&2; exit 1; }

# List artifacts newest-first by creation time. Include created_at so the order is explicit
# rather than relying on the API's default ordering.
if ! gh api "repos/$REPO/actions/artifacts?name=$ARTIFACT&per_page=100&sort=created&direction=desc" \
        --jq '.artifacts[] | [.id, .workflow_run.id, .expired, .created_at, .name] | @tsv' \
        > "$work/artifacts" 2> "$work/err"; then
    echo "cannot list artifacts: $(head -1 "$work/err")" >&2
    exit 1
fi

# Sort explicitly by creation time, newest first.
LC_ALL=C sort -t $'\t' -k4,4r "$work/artifacts" -o "$work/artifacts"

# Pick the newest artifact whose workflow run completed successfully.
artifact_id=""
artifact_run=""
expired=0
while IFS=$'\t' read -r candidate run expired_flag created name; do
    [ -n "${candidate:-}" ] || continue
    [ "$run" = "${GITHUB_RUN_ID:-}" ] && continue
    if [ "$expired_flag" = "true" ]; then
        expired=$((expired + 1))
        continue
    fi
    # Require the associated workflow run to have completed successfully.
    if ! gh api "repos/$REPO/actions/runs/$run" --jq '[.status, .conclusion] | @tsv' \
            > "$work/runstatus" 2> "$work/err"; then
        echo "cannot read run $run: $(head -1 "$work/err")" >&2
        continue
    fi
    read -r status conclusion < "$work/runstatus" || true
    if [ "$status" != "completed" ] || [ "$conclusion" != "success" ]; then
        echo "skipping artifact $candidate (run $run: status=$status conclusion=$conclusion)" >&2
        continue
    fi
    artifact_id=$candidate
    artifact_run=$run
    break
done < "$work/artifacts" || true

if [ -z "$artifact_id" ]; then
    if [ "$expired" -gt 0 ]; then
        echo "the newest release artifact has expired; nothing to sync" >&2
    else
        echo "no successful release artifact found for $ARTIFACT" >&2
    fi
    exit 1
fi

echo "using artifact $artifact_id from run $artifact_run"

if ! gh api "repos/$REPO/actions/artifacts/$artifact_id/zip" > "$work/artifact.zip" 2> "$work/err"; then
    echo "cannot download artifact $artifact_id: $(head -1 "$work/err")" >&2
    exit 1
fi

baseline_entry=$(unzip -Z1 "$work/artifact.zip" 2>/dev/null | grep -E '(^|/)release-baseline\.json$' | head -1 || true)
history_entry=$(unzip -Z1 "$work/artifact.zip" 2>/dev/null | grep -E '(^|/)release-history\.json$' | head -1 || true)
[ -n "$baseline_entry" ] || { echo "artifact has no release-baseline.json" >&2; exit 1; }
[ -n "$history_entry" ] || { echo "artifact has no release-history.json" >&2; exit 1; }

unzip -p "$work/artifact.zip" "$baseline_entry" > "$work/emitted.json"
unzip -p "$work/artifact.zip" "$history_entry" > "$work/history.json"

# Validate the downloaded JSON in a temporary directory before touching tracked files.
python3 - "$work/emitted.json" "$work/history.json" <<'PY'
import json, sys

def load(path, role):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        sys.exit(f"FAIL: no {role} at {path}")
    except json.JSONDecodeError as e:
        sys.exit(f"FAIL: {role} {path} is not valid JSON: {e}")

baseline = load(sys.argv[1], "emitted baseline")
history = load(sys.argv[2], "emitted history")

if not isinstance(baseline, dict):
    sys.exit("FAIL: emitted baseline is not a JSON object")
if not isinstance(history, dict):
    sys.exit("FAIL: emitted history is not a JSON object")

code = baseline.get("versionCode")
name = baseline.get("versionName")
signer = baseline.get("signerSha256")
if not isinstance(code, int) or code <= 0:
    sys.exit("FAIL: emitted baseline has no positive integer versionCode")
if not isinstance(name, str) or not name:
    sys.exit("FAIL: emitted baseline has no versionName")
if not isinstance(signer, str) or not signer:
    sys.exit("FAIL: emitted baseline has no signerSha256")

releases = history.get("releases")
if not isinstance(releases, list) or not releases:
    sys.exit("FAIL: emitted history has no releases list")
newest = releases[-1]
if not isinstance(newest, dict):
    sys.exit("FAIL: newest history entry is not an object")
if newest.get("versionCode") != code:
    sys.exit(f"FAIL: history newest versionCode {newest.get('versionCode')} != baseline {code}")
if newest.get("versionName") != name:
    sys.exit(f"FAIL: history newest versionName {newest.get('versionName')} != baseline {name}")
if newest.get("signerSha256") and newest.get("signerSha256") != signer:
    sys.exit("FAIL: history newest signer does not match the baseline signer")

print(f"VALID: {name} ({code}) signer {signer[:12]}...")
PY

artifact_code=$(python3 -c "import json,sys; print(int(json.load(open(sys.argv[1])).get('versionCode',0)))" "$work/emitted.json")
committed_code=$(python3 -c "import json,sys; print(int(json.load(open(sys.argv[1])).get('versionCode',0)))" "$tracked")

if [ "$FORCE" -eq 0 ] && [ "$artifact_code" -le "$committed_code" ]; then
    echo "committed baseline ($committed_code) is already at or ahead of the artifact ($artifact_code); nothing to do"
    exit 0
fi

# Back up the tracked files for rollback, then replace them.
cp "$tracked" "$work/baseline.bak"
cp "$tracked_history" "$work/history.bak"

rollback() {
    cp "$work/baseline.bak" "$tracked"
    cp "$work/history.bak" "$tracked_history"
}

if ! cp "$work/emitted.json" "$tracked"; then
    rollback
    echo "failed to write baseline; rolled back" >&2
    exit 1
fi
if ! cp "$work/history.json" "$tracked_history"; then
    rollback
    echo "failed to write history; rolled back" >&2
    exit 1
fi

# Run the project's consistency check; roll back on failure.
if ! python3 "$ROOT/tools/check-release-history.py" > "$work/check.out" 2>&1; then
    rollback
    echo "consistency check failed; rolled back:" >&2
    cat "$work/check.out" >&2
    exit 1
fi
cat "$work/check.out"

if [ "$COMMIT" -eq 1 ]; then
    cd "$ROOT"
    git add runtime/release-baseline.json runtime/release-history.json
    if git diff --cached --quiet; then
        echo "no change to commit"
        exit 0
    fi
    version_name=$(python3 -c "import json,sys; print(json.load(open(sys.argv[1])).get('versionName',''))" "$ROOT/runtime/release-baseline.json")
    git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
        commit -m "Record the ${version_name} (${artifact_code}) release baseline" \
        -m "Synced from the latest release artifact ($artifact_id, run $artifact_run)." \
        -m "🤖 Generated with Freebuff" \
        -m "Co-Authored-By: Freebuff <noreply@freebuff.com>"
    echo "committed the ${version_name} (${artifact_code}) release baseline"
fi

echo "synced runtime/release-baseline.json and runtime/release-history.json from artifact $artifact_id"
