#!/usr/bin/env bash
set -euo pipefail
#
# Exercises what scripts/watch-pin-schedule.sh does when GitHub does not answer for a schedule.
#
#   tools/verify-schedule-watch-errors.sh
#
# A failed `gh api` call is not a finding about the schedule, and the watchdog used to report it as
# two. The error body gh writes to stdout reached the age check, where fromisoformat raised and the
# run died with a traceback; and a non-zero exit from scripts/verify-pin-schedule.sh was read as
# "disabled", which opened an outage issue for what was really a 404 or an expired token. Both are
# covered here, together with the real outage that must still open its issue: a fix that simply
# stopped reporting problems would pass the first cases and fail the last one.
#
# gh is a stub on PATH, so nothing here needs a token or a network. The alert channel is unset,
# which takes the notifier's lenient path - a warning, no request - so no message can leave the
# machine either. Each case asserts the exit status, the words the run printed, and whether an
# issue was created.

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"

# The stand-in: it logs every call, then plays one behaviour per STUB_GH_MODE. The runs endpoint is
# handled first, because two of the modes exist to make that one call fail while the wiring checks
# around it still answer normally.
cat > "$work/bin/gh" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_GH_LOG"

if [[ "$*" == *"/runs?event=schedule"* ]]; then
  case "${STUB_GH_MODE:?}" in
    fail-runs)
      printf '%s\n' '{"message":"Server Error"}'
      echo "gh: Server Error (HTTP 502)" >&2
      exit 1
      ;;
    forbidden-runs)
      # A 401/403 is the shape an expired token or a missing `actions: read` produces: the same
      # error body on stdout, so the age check must treat it exactly like any other failure.
      printf '%s\n' '{"message":"Resource not accessible by integration","documentation_url":"https://docs.github.com/rest"}'
      echo "gh: Resource not accessible by integration (HTTP 403)" >&2
      exit 1
      ;;
    error-body-runs)
      # gh exited 0 and handed the caller an error body: the exact shape that used to reach the
      # age check and raise there.
      printf '%s\n' '{"message":"Not Found","status":"404"}'
      exit 0
      ;;
  esac
  printf '%s\n' "${STUB_GH_LAST_RUN:-}"
  exit 0
fi

if [[ "${STUB_GH_MODE:?}" == "fail-all" ]]; then
  # An API error as gh reports it: the response body on stdout, its own message on stderr, and a
  # non-zero exit.
  printf '%s\n' '{"message":"Not Found","documentation_url":"https://docs.github.com/rest"}'
  echo "gh: Not Found (HTTP 404)" >&2
  exit 1
fi

case "$*" in
  *" .default_branch") printf '%s\n' main ;;
  *" .state")
    # A 200 answer whose body is an API error, not a state. That is not a disabled workflow and
    # must not be reported as one.
    if [[ "${STUB_GH_MODE:-}" == state-body ]]; then
      printf '%s\n' '{"message":"Bad credentials"}'
    else
      printf '%s\n' "${STUB_GH_STATE:-active}"
    fi
    ;;
  *" .created_at"*) printf '%s\n' "${STUB_GH_CREATED:-2026-01-05T06:23:00.000Z}" ;;
  # The notifier's near-miss probe, reached because no channel is configured.
  *"/actions/secrets"*) printf '%s\n' "" ;;
  "issue list"*) printf '%s\n' "" ;;
  "issue create"*)
    printf '%s\n' "https://github.com/stub/repo/issues/7"
    # The issue's wording is part of what is being checked, so the body is kept when asked for.
    if [[ -n "${STUB_GH_BODY:-}" ]]; then
      previous=""
      for arg in "$@"; do
        [[ "$previous" == "--body-file" ]] && cp -- "$arg" "$STUB_GH_BODY"
        previous="$arg"
      done
    fi
    ;;
  *)
    echo "stub gh: unhandled call: $*" >&2
    exit 1
    ;;
esac
STUB
chmod +x "$work/bin/gh"

recent="$(date -u +%Y-%m-%dT%H:%M:%S.000Z)"
passed=0
failed=0

# A workflow that lost only its cron. Everything GitHub reports is healthy, so the reason has to
# come from the wiring check: this is the case that used to be reported as a disabled workflow and
# pointed the reader at re-enabling something that was never disabled.
grep -v 'cron:' "$root/.github/workflows/pin-liveness.yml" > "$work/no-cron.yml"

# Runs one script against the stub. The status lands in $status and the output in $work/out, so a
# check can assert on either without a pipeline hiding the exit status.
run() { # <script under scripts/> <mode> [state] [workflow file] [last scheduled run] [max age days]
  local script="$1" mode="$2" state="${3:-active}"
  local workflow="${4:-$root/.github/workflows/pin-liveness.yml}"
  local last="${5:-$recent}"
  local max_age="${6:-9}"
  : > "$work/calls"
  : > "$work/body"
  status=0
  env -u PIN_ALERT_WEBHOOK_URL -u PIN_ALERT_WEBHOOK_URL_FALLBACK \
    -u PIN_ALERT_WEBHOOK_URL_VAR -u PIN_ALERT_WEBHOOK_URL_FALLBACK_VAR \
    PATH="$work/bin:$PATH" \
    PIN_SCHEDULE_WORKFLOW="$workflow" PIN_SCHEDULE_MAX_AGE_DAYS="$max_age" \
    GH_TOKEN=stub-token GH_REPO=stub/repo \
    STUB_GH_MODE="$mode" STUB_GH_LOG="$work/calls" STUB_GH_STATE="$state" \
    STUB_GH_BODY="$work/body" STUB_GH_LAST_RUN="$last" \
    bash "$root/scripts/$script" > "$work/out" 2>&1 || status=$?
}

check() { # <description> <command...>
  local description="$1"
  shift
  if "$@"; then
    echo "  ok: $description"
    passed=$((passed + 1))
  else
    echo "  FAIL: $description" >&2
    failed=$((failed + 1))
    dump
  fi
}

check_not() { # <description> <command...> - the command has to find nothing
  local description="$1"
  shift
  if "$@"; then
    echo "  FAIL: $description" >&2
    failed=$((failed + 1))
    dump
  else
    echo "  ok: $description"
    passed=$((passed + 1))
  fi
}

dump() {
  echo "    --- output ---" >&2
  sed 's/^/    /' "$work/out" | tail -n 25 >&2
  echo "    --- gh calls ---" >&2
  sed 's/^/    /' "$work/calls" >&2
}

echo "case: the wiring check's API call fails (404, expired token)"
run watch-pin-schedule.sh fail-all
check "exits 2, so the step is still not green" test "$status" = 2
check "reports the wiring as unchecked" grep -qF 'could not check the schedule wiring' "$work/out"
check "carries the wiring check's own verdict" grep -qF 'PIN SCHEDULE: COULD NOT CHECK' "$work/out"
check_not "does not claim the schedule is disabled" grep -qF 'is not running: disabled' "$work/out"
check_not "no traceback" grep -qE 'Traceback|ValueError' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"

echo "case: the runs lookup fails with a non-zero exit"
run watch-pin-schedule.sh fail-runs
check "exits 2" test "$status" = 2
check "wiring still passed" grep -qF 'schedule wiring is intact' "$work/out"
check "names the age check as unchecked" grep -qF 'could not check the age of the last scheduled run' "$work/out"
check_not "no traceback" grep -qE 'Traceback|ValueError' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"
check_not "does not call it a stopped schedule" grep -qF 'is not running:' "$work/out"

echo "case: the runs lookup is refused for permissions (401/403)"
run watch-pin-schedule.sh forbidden-runs
check "exits 2, so the step is still not green" test "$status" = 2
check "wiring still passed" grep -qF 'schedule wiring is intact' "$work/out"
check "names the age check as unchecked" grep -qF 'could not check the age of the last scheduled run' "$work/out"
check_not "no traceback from the error body" grep -qE 'Traceback|ValueError|JSONDecodeError' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"
check_not "does not call it a stopped schedule" grep -qF 'is not running:' "$work/out"

echo "case: the runs lookup answers with an error body instead of a timestamp"
run watch-pin-schedule.sh error-body-runs
check "exits 2" test "$status" = 2
check "names the unreadable answer" grep -qF 'which is not a timestamp' "$work/out"
check "names the age check as unchecked" grep -qF 'could not check the age of the last scheduled run' "$work/out"
check_not "no traceback" grep -qE 'Traceback|ValueError' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"

echo "case: the schedule really is disabled"
run watch-pin-schedule.sh disabled disabled_manually
check "still exits 1" test "$status" = 1
check "names a manually disabled workflow" grep -qF 'is not running: disabled manually.' "$work/body"
check_not "does not blame inactivity for a manual disable" grep -qF 'for inactivity' "$work/body"
check "offers re-enabling it" grep -qF 're-enable the workflow from the Actions tab.' "$work/body"
check "opens the pin-schedule issue" grep -qF -- 'issue create --title [pin-schedule] The weekly pin check has stopped running' "$work/calls"

echo "case: GitHub disabled the workflow for inactivity"
run watch-pin-schedule.sh healthy disabled_inactivity
check "exits 1" test "$status" = 1
check "names inactivity as the cause" grep -qF 'is not running: disabled after 60 days without repository activity.' "$work/body"
check "offers restoring the schedule" grep -qF 'restore a schedule that GitHub disabled for inactivity' "$work/body"

echo "case: the workflow is enabled but its last scheduled run is too old"
run watch-pin-schedule.sh healthy active "$root/.github/workflows/pin-liveness.yml" "2026-09-01T06:00:00.000Z"
check "exits 1" test "$status" = 1
check "calls it stale" grep -qF 'is not running: stale.' "$work/body"
check_not "does not claim a disabled schedule" grep -qF 'disabled' "$work/body"
check "says it is enabled and has not fired" grep -qF 'the workflow is enabled but has not run on schedule' "$work/body"
check_not "does not fall back to could not check" grep -qF 'could not check' "$work/out"

echo "case: the workflow lost its cron trigger"
run watch-pin-schedule.sh healthy active "$work/no-cron.yml"
check "exits 1" test "$status" = 1
check "names the missing trigger" grep -qF 'is not running: the schedule trigger is missing.' "$work/body"
check_not "does not call it a disabled workflow" grep -qF 'is not running: disabled' "$work/body"
check "carries the machine-readable reason" grep -qF 'PIN SCHEDULE: REASON: no-cron' "$work/out"
check "offers the cron repair, not re-enabling" grep -qF 'restore the `on: schedule:` cron entry' "$work/body"
check "opens the pin-schedule issue" grep -qF -- 'issue create --title [pin-schedule]' "$work/calls"

echo "case: the workflow file is missing"
run watch-pin-schedule.sh healthy active "$work/missing.yml"
check "exits 1" test "$status" = 1
check "names the missing file" grep -qF 'is not running: the workflow file is missing.' "$work/body"
check "offers restoring the file, not re-enabling" grep -qF 'restore the workflow file on the default branch' "$work/body"
check_not "does not call it disabled" grep -qF 'is not running: disabled' "$work/body"

echo "case: GitHub reports a state the check does not know"
run watch-pin-schedule.sh healthy queued
check "exits 1" test "$status" = 1
check "names the unexpected state" grep -qF 'is not running: in an unexpected state.' "$work/body"
check_not "does not call it disabled" grep -qF 'is not running: disabled' "$work/body"

echo "case: the schedule is enabled and has fired"
run watch-pin-schedule.sh healthy
check "exits 0" test "$status" = 0
check "reports nothing to do" grep -qF 'nothing to report' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"

echo "case: verify-pin-schedule.sh on its own"
run verify-pin-schedule.sh fail-all
check "exits 2 for an API failure" test "$status" = 2
check "says COULD NOT CHECK" grep -qF 'PIN SCHEDULE: COULD NOT CHECK' "$work/out"
check_not "does not call the schedule a FAIL" grep -qF 'PIN SCHEDULE: FAIL' "$work/out"

run verify-pin-schedule.sh disabled disabled_manually
check "still exits 1 for a disabled schedule" test "$status" = 1
check "still says FAIL" grep -qF 'PIN SCHEDULE: FAIL: this workflow is disabled manually' "$work/out"
check "names the reason for the caller" grep -qF 'PIN SCHEDULE: REASON: disabled-manually' "$work/out"

echo "case: the age limit is not a number"
run watch-pin-schedule.sh healthy active "" "" 9days
check "exits 2, so the step is red" test "$status" = 2
check "names the variable and the value" grep -qF "PIN_SCHEDULE_MAX_AGE_DAYS must be a whole number of days, not '9days'" "$work/out"
check_not "no traceback" grep -qE 'Traceback|ValueError' "$work/out"
check_not "opens no issue" grep -qF -- 'issue create' "$work/calls"

echo "case: the state read answers with an error body"
run watch-pin-schedule.sh state-body
check "exits 1" test "$status" = 1
check "names an unexpected state" grep -qF 'is not running: in an unexpected state.' "$work/body"
check_not "does not claim a disabled schedule" grep -qF 'not running: disabled' "$work/body"

if (( failed )); then
  echo "SCHEDULE WATCH ERRORS: FAIL: $failed of $((passed + failed)) check(s) failed" >&2
  exit 1
fi
echo "SCHEDULE WATCH ERRORS: PASS: $passed checks across 14 cases"
