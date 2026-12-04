#!/usr/bin/env bash
set -euo pipefail
# The weekly pin-liveness check has one failure mode that leaves no red run to look at: GitHub stops
# scheduling it. A schedule only runs from the default branch, and GitHub disables it after 60 days
# without repository activity, so "nothing ran on Monday" is silent - the repository looks quiet
# rather than broken, and the first symptom is a user meeting "Download failed: HTTP 404" months
# later. A workflow that never fires cannot report that it never fired, so this watches it from the
# outside, on its own daily schedule.
#
#   scripts/watch-pin-schedule.sh
#
# Needs GH_TOKEN and GH_REPO. PIN_SCHEDULE_MAX_AGE_DAYS (default 9) is how long a scheduled run may
# be missing before that counts as an outage: one week, plus room for a slow Monday. A stopped
# schedule is tracked in a single issue and announced to the channel once, so a long outage costs one
# message rather than one per day; the run itself still fails, so the repository shows it.
#
# A failed API call is not a stopped schedule: when `gh` cannot answer, the run reports "could not
# check" and exits 2 without opening an issue, because an issue that says the schedule is disabled
# would be repaired by nothing and would close by itself on the next run that could read GitHub.
# That covers the open-issue lookup too: it is a second call with its own scope, so a list it could
# not read is not "no incident is open".
#
# WATCH_DRY_RUN=1 runs every check and prints the verdict without touching GitHub, any issue, or the
# channel. WATCH_MAX_LINES (default 40) bounds how much of the check output goes into the issue.
#
#   WATCH_TARGET=watchdog scripts/watch-pin-schedule.sh
#
# The same watch, aimed at this script's own schedule. A daily watchdog whose cron was edited away or
# whose workflow was disabled guards nothing, and it would not notice: the run that would have reported
# it never starts. The weekly pin-liveness run therefore performs this check as well, which is what
# closes the loop - one of the two schedules noticing the other is stopped is enough, and the pair only
# goes quiet together through repository-wide inactivity, which no schedule inside the repository can
# report on. PIN_WATCHDOG_MAX_AGE_DAYS (default 3) allows two missed daily runs before that is an
# outage, so one slow morning is not an incident.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${WATCH_TARGET:-pin-liveness}"
RUN_URL="${RUN_URL:-}"

# Both targets use the same checks and the same issue lifecycle, so only what differs between them is
# named here: which workflow to watch, how long a gap is an outage, and the words the channel reads.
case "$TARGET" in
  pin-liveness)
    WORKFLOW_FILE="${PIN_SCHEDULE_WORKFLOW:-${PIN_LIVENESS_WORKFLOW:-$ROOT/.github/workflows/pin-liveness.yml}}"
    WORKFLOW_NAME="${PIN_LIVENESS_WORKFLOW_NAME:-pin-liveness.yml}"
    CRON_SUBJECT="weekly"
    TITLE_SUBJECT="weekly \`pin-liveness\` check"
    SHORT="the weekly check"
    TITLE="[pin-schedule] The weekly pin check has stopped running"
    ISSUE_PREFIX="[pin-schedule]"
    MAX_AGE_DAYS="${PIN_SCHEDULE_MAX_AGE_DAYS:-9}"
    MAX_AGE_VAR="PIN_SCHEDULE_MAX_AGE_DAYS"
    OUTCOME_PROBLEM="schedule"
    OUTCOME_OK="schedule-ok"
    EXPLAIN='The `pin-liveness` workflow is the only thing checking that the two pinned runtime URLs still serve their bytes. GitHub schedules it from the default branch and disables it after 60 days without repository activity, so a schedule that stops leaves nobody watching the pins.'
    MAINTAINED='This issue is maintained by `.github/workflows/schedule-watchdog.yml`: it is opened when the schedule stops and closed when it is running again.'
    REPAIR='To repair: re-enable the workflow from the Actions tab, or push any commit to restore a schedule that GitHub disabled for inactivity.'
    ;;
  watchdog)
    WORKFLOW_FILE="${PIN_SCHEDULE_WORKFLOW:-$ROOT/.github/workflows/schedule-watchdog.yml}"
    WORKFLOW_NAME="${PIN_WATCHDOG_WORKFLOW_NAME:-schedule-watchdog.yml}"
    CRON_SUBJECT="daily"
    TITLE_SUBJECT="daily \`schedule-watchdog\` check"
    SHORT="the watchdog"
    TITLE="[watchdog-schedule] The schedule watchdog has stopped running"
    ISSUE_PREFIX="[watchdog-schedule]"
    MAX_AGE_DAYS="${PIN_WATCHDOG_MAX_AGE_DAYS:-3}"
    MAX_AGE_VAR="PIN_WATCHDOG_MAX_AGE_DAYS"
    OUTCOME_PROBLEM="watchdog-schedule"
    OUTCOME_OK="watchdog-schedule-ok"
    EXPLAIN='The `schedule-watchdog` run is what turns a weekly pin check that silently stopped into a red run and a chat message. If its own daily schedule stops, a stopped weekly check is no longer noticed within a day, so this one is watched from the weekly `pin-liveness` run as well. The pair only falls quiet together when the repository itself is inactive, which no schedule inside it can report.'
    MAINTAINED='This issue is maintained by both `.github/workflows/schedule-watchdog.yml` and the weekly `.github/workflows/pin-liveness.yml` run: it is opened when the watchdog stops and closed when it is running again.'
    REPAIR='To repair: re-enable `schedule-watchdog` from the Actions tab, or push any commit to restore a schedule that GitHub disabled for inactivity.'
    ;;
  *)
    echo "watch: unknown WATCH_TARGET '$TARGET' (expected pin-liveness or watchdog)" >&2
    exit 2
    ;;
esac

# The age check hands this value to int(). A limit that is not a number used to reach that int()
# and die there with a ValueError traceback, which says nothing, opens no issue and looks like a
# broken workflow. It is a configuration mistake, not a finding about the schedule, so it is named
# and reported as "could not check" (2): the run stays red without claiming the schedule stopped.
if [[ ! "$MAX_AGE_DAYS" =~ ^[0-9]+$ ]]; then
  echo "WATCH: $MAX_AGE_VAR must be a whole number of days, not '$MAX_AGE_DAYS'" >&2
  exit 2
fi

DRY_RUN="${WATCH_DRY_RUN:-0}"
# What the issue tells the reader to do. The default is the target's own repair, because the usual
# outage is a disabled workflow; the wiring check overrides it when the cause is something else.
repair="$REPAIR"
# What the channel is told as the reason, as a sentence. `problem` is what the issue's headline reads,
# and for a stale schedule that is the bare token "stale"; the message gets the sentence the check
# found instead, so the reason it quotes and the reason the log prints are the same fact. Both go to
# scripts/notify-pin-liveness.sh, whose own fallback names no cause at all: a missing cron, a manual
# disable and an enabled-but-stale schedule all reach that script, and claiming inactivity for them
# would name a state GitHub never reported.
cause=""

LOG="$(mktemp)"
BODY="$(mktemp)"
trap 'rm -f "$LOG" "$BODY"' EXIT

problem=""
# Something GitHub did not answer for. Kept apart from `problem`: "the API is down" is not a finding
# about the schedule, and reporting it as one is what opened a false outage issue for a 404.
unchecked=()

# Is the schedule still wired up at all: cron present, workflow enabled, default branch? The dry run's
# own check is reused rather than reimplemented, so the two can never disagree about "is it wired".
wiring_status=0
if bash "$ROOT/scripts/verify-pin-schedule.sh" "$WORKFLOW_FILE" "$WORKFLOW_NAME" "$CRON_SUBJECT" > "$LOG" 2>&1; then
  echo "WATCH: schedule wiring is intact"
else
  wiring_status=$?
fi
cat "$LOG"

# 2 is that check's "GitHub did not answer": an auth or API failure, not a schedule finding. Only a
# real verdict from it (1) may become a problem, and its REASON line says which one: the same exit
# covers a missing file, a missing cron, a disabled workflow and an unexpected state. Reporting all
# of them as "disabled" names a cause that did not happen and points at a repair that cannot work.
case "$wiring_status" in
  0) ;;
  2) unchecked+=("the schedule wiring") ;;
  *)
    wiring_reason="$(sed -n 's/^PIN SCHEDULE: REASON: //p' "$LOG" | head -n 1)"
    case "$wiring_reason" in
      missing-workflow-file)
        problem="the workflow file is missing"
        cause="the workflow file $WORKFLOW_NAME is missing from the default branch"
        repair="To repair: restore the workflow file on the default branch."
        ;;
      no-cron)
        problem="the schedule trigger is missing"
        cause="the schedule trigger is missing - $WORKFLOW_NAME declares no \`on: schedule:\` cron entry"
        repair="To repair: restore the \`on: schedule:\` cron entry in the workflow file."
        ;;
      disabled-inactivity)
        problem="disabled after 60 days without repository activity"
        cause="GitHub disabled $WORKFLOW_NAME after 60 days without repository activity"
        ;;
      disabled-manually)
        problem="disabled manually"
        cause="$WORKFLOW_NAME was disabled manually"
        repair="To repair: re-enable the workflow from the Actions tab."
        ;;
      unexpected-state)
        problem="in an unexpected state"
        cause="GitHub reports a state for $WORKFLOW_NAME that is neither active nor disabled"
        repair="To repair: check the workflow's state in the Actions tab and re-enable it if it was disabled."
        ;;
      *)
        problem="the schedule wiring is broken"
        cause="the schedule wiring check failed without naming which part is wrong"
        repair="To repair: read the check output above, which names what is wrong with the schedule wiring."
        ;;
    esac
    ;;
esac

[[ -n "${GH_TOKEN:-}" ]] || {
  echo "WATCH: GH_TOKEN is not set, so the schedule cannot be checked against GitHub" >&2
  exit 2
}
[[ -n "${GH_REPO:-}" ]] || {
  echo "WATCH: GH_REPO is not set, so the schedule cannot be checked against GitHub" >&2
  exit 2
}

# Has it actually fired? An enabled workflow that never runs looks identical from the inside, and
# leaves no log anywhere - which is why the age of the last scheduled run is checked, not assumed.
# Only scheduled runs count: a hand dispatch proves the file parses, not that the cron fires.
#
# A failed read is not "no run yet": that would be a stale verdict drawn from no evidence, and the
# error body gh prints for a 404 is not a timestamp, so it is caught here and the age check skipped.
last_run=""
created=""
age_checked=1
if ! last_run="$(gh api "repos/$GH_REPO/actions/workflows/$WORKFLOW_NAME/runs?event=schedule&per_page=1" \
  --jq '.workflow_runs[0].created_at // ""')"; then
  unchecked+=("the age of the last scheduled run")
  age_checked=0
fi
if ! created="$(gh api "repos/$GH_REPO/actions/workflows/$WORKFLOW_NAME" --jq '.created_at // ""')"; then
  unchecked+=("the workflow's creation date")
  age_checked=0
fi

# A workflow that has never run on schedule is only late once it is older than the limit: a check
# added yesterday has not missed anything yet, and crying wolf on day one teaches people to ignore it.
age_check=""
verdict=""
note=""
if (( age_checked )); then
  age_check="$(python3 - "$last_run" "$created" "$MAX_AGE_DAYS" <<'PY'
import datetime as dt
import sys

UNREADABLE = object()

last_run, created, max_days = sys.argv[1], sys.argv[2], int(sys.argv[3])


def parse(value):
    # GitHub answers with RFC 3339 including milliseconds ("2026-11-11T06:25:13.000Z"), which a fixed
    # strptime format rejects. fromisoformat takes the fractional part and the offset, so a timestamp
    # shape this check has not seen yet cannot crash the watchdog instead of reporting on it.
    if not value:
        return None
    try:
        return dt.datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
    except ValueError:
        # An API error body is not a timestamp, and a traceback here fails the run without saying
        # what it could not read. The caller reports this as unchecked instead.
        return UNREADABLE


now = dt.datetime.now(dt.timezone.utc)
recent = parse(last_run)
began = parse(created)

for value, parsed in ((last_run, recent), (created, began)):
    if parsed is UNREADABLE:
        print(f"unreadable\tGitHub answered with {value!r}, which is not a timestamp")
        raise SystemExit(0)

if recent is not None:
    age = (now - recent).days
    if age > max_days:
        print(f"stale\tno scheduled run for {age} days (limit {max_days}); the last was {last_run}")
    else:
        print(f"ok\tthe last scheduled run was {age} day(s) ago ({last_run})")
elif began is not None and (now - began).days > max_days:
    print(f"stale\tno scheduled run has ever happened; the workflow was created {(now - began).days} days ago")
else:
    print("ok\tno scheduled run yet, but the workflow is younger than the limit")
PY
)"
  verdict="${age_check%%$'\t'*}"
  note="${age_check#*$'\t'}"

  case "$verdict" in
    ok) echo "WATCH: $note" ;;
    stale)
      # Nothing is disabled here: the workflow is enabled and its last scheduled run is simply too
      # old. The default repair would claim GitHub disabled it for inactivity, a state it never
      # reported, and send the reader to re-enable something that is already on.
      if [[ -z "$problem" ]]; then
        repair="To repair: the workflow is enabled but has not run on schedule; check that its cron is still present on the default branch, then dispatch it by hand to confirm the run works."
      fi
      # The age check's own sentence, which names the gap and the limit, instead of the token.
      cause="${cause:+$cause; }$note"
      problem="${problem:+$problem, }stale"
      echo "WATCH: $note"
      # The line the chat payload quotes, in the same shape the schedule check already uses.
      echo "PIN SCHEDULE: FAIL: $note" >> "$LOG"
      ;;
    *)
      # Not an age at all: an unreadable answer, which says nothing about whether the schedule fires.
      unchecked+=("the age of the last scheduled run")
      echo "WATCH: could not check the age of the last scheduled run: $note" >&2
      ;;
  esac
fi

unchecked_note=""
if (( ${#unchecked[@]} )); then
  unchecked_note="$(printf '%s; ' "${unchecked[@]}")"
  unchecked_note="${unchecked_note%; }"
fi

if [[ "$DRY_RUN" == "1" ]]; then
  echo "WATCH: dry run - verdict is '${problem:-ok}'${unchecked_note:+; could not check $unchecked_note}; no issue and no message sent"
  exit 0
fi

command -v gh >/dev/null || {
  echo "WATCH: the gh CLI is not installed" >&2
  exit 2
}

# A run that could not reach GitHub knows nothing about the schedule, so it claims nothing: opening
# the outage issue here would say the schedule is disabled, which is the one thing it did not
# establish, and it would close again on the next run that could read GitHub. Exit 2 keeps the run
# from passing quietly, and any issue already open is left as it is. Before the issue lookup, so a
# failing API cannot fail the run on its own terms instead.
if [[ -z "$problem" && -n "$unchecked_note" ]]; then
  echo "WATCH: could not check $unchecked_note; GitHub did not answer, so the schedule's state is unknown - no issue and no message sent" >&2
  exit 2
fi

# The one open issue this watchdog owns, matched on a title prefix of its own: the pin failures use
# "[pin-liveness]", a stopped weekly schedule uses "[pin-schedule]", the watchdog's own uses
# "[watchdog-schedule]", and matching on the wrong one would let one outage steal another's incident.
# The prefix is inlined because `gh --jq` takes an expression, not jq's --arg flags.
open_issue() {
  gh issue list --state open --limit 100 --json number,title \
    --jq "[.[] | select(.title | startswith(\"$ISSUE_PREFIX\"))][0].number // \"\""
}

# gh prints the API's JSON body on stdout and its own one-line message on stderr; the status is the
# useful part when a write is refused, exactly as for the lookups above.
api_reason() {
  local reason
  reason="$(printf '%s\n' "$1" | grep -o 'HTTP [0-9]\{3\}' | head -n1 || true)"
  [[ -n "$reason" ]] || reason="$(printf '%s' "${1%%$'\n'*}" | cut -c1-120)"
  printf '%s' "$reason"
}

render() {
  local headline="$1"
  printf '%s\n\n' "$headline"
  echo "$EXPLAIN"
  echo
  echo '```'
  # Colour escapes from a terminal run would otherwise land in the issue body.
  sed -e 's/\x1b\[[0-9;]*m//g' "$LOG" | tail -n "${WATCH_MAX_LINES:-40}"
  echo '```'
  echo
  if [[ -n "$RUN_URL" ]]; then
    printf 'Watchdog run: %s\n\n' "$RUN_URL"
  fi
  if [[ -n "$problem" ]]; then
    echo "$repair"
  else
    echo "The ${TITLE_SUBJECT} is enabled and firing again."
  fi
  echo
  echo "$MAINTAINED"
}

# The issue lookup is a second call, with a scope of its own: a token that can read the workflow
# state can still be refused here, and left to `set -e` that refusal ends the run with exit 1 - the
# code for "the schedule stopped" - right after the run proved it is firing. An unreadable list is
# not evidence either way, so it is "could not check": red, but claiming nothing and opening nothing.
if ! listed="$(open_issue 2>&1)"; then
  # gh prints the API's JSON body and then its own one-line message; the status is the useful part.
  reason="$(printf '%s\n' "$listed" | grep -o 'HTTP [0-9]\{3\}' | head -n1 || true)"
  [[ -n "$reason" ]] || reason="$(printf '%s' "${listed%%$'\n'*}" | cut -c1-120)"
  echo "WATCH: could not check whether an outage issue is already open (the issues API answered ${reason:-no status}); no issue and no message sent" >&2
  exit 2
fi
# An error body that came back with a zero exit is not an issue number either: reading it as one
# would comment on, or close, whatever issue that body happened to name.
if [[ -n "$listed" && ! "$listed" =~ ^[0-9]+$ ]]; then
  echo "WATCH: could not check whether an outage issue is already open (GitHub answered '$(printf '%s' "$listed" | cut -c1-120)', which is not an issue number); no issue and no message sent" >&2
  exit 2
fi
number="$listed"

if [[ -n "$problem" ]]; then
  if [[ -n "$number" ]]; then
    # Already announced once. Repeating it every morning is how a real alert gets filtered out.
    echo "WATCH: the outage is already tracked in issue #$number; the channel was told once already"
    exit 1
  fi
  render "The ${TITLE_SUBJECT} is not running: ${problem}." > "$BODY"
  # A write that failed, or answered with an error body, opened nothing: reading that body as
  # the issue URL would claim an issue that does not exist and hand the channel a broken link. The
  # outage is still the finding (exit 1), so the line says what did not happen instead.
  if ! create_output="$(gh issue create --title "$TITLE" --body-file "$BODY" 2>&1)"; then
    echo "WATCH: the ${TITLE_SUBJECT} is not running (${problem}), but the outage issue could not be opened (the issues API answered $(api_reason "$create_output")); the channel is told without an issue link" >&2
  elif [[ -n "$create_output" && ! "$create_output" =~ ^https?:// ]]; then
    echo "WATCH: the ${TITLE_SUBJECT} is not running (${problem}), but GitHub answered '$(printf '%s' "$create_output" | cut -c1-120)', which is not an issue URL; the channel is told without an issue link" >&2
  else
    created_url="$create_output"
    echo "WATCH: opened $created_url"
  fi
  # The cause and the repair the issue just recorded, handed over as they are: the channel then reads
  # the same reason the issue states, rather than a sentence this call site would have to keep in step
  # with the check. `repair` carries the issue's "To repair:" label, which the message words its own way.
  bash "$ROOT/scripts/notify-pin-liveness.sh" "$OUTCOME_PROBLEM" "$LOG" "$RUN_URL" "$created_url" \
    "$cause" "${repair#To repair: }"
  exit 1
fi

if [[ -z "$number" ]]; then
  echo "WATCH: $SHORT is enabled and firing, nothing to report"
  exit 0
fi

issue_url=""
if [[ -n "${GITHUB_REPOSITORY:-}" ]]; then
  issue_url="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY}/issues/${number}"
fi
render "The ${TITLE_SUBJECT} is firing again." > "$BODY"
# A failed write here is not a verdict: the schedule just fired, and "it stopped" is exactly what
# this run disproved. Ending with 1 would report that error as that verdict, so it ends with 2 -
# could not complete - and leaves the issue open, which keeps the next run's message honest.
if ! update_output="$(gh issue comment "$number" --body-file "$BODY" 2>&1)"; then
  echo "WATCH: the ${TITLE_SUBJECT} is firing again, but issue #$number could not be commented on (the issues API answered $(api_reason "$update_output")); it is still open and the channel has not been told" >&2
  exit 2
fi
if ! close_output="$(gh issue close "$number" --reason completed 2>&1)"; then
  echo "WATCH: the ${TITLE_SUBJECT} is firing again, but issue #$number could not be closed (the issues API answered $(api_reason "$close_output")); it is still open and the channel has not been told" >&2
  exit 2
fi
echo "WATCH: closed issue #$number"
bash "$ROOT/scripts/notify-pin-liveness.sh" "$OUTCOME_OK" "$LOG" "$RUN_URL" "$issue_url"
