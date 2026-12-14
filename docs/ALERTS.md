# Alert channel setup

Three workflows can send a message to a chat channel, all through
`scripts/notify-pin-liveness.sh`:

| Workflow | Schedule | What it sends | Missing channel |
| --- | --- | --- | --- |
| `pin-liveness` | weekly | a dead-pin failure, and the all-clear that closes it | **fails the run** when there is a message to send; otherwise a warning |
| `schedule-watchdog` | daily | a stopped-schedule warning, and its all-clear | warning only |
| `alert-test` | hand-run | one labelled test message | **notice**, run stays green; a refusal from a configured route **fails the run** |

Nothing is sent until one of the names below exists in the repository. The
schedule checks still run and still fail on their own without it; only the chat
message is missing.

## Scheduled runs that send no chat message

Two more workflows run on a schedule and never use the channel. They are left
out of the table above on purpose: neither is an outage that a chat message
would help with, so both report where the result is read.

- **`repository-controls`** — weekly, Mondays at 06:00 UTC, and on demand. A red
  run means a required setting on `main` is missing. `docs/REPOSITORY_CONTROLS.md`
  lists the settings, and a red run is the finding, not a broken workflow.
- **`codeql`** — weekly, Tuesdays at 03:17 UTC, on every push to `main`, on every
  pull request to `main`, and on demand. A red run means the scan could not run:
  the Android build or the upload of the results failed. Findings do not fail the
  run; they are recorded in the repository's **Security** tab, which is where a
  new one is read.

Both send nothing to the chat channel, so a missing `PIN_ALERT_WEBHOOK_URL` is
not a gap for them.

## Add the channel

The quickest route is
`https://github.com/<owner>/<repo>/settings/secrets/actions/new`, or in the UI:
**Settings → Secrets and variables → Actions → Secrets → New repository secret**.

1. **Name**: `PIN_ALERT_WEBHOOK_URL` — exactly this.
2. **Secret**: the webhook URL, for example a Slack incoming webhook.
3. **Add secret**, then re-run `alert-test` to prove delivery.

If you would rather not store it as a secret, the same name as a **repository
variable** works too - see below. Either tab fixes the "No alert channel
configured" warning on the scheduled runs.

**It must be a repository secret, not an environment secret.** The jobs that
read it declare no `environment:`, so an environment secret is invisible to
them and the run behaves as if nothing were configured.

### Which steps read it

Every step that can send a message passes the name through as
`PIN_ALERT_WEBHOOK_URL` (or `PIN_ALERT_WEBHOOK_URL_FALLBACK`) to
`scripts/notify-pin-liveness.sh`; no workflow file holds a URL.

- `pin-liveness`:
  - **Alert the chat channel when a pin is dead**
  - **Tell the chat channel the pins are healthy again**
  - **Record the alert channel in the job summary**
  - **Warn when no alert channel is configured**
  - **Check the schedule watchdog is still running**
- `schedule-watchdog`:
  - **Check the watchdog's own schedule still fires**
  - **Check the weekly schedule still fires**
  - **Warn when no alert channel is configured**
- `alert-test`:
  - **Post a test message to the alert channel**

### Variable instead of secret

A repository **variable** (`Settings → Secrets and variables → Actions →
Variables`, or `https://github.com/<owner>/<repo>/settings/variables/actions/new`)
with the same name is also delivered, because saving the name in the wrong tab
should not cost a silent week. The difference is privacy: anyone
who can read the repository's Actions settings can read a variable. When both
exist the secret is used, and the run summary says which route carried the
message so a variable in the wrong tab is visible rather than merely tolerated.

### Optional second route

`PIN_ALERT_WEBHOOK_URL_FALLBACK` (secret or variable) takes the same kind of
URL. Routes are tried in this order until one answers 2xx:

1. `PIN_ALERT_WEBHOOK_URL` (secret)
2. `PIN_ALERT_WEBHOOK_URL` (variable)
3. `PIN_ALERT_WEBHOOK_URL_FALLBACK` (secret)
4. `PIN_ALERT_WEBHOOK_URL_FALLBACK` (variable)

Two routes mean one broken channel cannot silence the alarm on its own, and a
refusal is reported in the summary rather than swallowed. The body is always
`{"text": ...}`, so the fallback can be another Slack channel or workspace,
Discord, Teams or Google Chat. URLs must be HTTPS; the script refuses anything
else (`refusing to send a runtime pin alert to a non-HTTPS ... webhook`), except
loopback for local testing.

## Prove delivery with `alert-test`

**Actions → alert-test → Run workflow.** It is hand-run only (no schedule, no
issue) and posts one labelled test message through the same script and the same
secret. With a channel configured, green means one of the routes answered 2xx
and the summary names which, and red means every configured route refused it,
with the HTTP code each answered in the log. With no channel configured at all,
the run stays green and prints one `No alert channel configured` warning with
the setup links: that is a setting still to finish, not a broken workflow. Run
it once when setting the channel up, and again after rotating or changing a
webhook.

## Reading a red run

The `schedule-watchdog` run summary and the strict error annotations on
`alert-test` and `pin-liveness` each link here, so a red run can be read from
the run page alone.

- **`alert-test` red** — a configured channel refused the message: the summary
  line starts with `Alert channel: **delivery failed**`, and the log names the
  HTTP code each route answered. A missing channel is not red: it prints the
  `No alert channel configured` warning and the run stays green, because a test
  that goes red before any channel exists would read as a broken workflow.
- **`schedule-watchdog` red** — a schedule really has stopped, or the schedule
  is no longer wired up. The failure is not about the channel; the watchdog
  opens one issue and exits 1 until the schedule fires again. See the next
  section for which of its two checks went red and what threshold it crossed.
- **`schedule-watchdog` run with a warning named "No alert channel
  configured"** — expected when no channel is set, and about the channel only:
  the same run still fails if the schedule itself has stopped. Why it warns
  rather than fails is below.
- **`pin-liveness` red** — either a pinned runtime URL failed its digest check,
  or delivery was refused; the summary separates the two.
- **`pin-liveness` green with a "No alert channel configured" warning** — the
  pins and the schedule are fine; only the chat message is missing. Its sending
  steps are strict, so the same gap turns red only on a run that had something
  to send.

## Red or warning: what the schedule checks actually decide

`schedule-watchdog` runs the *same* age check twice, aimed at two different
schedules. Either one failing is enough to make the run red, so a red daily run
is a statement about a schedule - or about not being able to read one - never
about the channel.

| Step | Watches | Cron | Limit | Red when |
| --- | --- | --- | --- | --- |
| **Check the watchdog's own schedule still fires** (`WATCH_TARGET=watchdog`) | `schedule-watchdog.yml` | daily, `41 5 * * *` | `PIN_WATCHDOG_MAX_AGE_DAYS`, default **3 days** | no scheduled run for more than 3 days |
| **Check the weekly schedule still fires** (the default target) | `pin-liveness.yml` | weekly, `23 6 * * 1` | `PIN_SCHEDULE_MAX_AGE_DAYS`, default **9 days** | no scheduled run for more than 9 days |

Both steps run `scripts/watch-pin-schedule.sh`, and each asks two questions. A
"no" to either exits 1 and fails the step, and with it the run:

1. **Is the schedule still wired up?** `scripts/verify-pin-schedule.sh` reads the
   workflow file for a `cron:` line and asks GitHub for the workflow's `state`.
   `disabled_inactivity` (GitHub disables a schedule after 60 days without
   repository activity), `disabled_manually`, or any unexpected state fails.
2. **Has it actually fired?** The newest run with `event=schedule` is looked up
   and its `created_at` compared with the limit. A hand dispatch is ignored: it
   proves the file parses, not that the cron fires. Ages are whole days and the
   comparison is strictly greater than the limit, so the daily watchdog's 3 days
   allow two missed mornings and the weekly check's 9 days allow one slow Monday,
   while a last run 3 days and 23 hours old still counts as 3 days. A workflow
   that has never fired on schedule is only late once the workflow itself is
   older than the limit, so a check added yesterday is not red on day one.

A failed API call is neither a yes nor a no. When `gh` answers with an error - a
404, an expired token, a 5xx - GitHub never judged the schedule, so that is
reported as **could not check** and the step exits 2 instead of 1. The run is
still red, because a check that did not happen must not pass quietly, but it
opens no issue and sends no message: "the schedule is disabled" is the one thing
it did not establish, and such an issue would close by itself on the next run
that could read GitHub. `scripts/verify-pin-schedule.sh` prints
`PIN SCHEDULE: COULD NOT CHECK: …`, the watchdog adds
`WATCH: could not check …`, and the wiring check keeps its `PIN SCHEDULE: FAIL:`
line for a schedule that really is broken.

The watchdog's own issue lookup follows the same rule, because it is a second call with
its own scope: a token that can read the workflow state can still be refused by the
issues API. That refusal used to end the run with exit 1, the code for "the schedule
stopped", right after the run had shown it firing — and with no line saying why. It is
**could not check** too, and an API error body that arrives with a zero exit is refused
rather than read as an issue number. `scripts/report-pin-liveness.sh`, which maintains
the `[pin-liveness]` issue, behaves the same way: a list it could not read is not "no
incident is open", so it exits 2 and neither opens, updates nor closes an issue.

The writes follow the same rule. An issue `gh issue create` did not open - a refusal, or an
error body that arrived with a zero exit - is reported as what it is, never echoed as an
issue URL, and no issue number is handed on, so the alert carries no link rather than a
broken one. A failed `gh issue comment` or `gh issue close` is never a verdict on the
schedule: on the recovery path the run has just proved the schedule fires, so the watchdog
exits 2 instead of reporting that error as "the schedule stopped", and the issue stays open
for the next run. The watchdog keeps exit 1 when it cannot open the issue of an outage it did
establish, and says the issue was not opened; the report step never exits 1 for a write,
because its failure is in the reporting and not in the check it reports - an issue it could
not open or update ends it with 2.

The log says which question failed and by how much: either the wiring line
(`GitHub disabled this workflow after 60 days…`, `this workflow is disabled
manually`, `declares no schedule cron`) or the age line (`no scheduled run for
N days (limit M); the last was …`).

What a red run does, besides being red: it opens exactly one issue whose title
starts with `[pin-schedule]` (the weekly check) or `[watchdog-schedule]` (its own
schedule), and sends the channel one message the first time. That message repeats
the reason the issue records - the sentence the check printed - so a deleted
cron, a workflow disabled by hand and a schedule that is enabled but stale each
reach the channel as what they are, instead of all three arriving as "GitHub
disabled it for inactivity" and pointing at a repair that would not fix any of
them. While that issue stays open, later runs are still red but send nothing
new, so a long outage does not cost one message per morning. When the schedule fires again the issue
is closed, an all-clear is sent, and the run goes green.

The weekly `pin-liveness` run performs the watchdog check too
(`WATCH_TARGET=watchdog`), so a daily watchdog whose own cron stopped is still
named within a week. The two schedules only fall quiet together through
repository-wide inactivity, which no schedule inside the repository can report
on.

### Why a missing channel is a warning, not a failure

A missing alert channel is a *setting*, and the run that would tell you about it
is the same run that reports the outage. Making it red too would put a red on
the run page every single morning - or every week for `pin-liveness`, whose red
is about a dead pin - and a red that repeats without news is how the real outage
gets ignored. So the channel gap lives in its own step in both scheduled
workflows, **Warn when no alert channel is configured**. It runs with
`if: always()` (and, in `pin-liveness`, only outside a dry run), so it is named
on the same run that just went red rather than hiding behind the outage that run
was about. It then prints one annotation titled `No alert channel configured`
and a run summary holding the exact fix, and exits 0, so the gap is visible on
every run without borrowing the schedule's signal. One script prints all of it,
`scripts/report-missing-alert-channel.sh`, so the two workflows cannot disagree;
each passes only its own sentence naming what still fails the run. The summary
and the annotation both give:

- the exact name `PIN_ALERT_WEBHOOK_URL`, with the settings URL for the secret
  tab and the one for the variable tab, so the fix is one click away;
- the repository-versus-environment caveat: neither job declares `environment:`,
  so an environment-scoped name is invisible to it and behaves exactly like no
  setting at all;
- the `alert-test` workflow, to prove delivery before relying on the channel;
- the link back to this page.

Hence the two outcomes in the table: the weekly check sends only from **Alert
the chat channel when a pin is dead** and **Tell the chat channel the pins are
healthy again**, which run only when a pin failed or just recovered. A missing
channel therefore fails that run exactly when there was something to send, and
a routine green week carries the watchdog's warning instead.

`alert-test` is strict about delivery (`PIN_ALERT_STRICT=1`): proving that a
configured channel accepts a message is its whole job, so a refusal is red
there. Its one exception is the missing channel itself
(`PIN_ALERT_MISSING_IS_NOTICE=1`): with nothing configured there is nothing to
prove yet, so it warns and the run stays green. Delivery failures inside a
schedule check are warnings as well — `scripts/notify-pin-liveness.sh` warns and
exits 0 unless strict — so a refused message never turns a schedule run red on
its own. A red `schedule-watchdog` run is only ever the checks' verdict about a
schedule.

## Troubleshooting

- **"No alert channel configured" although a secret exists.** Check the exact
  name, then check whether it was saved as an *environment* secret. The log
  attempts one best-effort probe of the repository's secret names and reports a
  similar name when it finds one.
  That probe needs a token that can read the secret list - `Secrets: read` on a
  fine-grained token, or an admin's - and a workflow run cannot have one:
  `GITHUB_TOKEN` is never granted that permission, so the probe stays silent
  there rather than guessing. Confirm the exact names locally with
  `gh secret list --repo avjotkhinda/stohnmobilewallet`.
- **Every route answered a non-2xx.** A revoked webhook, or one copied from a
  different workspace, answers a 4xx (Slack reports `no_service`); a Slack
  channel the app was removed from refuses with `403`. Rotate the webhook in the
  chat app, then update the secret.
- **Sending from a terminal.** Running
  `PIN_ALERT_WEBHOOK_URL=... bash scripts/notify-pin-liveness.sh test ""` by hand
  warns instead of failing on a delivery problem, so a chat issue never looks
  like a code issue. Add `PIN_ALERT_STRICT=1` to make it fail like CI does.
- **A workflow stopped firing.** GitHub schedules only from the default branch
  and disables a schedule after 60 days without repository activity. Re-enable
  it from the Actions tab, or push any commit to restore it. The watchdog
  tracks the weekly schedule as `[pin-schedule]` and its own as
  `[watchdog-schedule]`; pin failures use `[pin-liveness]`.

To see the verdict the watchdog would report — both questions, without touching
GitHub, an issue or the channel:

```bash
WATCH_DRY_RUN=1 bash scripts/watch-pin-schedule.sh
```

Never commit a webhook URL, paste it into an issue, or put it in a workflow
file: it belongs in the repository secret, and a leaked one should be rotated
in the chat app rather than merely deleted.
