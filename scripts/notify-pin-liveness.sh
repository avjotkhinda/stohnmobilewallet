#!/usr/bin/env bash
set -euo pipefail
# A red scheduled run is only visible to somebody who opens the Actions tab, and an issue is only
# visible to somebody who looks at their GitHub notifications. This posts the failure where people
# actually are: a Slack incoming webhook, which needs no SDK, no token and no service account - just
# a URL held in a repository secret.
#
#   scripts/notify-pin-liveness.sh <failure|success> <log-file> [run-url] [issue-url]
#
# A success is the all-clear for an alert that already went out, so it is sent only when that run
# also closed the tracking issue: a routine weekly pass says nothing rather than pinging every Monday.
#
#   scripts/notify-pin-liveness.sh test "" [run-url]
#
# `test` goes through exactly this delivery path with a payload that says it was run by hand, so the
# channel can be confirmed without waiting for, or faking, a dead pin. PIN_ALERT_STRICT=1 makes a
# refused delivery fail the step instead of warning: a deliberate test that passes without sending
# anything to a configured channel would only hide the problem.
#
# A missing channel is not a refusing one. PIN_ALERT_MISSING_IS_NOTICE=1 (set by alert-test) keeps a
# test run green and reports the gap as a warning, because "no webhook has been added yet" is a
# setting to finish rather than a failed test - a red X on a first hand-run reads as a broken
# workflow, and the scheduled runs already warn about the same gap. A configured route that refuses
# the message still fails the run, with or without this flag.
#
# The pin check runs strict, so a channel that cannot receive is a red run. The
# default stays lenient for a script run by hand, where a chat problem should not look like a code
# problem; scripts/watch-pin-schedule.sh relies on that while it tracks its own outage in an issue.
#
#   scripts/notify-pin-liveness.sh <schedule|schedule-ok> <log-file> [run-url] [issue-url] [cause] [repair]
#
# The schedule outcomes belong to the watchdog: `schedule` says the weekly check has stopped running,
# which is a different failure from a dead pin and must not read like one, and `schedule-ok` closes
# it out. scripts/watch-pin-schedule.sh sends each of them at most once per outage.
#
# [cause] and [repair] are the two sentences scripts/watch-pin-schedule.sh writes into the tracking
# issue: what actually stopped the schedule, and what fixes it. A schedule stops for several reasons -
# a missing cron entry, a workflow disabled by hand, one GitHub disabled after 60 days of inactivity,
# or one that is enabled but has not fired - and only the first of those is repairable by pushing a
# commit. Passing them through is what keeps the message from telling the channel that GitHub disabled
# a workflow whose cron was simply deleted. Without them the message names no cause and points at the
# tracking issue instead of guessing one.
#
#   scripts/notify-pin-liveness.sh <watchdog-schedule|watchdog-schedule-ok> <log-file> [run-url] [issue-url] [cause] [repair]
#
# The watchdog has a schedule of its own, and that one is guarded from both sides: it checks itself on
# every run, and the weekly pin check checks it back. `watchdog-schedule` says that daily schedule has
# stopped, which no pin failure should be mistaken for; `watchdog-schedule-ok` closes it out.
#
# PIN_ALERT_WEBHOOK_URL_FALLBACK is the second route: any webhook that accepts {"text": ...} - another
# Slack channel or workspace, Discord, Teams, Google Chat. It is tried only when the primary is missing
# or refuses the message, so one broken channel cannot silence the alarm on its own.
#
# The URL may be kept in a repository variable instead of a secret, and that is read as a route rather
# than only diagnosed: someone who saves the name in the wrong tab should get delivered alerts, not a
# silent week. Variables are not private - anyone who can read the repository's Actions settings can
# read one - so the delivery summary says when a variable was the route, and a secret is preferred when
# both are present. Unset everywhere, the script reports the missing channel and exits 0, which is the
# lenient default; strict callers get an error and exit 1 instead.
#
# Delivery problems follow the same split: a warning and exit 0 by default, an error and exit 1 under
# PIN_ALERT_STRICT=1. Neither changes what the step already reported about the pins themselves - it
# only decides whether a chat outage is allowed to pass as a healthy run.
OUTCOME="${1:-}"
LOG="${2:-}"
RUN_URL="${3:-}"
ISSUE_URL="${4:-}"
# The cause and the repair, as the tracking issue records them. Empty for every other outcome.
CAUSE="${5:-}"
REPAIR_TEXT="${6:-}"
WEBHOOK="${PIN_ALERT_WEBHOOK_URL:-}"
FALLBACK="${PIN_ALERT_WEBHOOK_URL_FALLBACK:-}"
# The same two names as they arrive from `vars.*` instead of `secrets.*`.
WEBHOOK_VAR="${PIN_ALERT_WEBHOOK_URL_VAR:-}"
FALLBACK_VAR="${PIN_ALERT_WEBHOOK_URL_FALLBACK_VAR:-}"
MAX_LINES="${PIN_ALERT_MAX_LINES:-6}"
STRICT="${PIN_ALERT_STRICT:-0}"
# Set only by the hand-run alert test: a missing channel stays a warning there even under strict.
MISSING_NOTICE="${PIN_ALERT_MISSING_IS_NOTICE:-0}"

case "$OUTCOME" in
  failure | success | test | schedule | schedule-ok | watchdog-schedule | watchdog-schedule-ok) ;;
  *)
    echo "usage: $0 <failure|success|test|schedule|schedule-ok|watchdog-schedule|watchdog-schedule-ok> <log-file> [run-url] [issue-url]" >&2
    exit 2
    ;;
esac
# Whoever opens the run reads the summary, not the log, so the delivery result is written there too:
# "did the alert arrive?" is the question this step exists to answer, and a notice buried in a log is
# not an answer anybody reads.
summarize() {
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    printf '%s\n' "$1" >> "$GITHUB_STEP_SUMMARY"
  fi
}

case "$OUTCOME" in
  failure) KIND="failure alert" ;;
  success) KIND="recovery notice" ;;
  test) KIND="test message" ;;
  schedule) KIND="schedule warning" ;;
  schedule-ok) KIND="schedule all-clear" ;;
  watchdog-schedule) KIND="watchdog schedule warning" ;;
  watchdog-schedule-ok) KIND="watchdog schedule all-clear" ;;
  *) KIND="alert" ;;

esac

# A test is run by hand against no check at all, so it is the one outcome without a log behind it.
if [[ "$OUTCOME" != "test" ]]; then
  [[ -s "$LOG" ]] || {
    echo "notify: no check log at '${LOG}' to alert about" >&2
    exit 2
  }
fi

# A passing run is only news when it closed an incident. The workflow passes the issue it closed,
# so an empty issue URL here means the channel was never told about a failure and has nothing to
# recover from.
if [[ "$OUTCOME" == "success" && -z "$ISSUE_URL" ]]; then
  echo "notify: the check passes and no incident was closed, nothing to announce"
  exit 0
fi

# Reached only when all four names are empty, which is most often a name that is nearly right rather
# than a missing channel. One best-effort probe: the repository's own secret list, for something one
# character off. A token that cannot read the list must not turn a clear "no channel" message into a
# confusing one.
alert_name_hint() {
  if ! command -v gh >/dev/null 2>&1; then
    echo "a near-miss secret name could not be ruled out (no gh CLI in this environment)"
    return 0
  fi
  if [[ -z "${GH_TOKEN:-}" || -z "${GH_REPO:-}" ]]; then
    echo "a near-miss secret name could not be ruled out (GH_TOKEN or GH_REPO is not set for this step)"
    return 0
  fi
  local names reason
  if ! names="$(gh api "repos/$GH_REPO/actions/secrets?per_page=100" --jq '.secrets[].name' 2>&1)"; then
    # gh prints the API's JSON body and then its own one-line message; the status is all that is useful
    # here, and a wall of JSON in a log line is what makes people stop reading alerts.
    reason="$(printf '%s\n' "$names" | grep -o 'HTTP [0-9]\{3\}' | head -n1 || true)"
    [[ -n "$reason" ]] || reason="$(printf '%s' "${names%%$'\n'*}" | cut -c1-120)"
    echo "a near-miss secret name could not be ruled out (the secrets API answered ${reason:-no status}) - check the exact name with \`gh secret list --repo ${GH_REPO}\`"
    return 0
  fi
  printf '%s\n' "$names" | python3 -c '
import difflib
import sys

WANTED = ["PIN_ALERT_WEBHOOK_URL", "PIN_ALERT_WEBHOOK_URL_FALLBACK"]


def normalise(value):
    return "".join(ch for ch in value.upper() if ch.isalnum())


names = [line.strip() for line in sys.stdin if line.strip() and line.strip() != "null"]
near = []
for name in names:
    if name.upper() in WANTED:
        continue
    flat = normalise(name)
    best = 0.0
    for wanted in WANTED:
        flat_wanted = normalise(wanted)
        best = max(best, difflib.SequenceMatcher(None, flat, flat_wanted).ratio())
        if flat.startswith(flat_wanted) or flat_wanted.startswith(flat):
            best = max(best, 0.95)
        if "ALERT" in flat and ("WEBHOOK" in flat or "HOOK" in flat):
            best = max(best, 0.8)
    if best >= 0.75:
        near.append(name)

if near:
    print("a similar secret name exists: " + ", ".join(sorted(set(near))) + " - the name has to match exactly")
elif names:
    print(str(len(names)) + " other Actions secret(s) exist here, none of them resembling the alert names")
else:
    print("no Actions secrets exist in this repository at all")
'
}

# Every route that could carry this message, best first: the secret for each channel before the
# variable holding the same name, so a proper secret wins when both exist and a variable in the wrong
# tab still delivers. A missing route is not an error on its own: the fallback exists precisely so one
# unconfigured channel does not silence the alarm.
ROUTE_NAMES=()
ROUTE_URLS=()
add_route() {
  [[ -n "$2" ]] || return 0
  ROUTE_NAMES+=("$1")
  ROUTE_URLS+=("$2")
}
add_route "primary" "$WEBHOOK"
add_route "primary (repository variable)" "$WEBHOOK_VAR"
add_route "fallback" "$FALLBACK"
add_route "fallback (repository variable)" "$FALLBACK_VAR"

if [[ ${#ROUTE_NAMES[@]} -eq 0 ]]; then
  HINT="$(alert_name_hint)"
  # Both settings pages are built here, next to each other and in the order
  # scripts/report-missing-alert-channel.sh states them, so the run that had an alert to send and the
  # run that merely notices a gap cannot point at different pages: the secret page first, the variable
  # page second, and the ALERTS.md link the shared text ends on. That link names the section a
  # no-channel run is actually about, not just the page: the fragment is the heading's GitHub
  # anchor, so renaming that heading breaks the link here instead of quietly landing the reader
  # at the top of the page.
  fix_repo="${GH_REPO:-${GITHUB_REPOSITORY:-}}"
  fix_origin="${GITHUB_SERVER_URL:-https://github.com}"
  if [[ -n "$fix_repo" ]]; then
    fix_secret_url="${fix_origin}/${fix_repo}/settings/secrets/actions/new"
    fix_variable_url="${fix_origin}/${fix_repo}/settings/variables/actions/new"
    fix_docs_url="${fix_origin}/${fix_repo}/blob/main/docs/ALERTS.md#red-or-warning-what-the-schedule-checks-actually-decide"
    fix_settings="the repository secret PIN_ALERT_WEBHOOK_URL (${fix_secret_url}) or a repository variable of the same name (${fix_variable_url})"
  else
    fix_secret_url=""
    fix_variable_url=""
    fix_docs_url="docs/ALERTS.md#red-or-warning-what-the-schedule-checks-actually-decide"
    fix_settings="the repository secret PIN_ALERT_WEBHOOK_URL, or a repository variable of the same name, under Settings -> Secrets and variables -> Actions"
  fi
  # The fix text belongs to scripts/report-missing-alert-channel.sh, which prints it on every
  # scheduled run: the two settings pages, the environment caveat and the alert-test pointer, read
  # from that one script so the run that had an alert to send and the run that merely notices a gap
  # cannot tell the user different things.
  report_script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/report-missing-alert-channel.sh"
  fix_text="$(bash "$report_script" --fix-text 2>/dev/null || true)"
  if [[ -z "$fix_text" ]]; then
    # The shared text could not be read, which an unusual checkout can cause. Say the same four things
    # anyway - both settings pages, the environment caveat, and the hand-run test that proves
    # delivery - so this message never names a setting without saying where it goes or how to check
    # that it worked.
    fix_text="Set ${fix_settings}; optional second route PIN_ALERT_WEBHOOK_URL_FALLBACK, in either tab. It must not be an environment secret or variable: this workflow declares no \`environment:\`, so one scoped to an environment is invisible to it. To prove delivery first: Actions -> alert-test -> Run workflow posts one labelled test message; it warns, and stays green, when no channel is set, and goes red only when a configured channel refuses it. Setup and troubleshooting, starting at the red-versus-warning section: [docs/ALERTS.md - Red or warning](${fix_docs_url})."
  fi
  # The settings-URL sentence is named by fix_settings alone, so it is not repeated here: strip the
  # leading "Set ...;" that carries it, leaving the rest of the guidance to follow it once.
  fix_text_rest="${fix_text#*;}"
  fix_text_rest="${fix_text_rest# }"
  if [[ "$STRICT" == "1" && "$MISSING_NOTICE" != "1" ]]; then
    summarize "- Alert channel: **not configured** (\`PIN_ALERT_WEBHOOK_URL\` and \`PIN_ALERT_WEBHOOK_URL_FALLBACK\` are empty as both a secret and a repository variable), so the ${KIND} could not be sent. ${HINT}."
    echo "::error title=No alert channel configured::Neither PIN_ALERT_WEBHOOK_URL nor PIN_ALERT_WEBHOOK_URL_FALLBACK is set, as a secret or a repository variable, so no alert could be delivered. Set ${fix_settings};${fix_text_rest:+ ${fix_text_rest}} ${HINT}."
    exit 1
  fi
  if [[ "$MISSING_NOTICE" == "1" ]]; then
    # A hand-run test before any channel exists: the gap is the answer, not a failure. The warning
    # still carries the whole fix, and the annotation names this script's warning line so the checks
    # list opens where the message is written rather than on the workflow file.
    summarize "- Alert channel: **not configured** (\`PIN_ALERT_WEBHOOK_URL\` and \`PIN_ALERT_WEBHOOK_URL_FALLBACK\` are empty as both a secret and a repository variable), so the ${KIND} was not sent. This run stays green because a missing channel is a setting to finish; a configured channel that refuses the message still fails it. ${HINT}."
    warning_line="$(awk '/^[[:space:]]*echo "::warning title=No alert channel configured,file=/ { print NR; exit }' "${BASH_SOURCE[0]}")"
    echo "::warning title=No alert channel configured,file=scripts/notify-pin-liveness.sh,line=${warning_line:-1}::The ${KIND} was not sent because no alert channel is configured; this run stays green for that, and a configured channel that refuses the message still fails it. Set ${fix_settings};${fix_text_rest:+ ${fix_text_rest}} ${HINT}."
    exit 0
  fi
  summarize "- Alert channel: **not configured** (\`PIN_ALERT_WEBHOOK_URL\` and \`PIN_ALERT_WEBHOOK_URL_FALLBACK\` are empty as both a secret and a repository variable), so the ${KIND} could not be sent. ${HINT}."
    echo "::notice title=No alert channel configured::The ${KIND} was not sent, so it is only on this run's page. Set ${fix_settings};${fix_text_rest:+ ${fix_text_rest}} ${HINT}."
  exit 0
fi

# Plain HTTPS, or loopback so the payload can be verified locally against a capture server. Every route
# is validated up front: discovering an unusable fallback only after the primary refused would waste the
# single chance the alert had.
for i in "${!ROUTE_NAMES[@]}"; do
  url="${ROUTE_URLS[$i]}"
  if [[ "$url" != https://* && ! "$url" =~ ^http://(127\.0\.0\.1|localhost)(:|/) ]]; then
    echo "notify: refusing to send a runtime pin alert to a non-HTTPS ${ROUTE_NAMES[$i]} webhook" >&2
    exit 1
  fi
done

PAYLOAD="$(mktemp)"
trap 'rm -f "$PAYLOAD"' EXIT

# The payload is assembled by python3 so the check's own output cannot break the JSON: a quote or a
# backslash in a URL is normal, and hand-rolled quoting here would corrupt the message exactly when
# it matters.
python3 - "$OUTCOME" "$LOG" "$RUN_URL" "$ISSUE_URL" "$MAX_LINES" "$CAUSE" "$REPAIR_TEXT" > "$PAYLOAD" <<'PY'
import json
import re
import sys

outcome, log_path, run_url, issue_url = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
max_lines = int(sys.argv[5])
cause, repair_given = sys.argv[6].strip(), sys.argv[7].strip()

# A hand-run test has no check output behind it; every other outcome does.
lines = []
if outcome != "test":
    with open(log_path, encoding="utf-8", errors="replace") as handle:
        lines = [re.sub(r"\x1b\[[0-9;]*m", "", line.rstrip("\n")) for line in handle]

if outcome == "failure":
    # The specific failure lines, which name the URL and the digest that disagreed. Falling back to
    # the tail of the log keeps the message useful even when the failure looks like a network error.
    detail_lines = [line for line in lines if "FAIL" in line] or lines[-(max_lines + 4):]
    detail = "\n".join(detail_lines[-max_lines:])
    text = [
        ":rotating_light: *stohnmobilewallet: a pinned runtime URL is dead*",
        "The weekly pin-liveness check could not download a runtime artifact, or got different bytes than the pin. Users hit this as \"Download failed: HTTP 404\" when they start the node.",
        "```" + detail + "```" if detail else "",
    ]
    if run_url:
        text.append(f"<{run_url}|Failing run>")
    if issue_url:
        text.append(f"<{issue_url}|Tracking issue>")
    text.append("Repair: mirror the snapshot with `mirror-runtime-rootfs.yml`, repin `DEBIAN_URL`/`DEBIAN_SHA256` (or `CORE_URL`/`CORE_SHA256`), and let the check pass again.")
elif outcome == "success":
    # The one or two per-artifact "ok" lines and the PASS line: an all-clear is read at a glance to
    # confirm which artifacts came back, not inspected line by line.
    detail = "\n".join([line for line in lines if "PIN LIVENESS:" in line][-max_lines:])
    text = [
        ":white_check_mark: *stohnmobilewallet: the pinned runtime URLs serve their bytes again*",
        "The weekly pin-liveness check downloads both runtime artifacts and matches their pins again, so Full Mode downloads work for users.",
        "```" + detail + "```" if detail else "",
    ]
    if run_url:
        text.append(f"<{run_url}|Passing run>")
    if issue_url:
        text.append(f"<{issue_url}|Closed issue>")
    text.append("Nothing to do - this closes out the earlier alert.")
elif outcome in ("schedule", "schedule-ok", "watchdog-schedule", "watchdog-schedule-ok"):
    # The schedule checks write their own lines under their own prefix: a stopped schedule is not a
    # dead pin, and both land in the same channel, so they have to be distinguishable at a glance.
    detail = "\n".join([line for line in lines if "PIN SCHEDULE:" in line][-max_lines:])
    if outcome == "schedule":
        headline = ":warning: *stohnmobilewallet: the weekly pin check has stopped running*"
        stake = "Until this is fixed nobody is watching the runtime pins, so a dead URL would be found by a user instead of here."
    elif outcome == "schedule-ok":
        headline = ":white_check_mark: *stohnmobilewallet: the weekly pin check is running on schedule again*"
        stake = "The `pin-liveness` schedule is enabled and its last scheduled run is recent, so the runtime pins are being watched weekly again."
    elif outcome == "watchdog-schedule":
        # Not fatal on its own: the weekly run checks the watchdog back, so the pair still covers a
        # stopped weekly schedule. It is the daily half that is missing, and that is worth a warning
        # rather than an outage notice.
        headline = ":warning: *stohnmobilewallet: the schedule watchdog has stopped running*"
        stake = "`schedule-watchdog` is what turns a weekly pin check that silently stopped into a red run and a message here. Its own daily schedule has stopped, so a stopped weekly check is no longer noticed within a day - only when the next weekly run checks the watchdog back."
    else:
        headline = ":white_check_mark: *stohnmobilewallet: the schedule watchdog is running on schedule again*"
        stake = "The `schedule-watchdog` daily schedule is enabled and its last scheduled run is recent, so a weekly pin check that stops is noticed again within a day."
    if outcome.endswith("-ok"):
        reason = stake
        repair = "Nothing to do - this closes out the earlier warning."
    else:
        # The cause comes from the same sentences the issue records, so the reason the channel reads
        # and the reason the issue states cannot disagree. A message with no cause says so and points
        # at the issue: naming inactivity for a schedule whose cron was deleted sends the reader to
        # re-enable something that was never disabled, and hides the repair that would work.
        found = f"What the check found: {cause.rstrip('.')}." if cause else "The check output below names what stopped it."
        reason = f"{found} {stake}"
        repair = f"Repair: {repair_given}" if repair_given else "Repair: the tracking issue names what stopped the schedule and what fixes it."
    text = [
        headline,
        reason,
        "```" + detail + "```" if detail else "",
    ]
    if run_url:
        text.append(f"<{run_url}|Watchdog run>")
    if issue_url:
        text.append(f"<{issue_url}|{'Closed issue' if outcome.endswith('-ok') else 'Tracking issue'}>")
    text.append(repair)
else:
    # A test message has to be unmistakable: somebody glancing at the channel must not read it as a
    # real dead pin, and must not go looking for a failing run that does not exist.
    text = [
        ":test_tube: *stohnmobilewallet: pin-liveness alert test*",
        "This message was requested by hand to confirm the alert channel works. It is not a pin failure - a real alert here has a red headline and names the URL that stopped serving its bytes.",
        "If you can read this, a dead pin will reach this channel too.",
    ]
    if run_url:
        text.append(f"<{run_url}|Triggering run>")
    text.append("No action needed.")

print(json.dumps({"text": "\n".join(part for part in text if part)}))
PY

# Routes are tried in order and the first 2xx wins. A refusal is recorded per route: "the fallback saved
# it" is worth knowing, because it means the primary is broken and needs looking at.
delivered_route=""
delivered_code=""
attempts=""
for i in "${!ROUTE_NAMES[@]}"; do
  route="${ROUTE_NAMES[$i]}"
  url="${ROUTE_URLS[$i]}"
  response="$(curl --silent --show-error --max-time 30 --request POST \
    --header 'Content-Type: application/json' \
    --data @"$PAYLOAD" \
    --write-out '\n%{http_code}' \
    "$url" 2>&1 || true)"
  code="${response##*$'\n'}"
  body="${response%$'\n'*}"
  if [[ "$code" == 2* ]]; then
    delivered_route="$route"
    delivered_code="$code"
    break
  fi
  echo "notify: the ${route} webhook answered HTTP ${code:-000}: ${body}" >&2
  attempts="${attempts:+$attempts; }${route} HTTP ${code:-000}"
done

# A variable is readable by anyone who can see the repository's Actions settings, which is the only
# real difference between the two tabs - worth naming on the delivery that used one, without turning a
# working alert into a warning.
variable_note=""
if [[ "$delivered_route" == *"(repository variable)"* ]]; then
  variable_note=" It came from a repository variable, which anyone with read access to this repository can see - a secret would keep the URL private."
fi

if [[ -n "$delivered_route" ]]; then
  if [[ -n "$attempts" ]]; then
    summarize "- Alert channel: ${KIND} delivered via the **${delivered_route}** webhook (HTTP ${delivered_code}); earlier route(s) refused it (${attempts}).${variable_note}"
    echo "notify: an earlier route did not deliver it; the ${delivered_route} route did"
  else
    summarize "- Alert channel: ${KIND} delivered (HTTP ${delivered_code}) via the ${delivered_route} route.${variable_note}"
  fi
  echo "notify: alert delivered to the configured webhook (HTTP $delivered_code)"
  exit 0
fi

summarize "- Alert channel: **delivery failed** (${attempts:-no route answered}); the ${KIND} was rejected by every configured webhook."
if [[ "$STRICT" == "1" ]]; then
  echo "::error title=Alert not delivered::No configured webhook accepted the message (${attempts:-no response}), so the channel did not receive it. Setup and troubleshooting: docs/ALERTS.md."
  exit 1
fi
echo "::warning title=Alert not delivered::No configured webhook accepted the message (${attempts:-no response}). This only means the chat message did not arrive; the run's result is decided by the check itself."
exit 0
