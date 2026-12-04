#!/usr/bin/env bash
set -euo pipefail
# A failing scheduled job is invisible unless somebody opens the Actions tab, and this check exists
# precisely to notice something that would otherwise reach a user as "Download failed: HTTP 404" on
# their phone. So its outcome is written where a person will see it: an issue that is opened (or
# updated) when a pin is dead, and closed again once the pins serve their bytes.
#
#   scripts/report-pin-liveness.sh <failure|success> <log-file> [run-url]
#
# Needs GH_TOKEN and GH_REPO in the environment for the GitHub calls; REPORT_DRY_RUN=1 renders the
# report and the action it would take without contacting GitHub.
#
# Exit status: 0 when the report was handled or there was nothing to do, 1 when it could not be made,
# and 2 when the open issues could not be read. An unreadable list is not "no incident is open", so
# on 2 nothing is opened, updated or closed and no clean pass is reported.
OUTCOME="${1:-}"
LOG="${2:-}"
RUN_URL="${3:-}"
TITLE="[pin-liveness] A pinned runtime URL no longer serves its bytes"
# A tail of the log, not the whole thing: the failure line is what matters, and an unbounded issue
# body grows with every run.
MAX_LINES="${REPORT_MAX_LINES:-60}"
DRY_RUN="${REPORT_DRY_RUN:-0}"

case "$OUTCOME" in
  failure | success) ;;
  *)
    echo "usage: $0 <failure|success> <log-file> [run-url]" >&2
    exit 2
    ;;
esac
[[ -s "$LOG" ]] || {
  echo "report: no check log at '${LOG}' to report from" >&2
  exit 2
}

BODY="$(mktemp)"
trap 'rm -f "$BODY"' EXIT

render() {
  local headline="$1"
  printf '%s\n\n' "$headline"
  echo 'The `pin-liveness` check downloads each runtime artifact pinned in `RuntimeManifest.kt` and compares it with its pin. Its output:'
  echo
  echo '```'
  # Colour escapes from a terminal run would otherwise land in the issue body.
  sed -e 's/\x1b\[[0-9;]*m//g' "$LOG" | tail -n "$MAX_LINES"
  echo '```'
  echo
  if [[ -n "$RUN_URL" ]]; then
    printf 'Run: %s\n\n' "$RUN_URL"
  fi
  if [[ "$OUTCOME" == failure ]]; then
    echo 'To repair: mirror the snapshot with `mirror-runtime-rootfs.yml`, repin `DEBIAN_URL`/`DEBIAN_SHA256` (or `CORE_URL`/`CORE_SHA256`) in `RuntimeManifest.kt`, and let this check pass again.'
  else
    echo 'Both pinned runtime URLs serve their pinned bytes again.'
  fi
  echo
  echo 'This issue is maintained by `.github/workflows/pin-liveness.yml`: it is updated on every failing run and closed when the check passes again.'
}

# The one open issue this workflow owns, matched on its title prefix so no label has to exist first.
# jq's `// ""` keeps a missing issue from printing the string "null".
open_issue_number() {
  gh issue list --state open --limit 100 --json number,title \
    --jq '[.[] | select(.title | startswith("[pin-liveness]"))][0].number // ""'
}

# gh prints the API's JSON body on stdout and its own one-line message on stderr; the status is the
# useful part when a write is refused, exactly as for the lookups above.
api_reason() {
  local reason
  reason="$(printf '%s\n' "$1" | grep -o 'HTTP [0-9]\{3\}' | head -n1 || true)"
  [[ -n "$reason" ]] || reason="$(printf '%s' "${1%%$'\n'*}" | cut -c1-120)"
  printf '%s' "$reason"
}

# The issue number is handed to later steps so an alert can link to it without searching again.
emit_number() {
  if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
    echo "issue_number=$1" >> "$GITHUB_OUTPUT"
  fi
}

# Whether this run closed an incident. Only then does the chat channel need an all-clear: a routine
# pass has nothing to close out, and announcing every Monday would train people to ignore the bot.
emit_recovered() {
  if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
    echo "recovered=$1" >> "$GITHUB_OUTPUT"
  fi
}

if [[ "$DRY_RUN" == "1" ]]; then
  render "Dry run: the check reported $OUTCOME." > "$BODY"
  echo "report: dry run, no GitHub call made"
  cat "$BODY"
  exit 0
fi

command -v gh >/dev/null || {
  echo "report: the gh CLI is not installed" >&2
  exit 1
}
[[ -n "${GH_TOKEN:-}" ]] || {
  echo "report: GH_TOKEN is not set" >&2
  exit 1
}
[[ -n "${GH_REPO:-}" ]] || {
  echo "report: GH_REPO is not set" >&2
  exit 1
}

# The issue lookup is its own API call, so it can be refused while everything else answers. Left to
# `set -e`, that refusal ended the script with exit 1 and no line saying why, and on a passing check
# it read exactly like a failed run. Here it is "could not check": still non-zero, but claiming
# nothing and touching no issue.
if ! listed="$(open_issue_number 2>&1)"; then
  # gh prints the API's JSON body and then its own one-line message; the status is the useful part.
  reason="$(printf '%s\n' "$listed" | grep -o 'HTTP [0-9]\{3\}' | head -n1 || true)"
  [[ -n "$reason" ]] || reason="$(printf '%s' "${listed%%$'\n'*}" | cut -c1-120)"
  echo "report: could not read the open [pin-liveness] issues (the issues API answered ${reason:-no status}), so whether an incident is tracked is unknown; no issue opened, updated or closed" >&2
  exit 2
fi
# A zero exit with an error body instead of a number is not an issue to comment on either.
if [[ -n "$listed" && ! "$listed" =~ ^[0-9]+$ ]]; then
  echo "report: could not read the open [pin-liveness] issues (GitHub answered '$(printf '%s' "$listed" | cut -c1-120)', which is not an issue number); no issue opened, updated or closed" >&2
  exit 2
fi
number="$listed"

if [[ "$OUTCOME" == "failure" ]]; then
  write_failed=""
  if [[ -n "$number" ]]; then
    render 'The check failed again: a pinned runtime URL still does not serve its bytes.' > "$BODY"
    # A comment that failed left the open incident as it was: the issue number is still handed on,
    # so the alert links to the issue that records the failure, and the line says what did not
    # happen rather than claiming an update.
    if ! update_output="$(gh issue comment "$number" --body-file "$BODY" 2>&1)"; then
      echo "report: the check failed again, but issue #$number could not be updated (the issues API answered $(api_reason "$update_output")); the run is still red" >&2
      write_failed=1
    else
      echo "report: updated issue #$number"
    fi
    emit_number "$number"
  else
    render 'A runtime artifact pinned in `RuntimeManifest.kt` no longer serves its bytes.' > "$BODY"
    # An issue that was not opened is not one to link: a refusal, or an error body that arrived
    # with a zero exit, is reported as what it is, and no issue number is handed on.
    if ! created="$(gh issue create --title "$TITLE" --body-file "$BODY" 2>&1)"; then
      echo "report: the check failed, but the tracking issue could not be opened (the issues API answered $(api_reason "$created")); the channel is told without an issue link" >&2
      write_failed=1
    elif [[ -n "$created" && ! "$created" =~ ^https?:// ]]; then
      echo "report: the check failed, but GitHub answered '$(printf '%s' "$created" | cut -c1-120)', which is not an issue URL; the channel is told without an issue link" >&2
      write_failed=1
    else
      echo "report: opened an issue for the dead pin: $created"
      emit_number "${created##*/}"
    fi
  fi
  emit_recovered false
  # A write that failed is a reporting failure, not the outcome of the check: the outcome was
  # already handed to the caller, so this ends with 2 instead of a clean exit that would claim
  # the report was recorded.
  [[ -z "$write_failed" ]] || exit 2
else
  if [[ -z "$number" ]]; then
    echo "report: the check passes and no issue is open, nothing to do"
    exit 0
  fi
  render 'The check passes again.' > "$BODY"
  # The same rule on the way out: a failed comment or close is not "the check failed". The check
  # just passed, so the run ends with 2 - could not complete - and the issue stays open, which
  # keeps the incident visible until the next run can close it.
  if ! update_output="$(gh issue comment "$number" --body-file "$BODY" 2>&1)"; then
    echo "report: the check passes, but issue #$number could not be commented on (the issues API answered $(api_reason "$update_output")); it is still open, so the channel has not been told" >&2
    exit 2
  fi
  if ! close_output="$(gh issue close "$number" --reason completed 2>&1)"; then
    echo "report: the check passes, but issue #$number could not be closed (the issues API answered $(api_reason "$close_output")); it is still open, so the channel has not been told" >&2
    exit 2
  fi
  echo "report: closed issue #$number"
  emit_number "$number"
  emit_recovered true
fi
