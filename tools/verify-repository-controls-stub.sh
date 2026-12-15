#!/usr/bin/env bash
set -euo pipefail
# Stub-API cases for tools/verify-repository-controls.sh.
#
# The script's ruleset branch was only ever exercised against a classic branch protection
# rule. This harness stands up a local API that answers with a real ruleset payload (the
# shape GitHub returns from GET /repos/{owner}/{repo}/rulesets/{id}) and runs the real
# script against it, so both the passing and the failing signed-commit cases are covered.
#
#   tools/verify-repository-controls-stub.sh
#
# No network and no token: the stub is on 127.0.0.1 and GH_TOKEN is unset.
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

cat > "$work/stub.py" <<'PY'
import http.server
import json
import sys

port = int(sys.argv[1])
scenario = sys.argv[2]          # signed | unsigned
listmode = sys.argv[3] if len(sys.argv) > 3 else "withcond"
base = "/repos/avjotkhinda/stohnmobilewallet"

with_bypass = "bypass" in scenario
if "signed" in scenario and "unsigned" not in scenario:
    rules = [
        {"type": "pull_request", "parameters": {"required_approving_review_count": 1,
            "dismiss_stale_reviews_on_push": True, "require_code_owner_review": True}},
        {"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "build"}, {"context": "release-smoke"},
                {"context": "Verification metadata is minimal and complete"}],
            "strict_required_status_checks_policy": True}},
        {"type": "non_fast_forward"},
        {"type": "deletion"},
        {"type": "required_signatures"},
    ]
else:
    rules = [
        {"type": "pull_request", "parameters": {"required_approving_review_count": 1,
            "dismiss_stale_reviews_on_push": True, "require_code_owner_review": True}},
        {"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "build"}, {"context": "release-smoke"},
                {"context": "Verification metadata is minimal and complete"}],
            "strict_required_status_checks_policy": True}},
        {"type": "non_fast_forward"},
        {"type": "deletion"},
    ]

bypass_actors = ([{"actor_id": 99, "actor_type": "Integration", "bypass_mode": "always"}]
                 if with_bypass else [])

full = {
    "id": 42, "name": "main", "target": "branch", "source_type": "Repository",
    "source": "avjotkhinda/stohnmobilewallet", "enforcement": "active",
    "bypass_actors": bypass_actors,
    "current_user_can_bypass": "never", "node_id": "RRS_x",
    "conditions": {"ref_name": {"include": ["~DEFAULT_BRANCH"], "exclude": []}},
    "rules": rules,
    "created_at": "2024-01-01T00:00:00Z", "updated_at": "2024-01-01T00:00:00Z",
}

if listmode == "withcond":
    listed = [{"id": 42, "name": "main", "target": "branch", "enforcement": "active",
        "conditions": {"ref_name": {"include": ["~DEFAULT_BRANCH"], "exclude": []}}}]
else:
    # The list endpoint does not always carry `conditions`; the script must still find the ruleset.
    listed = [{"id": 42, "name": "main", "target": "branch", "enforcement": "active"}]

store = {}
store[f"{base}/rulesets"] = (200, listed)
store[f"{base}/rulesets/42"] = (200, full)
store[f"{base}/branches/main/protection"] = (404, {"message": "Not Found"})
store[f"{base}/branches/main/protection/required_signatures"] = (404, {"message": "Not Found"})
if scenario == "rulesets_denied":
    denied = (403, {"message": "Resource not accessible by integration"})
    store[f"{base}/rulesets"] = denied
    store[f"{base}/rulesets/42"] = denied
elif scenario == "ruleset_detail_denied":
    store[f"{base}/rulesets/42"] = (403, {"message": "Resource not accessible by integration"})

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        path = self.path.split("?")[0]
        if path in store:
            status, body = store[path]
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        else:
            data = b'{"message":"Not Found"}'
            self.send_response(404)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    def log_message(self, *args):
        pass

http.server.HTTPServer(("127.0.0.1", port), Handler).serve_forever()
PY

passed=0
failed=0

run_script() { # scenario listmode mode signed_flag extra_args...
  local scenario="$1" listmode="$2" mode="$3" signed_flag="$4"
  shift 4
  local port="$1"; shift
  : > "$work/out"
  status=0
  env -u GH_TOKEN \
    GH_API_URL="http://127.0.0.1:$port" \
    bash "$root/tools/verify-repository-controls.sh" \
      --repo avjotkhinda/stohnmobilewallet --branch main \
      ${mode:+$mode} "$@" \
      ${signed_flag:+--signed "$signed_flag"} \
      > "$work/out" 2>&1 || status=$?
  # mode handling: pass --record when mode==record
  :
}

# Simpler explicit runner:
run_audit() { # scenario listmode port
  local scenario="$1" listmode="$2" port="$3"
  : > "$work/out"
  status=0
  env -u GH_TOKEN GH_API_URL="http://127.0.0.1:$port" \
    bash "$root/tools/verify-repository-controls.sh" \
      --repo avjotkhinda/stohnmobilewallet --branch main \
      > "$work/out" 2>&1 || status=$?
}

run_record() { # scenario listmode port signed_flag
  local scenario="$1" listmode="$2" port="$3" signed_flag="$4"
  : > "$work/out"
  status=0
  env -u GH_TOKEN GH_API_URL="http://127.0.0.1:$port" \
    bash "$root/tools/verify-repository-controls.sh" \
      --repo avjotkhinda/stohnmobilewallet --branch main --record --signed "$signed_flag" \
      > "$work/out" 2>&1 || status=$?
}

check() {
  local desc="$1"; shift
  if "$@"; then
    echo "  ok: $desc"; passed=$((passed+1))
  else
    echo "  FAIL: $desc" >&2; failed=$((failed+1))
    echo "    --- output ---" >&2
    sed 's/^/    /' "$work/out" | tail -n 20 >&2
  fi
}

start_server() { # scenario listmode port
  local scenario="$1" listmode="$2" port="$3"
  python3 "$work/stub.py" "$port" "$scenario" "$listmode" >"$work/srv.log" 2>&1 &
  echo $! > "$work/srv.pid"
  for _ in $(seq 1 50); do
    curl -s "http://127.0.0.1:$port/repos/avjotkhinda/stohnmobilewallet/rulesets" >/dev/null 2>&1 && return 0
    sleep 0.1
  done
  echo "stub did not start" >&2
  return 1
}

stop_server() {
  if [[ -f "$work/srv.pid" ]]; then
    kill "$(cat "$work/srv.pid")" 2>/dev/null || true
    wait "$(cat "$work/srv.pid")" 2>/dev/null || true
    rm -f "$work/srv.pid"
  fi
}

# Case 1: ruleset requires signed commits, no bypass -> audit passes (F-11 holds).
echo "case: ruleset requires signed commits (audit)"
start_server signed withcond 8791
run_audit signed withcond 8791
check "audit exits 0" test "$status" = 0
check "audit reports PASS" grep -qF "REPOSITORY CONTROLS: PASS" "$work/out"
stop_server

# Case 2: ruleset does not require signed commits, no bypass -> audit fails (F-11 MISS).
echo "case: ruleset does not require signed commits (audit)"
start_server unsigned withcond 8792
run_audit unsigned withcond 8792
check "audit exits 1" test "$status" = 1
check "audit reports F-11 MISS" grep -qF "every commit on main must carry a signature" "$work/out"
stop_server

# Case 3: record mode, signed ruleset with a release-workflow bypass -> key gating.
echo "case: record mode, signed ruleset with bypass"
start_server signed_bypass withcond 8793
run_record signed_bypass withcond 8793 false
check "record without a key exits 1" test "$status" = 1
check "record names the missing key" grep -qF "requires signed commits and this job has no signing key" "$work/out"
run_record signed_bypass withcond 8793 true
check "record with a key exits 0" test "$status" = 0
check "record reports PASS" grep -qF "RELEASE RECORD PR: PASS" "$work/out"
stop_server

# Case 4: record mode, unsigned ruleset with bypass -> the record passes without a key.
echo "case: record mode, unsigned ruleset with bypass"
start_server unsigned_bypass withcond 8794
run_record unsigned_bypass withcond 8794 false
check "record exits 0" test "$status" = 0
check "record reports PASS" grep -qF "RELEASE RECORD PR: PASS" "$work/out"
stop_server

# Case 6: record mode, signed ruleset and NO bypass -> the pull request requirement is what the
# release job works with, so a signed record passes where a direct push would have been refused.
echo "case: record mode, signed ruleset without bypass"
start_server signed withcond 8796
run_record signed withcond 8796 true
check "record with a key exits 0 without a bypass" test "$status" = 0
check "record reports PASS" grep -qF "RELEASE RECORD PR: PASS" "$work/out"
run_record signed withcond 8796 false
check "record without a key still exits 1" test "$status" = 1
stop_server

# Case 5: list endpoint omits `conditions` -> ruleset must still be found (regression for the fix).
echo "case: ruleset list omits conditions (nocond)"
start_server signed nocond 8795
run_audit signed nocond 8795
check "audit exits 0" test "$status" = 0
check "audit reports PASS" grep -qF "REPOSITORY CONTROLS: PASS" "$work/out"
stop_server

# Case 7: the rulesets endpoint refuses the job token -> audit fails as could-not-check and the
# release pre-check warns instead of reporting PASS.
echo "case: rulesets endpoint unreadable"
start_server rulesets_denied withcond 8797
run_audit rulesets_denied withcond 8797
check "audit exits 1" test "$status" = 1
check "audit reports COULD NOT CHECK" grep -qF "REPOSITORY CONTROLS: COULD NOT CHECK" "$work/out"
check "audit does not report PASS" eval '! grep -qF "REPOSITORY CONTROLS: PASS" "$work/out"'
run_record rulesets_denied withcond 8797 true
check "record warns but exits 0" test "$status" = 0
check "record reports COULD NOT CHECK" grep -qF "RELEASE RECORD PR: COULD NOT CHECK" "$work/out"
check "record does not report PASS" eval '! grep -qF "RELEASE RECORD PR: PASS" "$work/out"'
stop_server

# Case 8: the ruleset list answers but one ruleset cannot be read in full -> same outcome.
echo "case: ruleset details unreadable"
start_server ruleset_detail_denied withcond 8798
run_audit ruleset_detail_denied withcond 8798
check "audit exits 1" test "$status" = 1
check "audit reports COULD NOT CHECK" grep -qF "REPOSITORY CONTROLS: COULD NOT CHECK" "$work/out"
run_record ruleset_detail_denied withcond 8798 true
check "record warns but exits 0" test "$status" = 0
check "record reports COULD NOT CHECK" grep -qF "RELEASE RECORD PR: COULD NOT CHECK" "$work/out"
check "record does not report PASS" eval '! grep -qF "RELEASE RECORD PR: PASS" "$work/out"'
stop_server

if (( failed )); then
  echo "REPOSITORY CONTROLS STUB: FAIL: $failed of $((passed + failed)) check(s) failed" >&2
  exit 1
fi
echo "REPOSITORY CONTROLS STUB: PASS: $passed checks across 8 cases"
