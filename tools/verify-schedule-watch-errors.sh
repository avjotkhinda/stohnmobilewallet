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
# The same rule covers the issue lookups. Both scripts list the open issues before deciding whether
# an outage is already tracked, and that list is a second API call with its own scope: a token that
# can read the workflow state can still be refused by the issues API. Left to `set -e`, the refusal
# ended those scripts with exit 1 - the code that means "there is a finding" - after a run that had
# just proved the schedule was fine, and silently, with no line saying what went wrong. They now
# answer "could not check" (2) and refuse to read an API error body as an issue number, so neither
# touches an issue it could not find.
#
# The writes get the same treatment. An issue that `gh issue create` did not open - a refusal, or an
# error body that arrived with a zero exit - is not an issue URL, so no issue number is handed on and
# the channel gets no broken link. A failed comment or close is not a verdict on the schedule either:
# on the recovery path it used to end the run with exit 1, the code for "the schedule stopped", right
# after the run had proved the schedule fires.
#
# The same distinction has to hold one step earlier, in the workflow: a manual dry run of
# pin-liveness reads the exit status of scripts/verify-pin-schedule.sh, whose 2 means "GitHub could
# not be asked" rather than "the schedule is broken". That wording lives in YAML, so the step's run
# block is lifted out of the workflow, its inputs are substituted, and it is executed here against a
# stub script that answers 0, 1 or 2. Grepping the YAML would assert that the text exists, not that
# the right status produces it.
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
  "issue list"*)
    case "${STUB_GH_MODE:-}" in
      fail-issue-list)
        # The shape a missing `issues: read` or an expired token produces, and the one that used to
        # abort both scripts with exit 1: the API body on stdout, gh's message on stderr, non-zero.
        printf '%s\n' '{"message":"Resource not accessible by integration","documentation_url":"https://docs.github.com/rest"}'
        echo "gh: Resource not accessible by integration (HTTP 403)" >&2
        exit 1
        ;;
      body-issue-list)
        # A zero exit that hands back an error body instead of a number: not an issue to act on.
        printf '%s\n' '{"message":"Not Found","status":"404"}'
        exit 0
        ;;
    esac
    printf '%s\n' "${STUB_GH_OPEN_ISSUE:-}"
    ;;
  "issue create"*)
    case "${STUB_GH_MODE:-}" in
      fail-issue-create)
        # The shape a missing `issues: write` or an expired token produces: the body on stdout,
        # gh's message on stderr, non-zero exit, and no issue opened.
        printf '%s\n' '{"message":"Resource not accessible by integration","documentation_url":"https://docs.github.com/rest"}'
        echo "gh: Resource not accessible by integration (HTTP 403)" >&2
        exit 1
        ;;
      body-issue-create)
        # A zero exit that hands back an error body instead of an issue URL: not an issue to link.
        printf '%s\n' '{"message":"Not Found","status":"404"}'
        exit 0
        ;;
    esac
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
  "issue comment"*)
    # Each write fails on its own mode: a mode that failed both would never reach the next call,
    # so the close case would be untested.
    if [[ "${STUB_GH_MODE:-}" == "fail-issue-comment" ]]; then
      printf '%s\n' '{"message":"Resource not accessible by integration","documentation_url":"https://docs.github.com/rest"}'
      echo "gh: Resource not accessible by integration (HTTP 403)" >&2
      exit 1
    fi
    ;;
  "issue close"*)
    if [[ "${STUB_GH_MODE:-}" == "fail-issue-close" ]]; then
      printf '%s\n' '{"message":"Not Found","documentation_url":"https://docs.github.com/rest"}'
      echo "gh: Not Found (HTTP 404)" >&2
      exit 1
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
  local open_issue="${7:-}"
  : > "$work/calls"
  : > "$work/body"
  status=0
  env -u PIN_ALERT_WEBHOOK_URL -u PIN_ALERT_WEBHOOK_URL_FALLBACK \
    -u PIN_ALERT_WEBHOOK_URL_VAR -u PIN_ALERT_WEBHOOK_URL_FALLBACK_VAR \
    PATH="$work/bin:$PATH" \
    PIN_SCHEDULE_WORKFLOW="$workflow" PIN_SCHEDULE_MAX_AGE_DAYS="$max_age" \
    GH_TOKEN=stub-token GH_REPO=stub/repo \
    STUB_GH_MODE="$mode" STUB_GH_LOG="$work/calls" STUB_GH_STATE="$state" \
    STUB_GH_BODY="$work/body" STUB_GH_LAST_RUN="$last" STUB_GH_OPEN_ISSUE="$open_issue" \
    bash "$root/scripts/$script" > "$work/out" 2>&1 || status=$?
}

# The report step takes the check's outcome and a log instead of the watch environment, so it gets its
# own runner. What it shares is the stub, the issue lookups and the status/output convention.
run_report() { # <failure|success> <mode> [open issue]
  : > "$work/calls"
  : > "$work/body"
  printf 'the check log line\n' > "$work/check.log"
  status=0
  env -u PIN_ALERT_WEBHOOK_URL -u PIN_ALERT_WEBHOOK_URL_FALLBACK \
    PATH="$work/bin:$PATH" \
    GH_TOKEN=stub-token GH_REPO=stub/repo \
    STUB_GH_MODE="$2" STUB_GH_LOG="$work/calls" STUB_GH_BODY="$work/body" \
    STUB_GH_OPEN_ISSUE="${3:-}" \
    bash "$root/scripts/report-pin-liveness.sh" "$1" "$work/check.log" https://github.com/stub/repo/actions/runs/1 \
    > "$work/out" 2>&1 || status=$?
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

# The dry-run step's run block, extracted so it can be executed: the substitute below replaces the
# workflow expression and the script invocation, and the extraction fails loudly if a new expression
# appears that this harness does not know how to fill in.
python3 - "$root/.github/workflows/pin-liveness.yml" "$work/dry-run-step.sh" <<'PY'
import sys

source, target = sys.argv[1], sys.argv[2]
lines = open(source, encoding='utf-8').read().splitlines()
start = next(i for i, line in enumerate(lines)
             if line.strip() == '- name: Check the pins, or only the schedule in a dry run')
run_at = next(i for i in range(start, len(lines)) if lines[i].strip() == 'run: |')
indent = len(lines[run_at]) - len(lines[run_at].lstrip())
bodies = []
for line in lines[run_at + 1:]:
    if line.strip() and (len(line) - len(line.lstrip())) <= indent:
        break
    bodies.append(line)
while bodies and not bodies[-1].strip():
    bodies.pop()
pad = min(len(line) - len(line.lstrip()) for line in bodies if line.strip())
script = '\n'.join(line[pad:] if line.strip() else '' for line in bodies) + '\n'
script = script.replace('${{ inputs.dry_run }}', 'true')
if '${{' in script:
    raise SystemExit('unsubstituted workflow expression in the dry-run step')
script = script.replace('scripts/verify-pin-schedule.sh', '${STUB_PIN_SCHEDULE:?}')
open(target, 'w', encoding='utf-8').write(script)
PY

# Answers the way scripts/verify-pin-schedule.sh does: 0 wired up, 1 broken, 2 could not be asked.
cat > "$work/verify-pin-schedule-stub.sh" <<'STUB'
#!/usr/bin/env bash
case "${STUB_PIN_SCHEDULE_EXIT:?}" in
  0) echo "PIN SCHEDULE: PASS: the weekly schedule is wired up" ;;
  1) echo "PIN SCHEDULE: REASON: disabled-manually" >&2
     echo "PIN SCHEDULE: FAIL: this workflow is disabled manually" >&2 ;;
  2) echo "PIN SCHEDULE: COULD NOT CHECK: gh api repos/stub/repo failed" >&2 ;;
  *) echo "stub verify-pin-schedule: unexpected status" >&2 ;;
esac
exit "${STUB_PIN_SCHEDULE_EXIT}"
STUB
chmod +x "$work/verify-pin-schedule-stub.sh"

# Runs the workflow's dry-run step with that stub. $status is the step's own status (the job is
# failed by a later step), and $work/step-outputs holds what it wrote to GITHUB_OUTPUT.
dry_run() { # <exit status the stub should answer with>
  : > "$work/out"
  : > "$work/step-outputs"
  status=0
  ( cd "$work" && env STUB_PIN_SCHEDULE="$work/verify-pin-schedule-stub.sh" \
      STUB_PIN_SCHEDULE_EXIT="$1" GITHUB_OUTPUT="$work/step-outputs" \
      bash "$work/dry-run-step.sh" > "$work/out" 2>&1 ) || status=$?
}

echo "case: the dry run of a wired-up schedule"
dry_run 0
check "the step passes" test "$status" = 0
check "records success" grep -qxF 'outcome=success' "$work/step-outputs"
check_not "makes no claim about the schedule" grep -qF 'cannot fire' "$work/out"
check_not "does not call it unchecked" grep -qF 'could not be checked' "$work/out"

echo "case: the dry run of a broken schedule"
dry_run 1
check "the step itself still succeeds, so the report step can run" test "$status" = 0
check "records failure, so the job ends red" grep -qxF 'outcome=failure' "$work/step-outputs"
check "names the broken schedule" grep -qF '::error title=The weekly schedule cannot fire::' "$work/out"
check_not "does not call it unchecked" grep -qF 'could not be checked' "$work/out"

echo "case: the dry run when GitHub cannot be asked (verify-pin-schedule exits 2)"
dry_run 2
check "the step itself still succeeds, so the report step can run" test "$status" = 0
check "records failure, so the job ends red" grep -qxF 'outcome=failure' "$work/step-outputs"
check "names it as unchecked" grep -qF '::error title=The weekly schedule could not be checked::' "$work/out"
check "says GitHub did not answer" grep -qF 'GitHub did not answer' "$work/out"
check_not "does not claim the schedule cannot fire" grep -qF 'cannot fire' "$work/out"

echo "case: the watchdog's open-issue lookup is refused (403, expired token)"
run watch-pin-schedule.sh fail-issue-list
check "exits 2, not 1, so an unreadable list is not a stopped schedule" test "$status" = 2
check "names the issue lookup as unchecked" grep -qF 'could not check whether an outage issue is already open' "$work/out"
check "names the status GitHub answered" grep -qF 'HTTP 403' "$work/out"
check_not "does not call it a stopped schedule" grep -qF 'is not running:' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"
check_not "no traceback" grep -qE 'Traceback|JSONDecodeError' "$work/out"

echo "case: the watchdog's open-issue lookup answers with an error body and a zero exit"
run watch-pin-schedule.sh body-issue-list
check "exits 2" test "$status" = 2
check "refuses to read the body as an issue number" grep -qF 'which is not an issue number' "$work/out"
check_not "does not treat it as an already-tracked outage" grep -qF 'already tracked in issue #' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"

echo "case: the report step's open-issue lookup is refused"
run_report failure fail-issue-list
check "exits 2, not 1, so the report claims nothing" test "$status" = 2
check "names the lookup as unread" grep -qF 'could not read the open [pin-liveness] issues' "$work/out"
check "names the status GitHub answered" grep -qF 'HTTP 403' "$work/out"
check_not "does not report a clean pass" grep -qF 'nothing to do' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"
check_not "comments on no issue" grep -q 'issue comment' "$work/calls"

echo "case: the report step's open-issue lookup answers with an error body and a zero exit"
run_report success body-issue-list
check "exits 2" test "$status" = 2
check "refuses to read the body as an issue number" grep -qF 'which is not an issue number' "$work/out"
check_not "does not report a clean pass" grep -qF 'nothing to do' "$work/out"
check_not "comments on no issue" grep -q 'issue comment' "$work/calls"

echo "case: the report step with a readable issue list"
run_report success healthy
check "exits 0" test "$status" = 0
check "says there is nothing to do" grep -qF 'nothing to do' "$work/out"
check_not "opens no issue" grep -q 'issue create' "$work/calls"

echo "case: the outage issue cannot be opened (403, expired token)"
run watch-pin-schedule.sh fail-issue-create disabled_manually
check "still exits 1, because the outage is still the finding" test "$status" = 1
check "names the status GitHub answered" grep -qF 'HTTP 403' "$work/out"
check "says the issue could not be opened" grep -qF 'could not be opened' "$work/out"
check_not "does not claim it opened an issue" grep -qF 'WATCH: opened' "$work/out"

echo "case: opening the issue answers with an error body and a zero exit"
run watch-pin-schedule.sh body-issue-create disabled_manually
check "still exits 1" test "$status" = 1
check "refuses to read the body as an issue URL" grep -qF 'which is not an issue URL' "$work/out"
check_not "does not claim it opened an issue" grep -qF 'WATCH: opened' "$work/out"

echo "case: the schedule fires again but the issue cannot be commented on"
run watch-pin-schedule.sh fail-issue-comment "" "" "" 9 12
check "exits 2, not 1: the schedule just proved it fires" test "$status" = 2
check "names the status GitHub answered" grep -qF 'HTTP 403' "$work/out"
check "says the issue could not be commented on" grep -qF 'could not be commented on' "$work/out"
check_not "does not claim it closed the issue" grep -qF 'WATCH: closed issue' "$work/out"

echo "case: the schedule fires again but the issue cannot be closed"
run watch-pin-schedule.sh fail-issue-close "" "" "" 9 12
check "exits 2, not 1" test "$status" = 2
check "names the status GitHub answered" grep -qF 'HTTP 404' "$work/out"
check "says the issue could not be closed" grep -qF 'could not be closed' "$work/out"
check_not "does not claim it closed the issue" grep -qF 'WATCH: closed issue' "$work/out"

echo "case: the report step cannot open the tracking issue"
run_report failure fail-issue-create
check "exits 2: the failure is in the reporting, not the check" test "$status" = 2
check "names the status GitHub answered" grep -qF 'HTTP 403' "$work/out"
check "says the issue could not be opened" grep -qF 'could not be opened' "$work/out"
check_not "does not claim it opened an issue" grep -qF 'opened an issue' "$work/out"

echo "case: the report step's issue create answers with an error body and a zero exit"
run_report failure body-issue-create
check "exits 2, not 1" test "$status" = 2
check "refuses to read the body as an issue URL" grep -qF 'which is not an issue URL' "$work/out"
check_not "does not claim it opened an issue" grep -qF 'opened an issue' "$work/out"

echo "case: the open incident cannot be updated on a failing check"
run_report failure fail-issue-comment 12
check "exits 2, not 1" test "$status" = 2
check "says the issue could not be updated" grep -qF 'could not be updated' "$work/out"
check_not "does not claim it updated the issue" grep -qF 'updated issue #' "$work/out"

echo "case: the check passes but the issue cannot be closed"
run_report success fail-issue-close 12
check "exits 2, not 1: the check just passed" test "$status" = 2
check "names the status GitHub answered" grep -qF 'HTTP 404' "$work/out"
check "says the issue could not be closed" grep -qF 'could not be closed' "$work/out"
check_not "does not report a closed issue" grep -qF 'closed issue #' "$work/out"
check_not "does not report a clean pass" grep -qF 'nothing to do' "$work/out"

# --- what the channel reads -------------------------------------------------
#
# The message quotes the reason, so the reason has to come from the check rather than from a sentence
# written into the notifier. A deleted cron, a workflow disabled by hand and a schedule that is enabled
# but stale are not "disabled for inactivity", which is what the channel used to be told for all of
# them - and re-enabling something that was never disabled does not fix any of them. The payload is
# the thing under test, so each case runs the watchdog against a loopback webhook and reads the text
# out of the POST the notifier makes.

payload_text() { # <payload file>
  python3 - "$1" <<'PY'
import json
import sys

print(json.load(open(sys.argv[1], encoding="utf-8"))["text"])
PY
}

# One request, then the server exits: each route is tried once per message.
start_capture() { # <payload file> <port file>
  python3 - "$1" "$2" <<'PY' &
import http.server
import sys

payload, port_file = sys.argv[1], sys.argv[2]


class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        with open(payload, "wb") as handle:
            handle.write(self.rfile.read(length))
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args):
        pass


server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
with open(port_file, "w", encoding="utf-8") as handle:
    handle.write(str(server.server_address[1]))
server.handle_request()
PY
  capture_pid=$!
  for _ in $(seq 1 100); do
    [[ -s "$2" ]] && return 0
    sleep 0.1
  done
  echo "the capture webhook did not start" >&2
  return 1
}

# The watchdog for one outage, with the notifier pointed at the capture server. Its status is 1 (the
# outage is the finding), and $work/message holds what the channel would have read.
notify_case() { # <mode> [state] <workflow file> [last scheduled run] [max age days]
  : > "$work/calls"
  : > "$work/body"
  : > "$work/payload.json"
  : > "$work/message"
  rm -f "$work/port"
  start_capture "$work/payload.json" "$work/port"
  status=0
  env -u PIN_ALERT_WEBHOOK_URL_FALLBACK -u PIN_ALERT_WEBHOOK_URL_VAR -u PIN_ALERT_WEBHOOK_URL_FALLBACK_VAR \
    PATH="$work/bin:$PATH" \
    PIN_SCHEDULE_WORKFLOW="$3" PIN_SCHEDULE_MAX_AGE_DAYS="${5:-9}" \
    PIN_ALERT_WEBHOOK_URL="http://127.0.0.1:$(cat "$work/port")/hook" \
    GH_TOKEN=stub-token GH_REPO=stub/repo \
    STUB_GH_MODE="$1" STUB_GH_STATE="${2:-active}" STUB_GH_LOG="$work/calls" \
    STUB_GH_BODY="$work/body" STUB_GH_LAST_RUN="${4:-$recent}" \
    bash "$root/scripts/watch-pin-schedule.sh" > "$work/out" 2>&1 || status=$?
  for _ in $(seq 1 100); do
    [[ -s "$work/payload.json" ]] && break
    sleep 0.1
  done
  sleep 0.2
  kill "$capture_pid" 2>/dev/null || true
  wait "$capture_pid" 2>/dev/null || true
  if [[ -s "$work/payload.json" ]]; then
    payload_text "$work/payload.json" > "$work/message"
  fi
}

echo "case: the channel is told the cron was deleted, not that inactivity disabled it"
notify_case healthy active "$work/no-cron.yml"
check "the outage is still reported" test "$status" = 1
check "the message names the missing trigger" grep -qF 'the schedule trigger is missing' "$work/message"
check "the message quotes the cron repair" grep -qF 'restore the `on: schedule:` cron entry' "$work/message"
check_not "does not blame inactivity" grep -qF 'for inactivity' "$work/message"

echo "case: the channel is told a stale schedule is still enabled"
notify_case healthy active "$root/.github/workflows/pin-liveness.yml" "2026-09-01T06:00:00.000Z"
check "the message quotes the gap the check measured" grep -qF 'no scheduled run for' "$work/message"
check "the message offers the enabled-but-not-firing repair" grep -qF 'has not run on schedule' "$work/message"
check_not "does not blame inactivity" grep -qF 'for inactivity' "$work/message"
check_not "does not send the reader to re-enable it" grep -qF 're-enable the workflow' "$work/message"

echo "case: the channel is told the workflow was disabled by hand"
notify_case disabled disabled_manually "$root/.github/workflows/pin-liveness.yml"
check "the message names the manual disable" grep -qF 'was disabled manually' "$work/message"
check "the message offers re-enabling it" grep -qF 'Repair: re-enable the workflow from the Actions tab.' "$work/message"
check_not "does not blame inactivity" grep -qF 'for inactivity' "$work/message"

echo "case: the channel is still told about inactivity when that is the cause"
notify_case healthy disabled_inactivity "$root/.github/workflows/pin-liveness.yml"
check "the message names inactivity" grep -qF 'GitHub disabled pin-liveness.yml after 60 days without repository activity' "$work/message"
check "the message offers the repair for it" grep -qF 'restore a schedule that GitHub disabled for inactivity' "$work/message"

if (( failed )); then
  echo "SCHEDULE WATCH ERRORS: FAIL: $failed of $((passed + failed)) check(s) failed" >&2
  exit 1
fi
echo "SCHEDULE WATCH ERRORS: PASS: $passed checks across $(grep -c '^echo "case: ' "${BASH_SOURCE[0]}") cases"
