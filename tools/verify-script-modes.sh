#!/usr/bin/env bash
set -euo pipefail
# git records an executable bit, and a tracked script that lost it still runs through
# "bash scripts/foo.sh" - which is how every CI step here calls a script - so nothing in the build
# notices. What breaks is the documented way of running it: "./scripts/foo.sh" answers "Permission
# denied", and only the person at that moment finds out. This reads the mode from the index, so the
# check sees the bit CI checks out rather than whatever this machine's file system happens to hold.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
fail(){ echo "SCRIPT MODES: FAIL: $*" >&2; exit 1; }
pass(){ echo "SCRIPT MODES: PASS: $*"; }

git ls-files >/dev/null 2>&1 || fail "not a git working tree; there is nothing to check"

checked=0
bad=()
while IFS= read -r entry; do
  [[ -z "$entry" ]] && continue
  mode="${entry%% *}"
  path="${entry#*$'\t'}"
  checked=$((checked + 1))
  [[ "$mode" == "100755" ]] || bad+=("$mode $path")
done < <(git ls-files -s -- 'scripts/*.sh' 'tools/*.sh')

if (( ${#bad[@]} > 0 )); then
  echo "SCRIPT MODES: tracked script(s) without the executable bit:" >&2
  printf '  %s\n' "${bad[@]}" >&2
  fail "${#bad[@]} of $checked tracked scripts are not mode 100755; restore the bit with: git update-index --chmod=+x <path>, then commit"
fi

pass "all $checked tracked scripts under scripts/ and tools/ are executable"
