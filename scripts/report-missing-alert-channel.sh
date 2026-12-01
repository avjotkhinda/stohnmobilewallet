#!/usr/bin/env bash
#
# Prints the standing "no alert channel" configuration gap for the scheduled workflows.
#
# The text lives here because it otherwise exists twice - schedule-watchdog and pin-liveness both
# have to say the same thing - and the two copies drifted three times before this script: different
# settings routes, then a whole paragraph present in one and missing from the other. Each workflow
# passes only the clause that is its own, which failure still turns the run red, so the part a
# reader acts on cannot disagree.
#
# It warns and exits 0 on purpose. A missing channel is a setting, and the run that would report it
# is the run that reports the outage; a red every morning for a setting would hide the failure it
# sits next to. The workflows decide when to run this - always, but in pin-liveness not on a dry run.
#
# Usage: report-missing-alert-channel.sh [--fix-text] "<what still fails this run>"
#
# --fix-text prints only the shared "where to set it" sentences and exits 0, with or without a
# repository name. scripts/notify-pin-liveness.sh reads them from here on the run that had an alert to
# send, so that message and this standing warning carry one copy of the two settings URLs, the
# environment caveat and the alert-test pointer rather than two that can drift apart.
set -euo pipefail

fix_text_only=0
if [[ "${1:-}" == "--fix-text" ]]; then
  fix_text_only=1
  shift
fi

if (( ! fix_text_only )) &&
  [[ -n "${PIN_ALERT_WEBHOOK_URL:-}" || -n "${PIN_ALERT_WEBHOOK_URL_FALLBACK:-}" ||
    -n "${PIN_ALERT_WEBHOOK_URL_VAR:-}" || -n "${PIN_ALERT_WEBHOOK_URL_FALLBACK_VAR:-}" ]]; then
  echo "alert channel: configured"
  exit 0
fi

still_fails=${1:-}
if (( ! fix_text_only )) && [[ -z $still_fails ]]; then
  echo "usage: $0 [--fix-text] \"<what still fails this run>\"" >&2
  exit 2
fi

# Only the warning itself needs the repository name: GitHub resolves an annotation's file and line
# inside the workflow, so that path has to be exact. The shared fix text can fall back to the two tab
# paths, which is all a run outside Actions has to work with.
repo=${GH_REPO:-${GITHUB_REPOSITORY:-}}
if (( ! fix_text_only )); then
  : "${repo:?GH_REPO must name the repository, owner/name}"
fi
origin=${GITHUB_SERVER_URL:-https://github.com}

if [[ -n $repo ]]; then
  new_secret_url="${origin}/${repo}/settings/secrets/actions/new"
  new_variable_url="${origin}/${repo}/settings/variables/actions/new"
  # The page explains the setup, but the question a reader of a scheduled run is actually asking is
  # why this run is amber and what makes one red instead - that is one section of the page. Linking
  # the file leaves them to find it; the fragment is the heading's GitHub anchor, so a renamed
  # heading breaks the link rather than silently landing them somewhere else on the page.
  alerts_section_url="${origin}/${repo}/blob/main/docs/ALERTS.md#red-or-warning-what-the-schedule-checks-actually-decide"
  settings_choices="the repository secret PIN_ALERT_WEBHOOK_URL (${new_secret_url}) or a repository variable of the same name (${new_variable_url})"
else
  new_secret_url=""
  new_variable_url=""
  alerts_section_url="docs/ALERTS.md#red-or-warning-what-the-schedule-checks-actually-decide"
  settings_choices="the repository secret PIN_ALERT_WEBHOOK_URL, or a repository variable of the same name, under Settings -> Secrets and variables -> Actions"
fi

# The three things a reader has to be told, written once: where the value goes, why a correctly named
# one can still be invisible, and how to prove delivery before relying on it. The summary, the
# annotation and --fix-text are all built from these, so a reworded sentence cannot reach one surface
# and not the others.
environment_caveat='It must not be an environment secret or variable: this workflow declares no `environment:`, so one scoped to an environment is invisible to it.'
alert_test='To prove delivery first: Actions -> alert-test -> Run workflow posts one labelled test message; it warns, and stays green, when no channel is set, and goes red only when a configured channel refuses it.'
fix_text="Set ${settings_choices}; optional second route PIN_ALERT_WEBHOOK_URL_FALLBACK, in either tab. ${environment_caveat} ${alert_test} Setup and troubleshooting, starting at the red-versus-warning section: [docs/ALERTS.md](${alerts_section_url})."

if (( fix_text_only )); then
  printf '%s\n' "$fix_text"
  exit 0
fi

# The summary is the run page without opening a log; the annotation is what surfaces in the checks
# list. Both must stand alone, so each names the setting and where to set it.
{
  echo "## No alert channel configured"
  echo
  echo "The missing channel is a gap, not a failure - this step runs even when a check above already failed, so its green says nothing about those checks: read them for their result, and fix this gap on its own."
  echo
  echo 'Set **one** of these two, then re-run this workflow. Both are repository-level, and the name has to match exactly - a near-miss is not read:'
  echo
  echo "1. **Repository secret** \`PIN_ALERT_WEBHOOK_URL\` - ${new_secret_url}"
  echo '   Settings -> Secrets and variables -> Actions -> **Secrets** -> **New repository secret**, name `PIN_ALERT_WEBHOOK_URL`, value = the Slack incoming webhook URL.'
  echo "2. **Repository variable** \`PIN_ALERT_WEBHOOK_URL\` - ${new_variable_url}"
  echo '   Settings -> Secrets and variables -> Actions -> **Variables** -> **New repository variable**, same name and value. A variable delivers too, but anyone with read access to this repository can read it, so the secret is the better home.'
  echo
  echo "$environment_caveat"
  echo
  echo 'Optional second route: `PIN_ALERT_WEBHOOK_URL_FALLBACK` - any webhook that accepts `{"text": ...}`, in either tab.'
  echo
  echo "$alert_test"
  echo
  echo "Full setup and troubleshooting, starting at the red-versus-warning section: [docs/ALERTS.md - Red or warning](${alerts_section_url})"
  echo
  echo 'Once either name exists this step logs `alert channel: configured`; until then the checks above are still reported normally.'
} >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"

# A warning with no file or line is attached to the workflow file at no particular line, which is
# not where the fix is written. The annotation names this script and the line below that writes it,
# so the checks list opens on the sentence to change. The path is the repository-relative one,
# because that is what GitHub resolves; the line is looked up rather than written down, so it
# cannot go stale when this file grows above the warning.
annotation_file=scripts/report-missing-alert-channel.sh
annotation_line=$(awk '/^echo "::warning title=No alert channel configured,/ { print NR; exit }' "${BASH_SOURCE[0]}")
if [[ -z $annotation_line ]]; then
  echo "report-missing-alert-channel: cannot locate its own warning line in $annotation_file" >&2
  exit 1
fi

echo "::warning title=No alert channel configured,file=${annotation_file},line=${annotation_line}::${fix_text} ${still_fails}; only the missing channel is a warning."
exit 0
