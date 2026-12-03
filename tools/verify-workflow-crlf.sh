#!/usr/bin/env bash
set -euo pipefail
# Every workflow file is committed as LF. A CRLF sneaking in (an editor that
# re-saves with Windows line endings, or a copy-paste from a web form) breaks
# YAML parsing on the runner in confusing ways and shows up as a failed job with
# no useful message, so this check scans .github/workflows for any CR byte and
# fails before that happens. It runs beside the other repository-shape checks.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="$ROOT/.github/workflows"

fail(){ echo "WORKFLOW CRLF: FAIL: $*" >&2; exit 1; }
pass(){ echo "WORKFLOW CRLF: PASS: $*"; }

[[ -d "$DIR" ]] || fail ".github/workflows is missing"

bad=()
while IFS= read -r -d '' file; do
  if grep -q $'\r' "$file"; then
    bad+=("${file#"$ROOT"/}")
  fi
done < <(find "$DIR" -type f -print0 | sort -z)

if (( ${#bad[@]} > 0 )); then
  echo "WORKFLOW CRLF: these files contain CRLF line endings:" >&2
  printf '  %s\n' "${bad[@]}" >&2
  fail "re-save them as LF-only (e.g. sed -i 's/\\r$//' <file>)"
fi

count="$(find "$DIR" -type f | wc -l | tr -d ' ')"
pass "$count workflow file(s) checked, none with CRLF line endings"