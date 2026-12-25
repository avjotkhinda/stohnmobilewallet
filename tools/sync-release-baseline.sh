#!/usr/bin/env bash
# Syncs runtime/release-baseline.json and runtime/release-history.json from the
# newest successful release artifact, so a release record never has to be copied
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
[ -f "$tracked" ] || { echo "no baseline at $tracked" >&2; exit 1; }

gh api "repos/$REPO/actions/artifacts?name=$ARTIFACT&per_page=100" \
    --jq '.artifacts[] | [.id, .workflow_run.id, .expired] | @tsv' > "$work/artifacts" 2> "$work/err" \
    || { echo "cannot list artifacts: $(head -1 "$work/err")" >&2; exit 1; }

artifact_id=""
artifact_run=""
expired=0
while IFS=$'\t' read -r candidate run expired_flag; do
    [ -n "${candidate:-}" ] || continue
    [ "$run" = "${GITHUB_RUN_ID:-}" ] && continue
    if [ "$expired_flag" = "true" ]; then
        expired=$((expired + 1))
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
        echo "no release artifact found for $ARTIFACT" >&2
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

artifact_code=$(python3 -c "import json,sys; print(int(json.load(open(sys.argv[1])).get('versionCode',0)))" "$work/emitted.json")
committed_code=$(python3 -c "import json,sys; print(int(json.load(open(sys.argv[1])).get('versionCode',0)))" "$tracked")

if [ "$FORCE" -eq 0 ] && [ "$artifact_code" -le "$committed_code" ]; then
    echo "committed baseline ($committed_code) is already at or ahead of the artifact ($artifact_code); nothing to do"
    exit 0
fi

cp "$work/emitted.json" "$ROOT/runtime/release-baseline.json"
cp "$work/history.json" "$ROOT/runtime/release-history.json"

python3 "$ROOT/tools/check-release-history.py"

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
