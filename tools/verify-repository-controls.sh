#!/usr/bin/env bash
set -euo pipefail
# Findings F-10 and F-11 from the deep audit: main was unprotected, and a commit that reached main
# did not have to be signed. Both are repository settings, so no source change can turn them on -
# but a source change can find out whether they are on, and that is what this does.
#
# It reads `main`'s protection from the API and checks the settings a wallet repository needs:
#
#   F-10  branch protection   a pull request with an approving review before merge, code-owner
#                             review, stale approvals dismissed, the CI checks required (and the
#                             branch up to date first), conversation resolution, no force pushes, no
#                             branch deletion, and the rule binding on administrators too.
#   F-11  signed commits      every commit on `main` carries a signature GitHub can verify.
#
# Either the classic branch protection rule or a ruleset counts, because GitHub's own guidance is
# to use rulesets now; the report says which one answered.
#
# usage: verify-repository-controls.sh [--repo owner/name] [--branch main]
#                                     [--record --signed true|false]
#
# --record is the narrower question the release job asks before it builds anything: it commits the
# release record on a branch and offers it as a pull request, so it needs to know whether such a
# commit can pass the pull request at all. It fails when `main` requires signatures the job cannot
# produce, which would leave an unsigned commit that no review can merge. A pull request
# requirement is what the job now works with rather than against, so it is reported, not failed.
# When the settings cannot be read it says so and lets GitHub decide, because the pull request's own
# checks are the authority and this is only an early warning.
#
# A 401 or 403 is reported as could-not-check rather than as passing. The read is tried without
# authentication first, then with GH_TOKEN, because the protection endpoint refuses an anonymous
# caller on some repositories; a private repository needs a token with administration: read.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

repo="${GITHUB_REPOSITORY:-avjotkhinda/stohnmobilewallet}"
branch="main"
mode="audit"
signed="false"
while [ $# -gt 0 ]; do
  case "$1" in
    --repo) repo=${2:?--repo needs owner/name}; shift 2 ;;
    --branch) branch=${2:?--branch needs a name}; shift 2 ;;
    --record) mode="record"; shift ;;
    --signed) signed=${2:?--signed needs true or false}; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

api="${GH_API_URL:-https://api.github.com}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

request() { # <path> <out> <accept> <auth: yes|no> -> prints the HTTP status
  local path=$1 out=$2 accept=$3 auth=$4 headers=()
  [ "$auth" = "yes" ] && headers=(-H "Authorization: Bearer $GH_TOKEN")
  curl -sS -o "$out" -w '%{http_code}' \
    -H 'X-GitHub-Api-Version: 2022-11-28' -H "Accept: $accept" \
    "${headers[@]}" "$api$path" 2>/dev/null || true
}

fetch() { # <path> <out> [accept] -> prints the HTTP status
  local path=$1 out=$2 accept=${3:-application/vnd.github+json} code
  code=$(request "$path" "$out" "$accept" no)
  # A public repository answers without a token, but not every endpoint does: the protection read
  # answers 401 or 404 until it gets one, so a token is retried on all three.
  if [ -n "${GH_TOKEN:-}" ]; then
    case "$code" in
      401|403|404) code=$(request "$path" "$out" "$accept" yes) ;;
    esac
  fi
  printf '%s' "$code"
}

protection_status="$(fetch "/repos/$repo/branches/$branch/protection" "$work/protection.json")"
[ "$protection_status" = "200" ] || : > "$work/protection.json"

ruleset_status="$(fetch "/repos/$repo/rulesets" "$work/ruleset-list.json")"
: > "$work/rulesets.json"
detail_failures="$work/ruleset-detail-failures"
: > "$detail_failures"
if [ "$ruleset_status" = "200" ]; then
  # The listing carries the rule names but not their parameters, so each ruleset that covers the
  # branch is read in full. A ruleset that does not apply to `main` is skipped.
  python3 - "$work/ruleset-list.json" "$branch" > "$work/ids" <<'PY'
import json
import sys

try:
    rulesets = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    sys.exit(0)
branch = sys.argv[2]
for ruleset in rulesets if isinstance(rulesets, list) else []:
    if ruleset.get("target") != "branch" or ruleset.get("enforcement") != "active":
        continue
    # The list endpoint does not always carry `conditions`, so a ruleset that targets this
    # branch would be dropped here and the repository reported as having no ruleset at all.
    # Collect every active branch ruleset and let the full payload decide whether it applies.
    if "id" in ruleset:
        print(ruleset["id"])
PY
  while IFS= read -r id; do
    [ -n "$id" ] || continue
    detail_status="$(fetch "/repos/$repo/rulesets/$id" "$work/ruleset-$id.json")"
    if [ "$detail_status" = "200" ]; then
      cat "$work/ruleset-$id.json" >> "$work/rulesets.json"
      echo >> "$work/rulesets.json"
    else
      printf '%s (HTTP %s)\n' "$id" "$detail_status" >> "$detail_failures"
    fi
  done < "$work/ids"
fi

signed_status="$(fetch "/repos/$repo/branches/$branch/protection/required_signatures" "$work/signatures.json")"
[ "$signed_status" = "200" ] || : > "$work/signatures.json"

python3 - "$mode" "$signed" "$work/protection.json" "$work/signatures.json" \
  "$work/rulesets.json" "$protection_status" "$signed_status" "$ruleset_status" \
  "$repo" "$branch" "$detail_failures" <<'PY'
import json
import sys

(mode, signed_flag, protection_path, signatures_path, rulesets_path,
 protection_status, signed_status, ruleset_status, repo, branch,
 detail_failures_path) = sys.argv[1:12]
signed_configured = signed_flag == "true"


def load(path, list_of_lines=False):
    try:
        with open(path, encoding="utf-8") as source:
            text = source.read().strip()
    except OSError:
        return None
    if not text:
        return None
    try:
        if list_of_lines:
            return [json.loads(line) for line in text.splitlines() if line.strip()]
        return json.loads(text)
    except json.JSONDecodeError:
        return None


protection = load(protection_path)
signatures = load(signatures_path)
rulesets = load(rulesets_path, list_of_lines=True) or []
try:
    with open(detail_failures_path, encoding="utf-8") as source:
        ruleset_detail_failures = [line.strip() for line in source if line.strip()]
except OSError:
    ruleset_detail_failures = []

settings_url = f"https://github.com/{repo}/settings/branches"
rules_url = f"https://github.com/{repo}/settings/rules"

# The jobs a pull request must pass. These are the three that run on every pull request; `release`
# and `reproducibility*` only run after a signed release, so requiring them would block every merge.
required_checks = ["build", "release-smoke", "Verification metadata is minimal and complete"]

findings = []


def finding(ok, text, fix):
    findings.append({"ok": ok, "text": text, "fix": fix})


def flat(value, *path):
    for key in path:
        if not isinstance(value, dict):
            return None
        value = value.get(key)
    return value


# The ruleset view, reduced to what the two findings care about.
rules = {}
bypass = []
for ruleset in rulesets:
    if not isinstance(ruleset, dict):
        continue
    # A ruleset read in full still has to target this branch; the list filter above is
    # deliberately loose, so drop the ones that do not apply here.
    refs = (ruleset.get("conditions") or {}).get("ref_name") or {}
    includes = refs.get("include") or []
    if includes and not ("~DEFAULT_BRANCH" in includes
                        or f"refs/heads/{branch}" in includes
                        or "~ALL" in includes):
        continue
    for rule in ruleset.get("rules") or []:
        rules.setdefault(rule.get("type"), rule.get("parameters") or {})
    for actor in ruleset.get("bypass_actors") or []:
        bypass.append(actor.get("actor_type", "unknown"))

has_protection = isinstance(protection, dict)
has_ruleset = bool(rules)
requires_signature = bool(flat(signatures, "enabled")) or "required_signatures" in rules
# A review requirement the release workflow is allowed to bypass is not a blocker; the bypass is
# the decision docs/REPOSITORY_CONTROLS.md asks the maintainer to make deliberately.
allowances = flat(protection, "required_pull_request_reviews", "bypass_pull_request_allowances") or {}
has_bypass = any(allowances.get(kind) for kind in ("apps", "users", "teams")) or bool(bypass)
requires_review = (bool(has_protection and flat(protection, "required_pull_request_reviews"))
                   or "pull_request" in rules) and not has_bypass

if mode == "record":
    unreadable = []
    if protection_status not in ("200", "404"):
        unreadable.append(f"the branch protection endpoint answered HTTP {protection_status}")
    if ruleset_status != "200":
        unreadable.append(f"the rulesets endpoint answered HTTP {ruleset_status}")
    if ruleset_detail_failures:
        unreadable.append("ruleset details could not be read: "
                          + ", ".join(ruleset_detail_failures))
    if not unreadable and signed_status not in ("200", "404") and not has_ruleset:
        unreadable.append(f"the signed-commit endpoint answered HTTP {signed_status}")
    if unreadable:
        # Not a gate: the workflow's commit signing gate and the pull request's own checks still
        # decide. It must never read as PASS, because a ruleset that could not be read may hold
        # the signed-commit requirement.
        print(f"RELEASE RECORD PR: COULD NOT CHECK: the protection settings of {repo}@{branch} "
              "could not be checked: " + "; ".join(unreadable)
              + ". The commit signing gate and the pull request's checks still apply.")
        sys.exit(0)
    problems = []
    if requires_signature and not signed_configured:
        problems.append(
            f"{branch} requires signed commits and this job has no signing key, so its record "
            "commit would fail the pull request it opened and could never merge.\n"
            "  Set STOHN_COMMIT_SIGNING_KEY to an OpenSSH private key whose public half is on the "
            "account the record commit is attributed to."
        )
    if problems:
        print(f"RELEASE RECORD PR: FAIL: the release record cannot pass a pull request into {branch}:",
              file=sys.stderr)
        for problem in problems:
            print(f"  {problem}", file=sys.stderr)
        sys.exit(1)
    print(f"RELEASE RECORD PR: PASS: a signed record commit can pass a pull request into {branch} "
          f"(signed commits required: {str(requires_signature).lower()}, signing key present: "
          f"{str(signed_configured).lower()}, review required: {str(requires_review).lower()})")
    sys.exit(0)

# --- F-10: branch protection ----------------------------------------------------------------
if ruleset_status != "200" or ruleset_detail_failures:
    detail = ""
    if ruleset_detail_failures:
        detail = "; ruleset detail reads failed: " + ", ".join(ruleset_detail_failures)
    sys.exit(
        "REPOSITORY CONTROLS: COULD NOT CHECK: the rulesets of "
        f"{repo}@{branch} could not be read (HTTP {ruleset_status} for the ruleset list{detail}).\n"
        "  A token needs read access to repository rulesets (administration: read for a classic token).\n"
        "  Until the rulesets can be read, this check cannot tell whether a rule requires signed commits."
    )
if has_protection:
    reviews = protection.get("required_pull_request_reviews") or {}
    status_checks = protection.get("required_status_checks") or {}
    contexts = list(status_checks.get("contexts") or [])
    contexts += [entry.get("context") for entry in status_checks.get("checks") or []
                 if isinstance(entry, dict)]
    source = f"the branch protection rule on {branch}"
    finding(
        int(reviews.get("required_approving_review_count") or 0) >= 1,
        f"a pull request needs {int(reviews.get('required_approving_review_count') or 0)} "
        f"approving review(s) before merge (1 or more needed)",
        f"Settings → Branches → {branch} → Require a pull request before merging, "
        "Required approvals: 1 or more",
    )
    finding(
        bool(reviews.get("dismiss_stale_reviews")),
        "stale approvals are dismissed when new commits are pushed",
        f"Settings → Branches → {branch} → Dismiss stale pull request approvals",
    )
    finding(
        bool(reviews.get("require_code_owner_reviews")),
        "a code owner must approve (CODEOWNERS names the security-sensitive paths)",
        f"Settings → Branches → {branch} → Require review from Code Owners",
    )
    missing_checks = [check for check in required_checks if check not in contexts]
    finding(
        not missing_checks,
        "the pull-request checks are required: " + ", ".join(required_checks),
        f"Settings → Branches → {branch} → Require status checks to pass; missing: "
        + (", ".join(missing_checks) or "none"),
    )
    finding(
        bool(status_checks.get("strict")),
        "the branch must be up to date with main before merge",
        f"Settings → Branches → {branch} → Require branches to be up to date before merging",
    )
    finding(
        bool(flat(protection, "required_conversation_resolution", "enabled")),
        "every review conversation must be resolved before merge",
        f"Settings → Branches → {branch} → Require conversation resolution before merging",
    )
    finding(
        not bool(flat(protection, "allow_force_pushes", "enabled")),
        "force pushes to main are refused",
        f"Settings → Branches → {branch} → Do not allow force pushes",
    )
    finding(
        not bool(flat(protection, "allow_deletions", "enabled")),
        "main cannot be deleted",
        f"Settings → Branches → {branch} → Do not allow deletions",
    )
    finding(
        bool(flat(protection, "enforce_admins", "enabled")),
        "the rule binds administrators too",
        f"Settings → Branches → {branch} → Do not allow bypassing the above settings",
    )
elif has_ruleset:
    pull_request = rules.get("pull_request") or {}
    status_checks = rules.get("required_status_checks") or {}
    contexts = [entry.get("context") for entry in status_checks.get("required_status_checks") or []
                if isinstance(entry, dict)]
    source = "the ruleset that targets " + branch
    finding(
        "pull_request" in rules
        and int(pull_request.get("required_approving_review_count") or 0) >= 1,
        "a pull request needs 1 or more approving review(s) before merge",
        "Rules → the rule that targets the default branch → Require a pull request before merging, "
        "Required approvals: 1 or more",
    )
    finding(
        "pull_request" in rules and bool(pull_request.get("dismiss_stale_reviews_on_push")),
        "stale approvals are dismissed when new commits are pushed",
        "Rules → Dismiss stale pull request approvals when new commits are pushed",
    )
    finding(
        "pull_request" in rules and bool(pull_request.get("require_code_owner_review")),
        "a code owner must approve (CODEOWNERS names the security-sensitive paths)",
        "Rules → Require review from Code Owners",
    )
    missing_checks = [check for check in required_checks if check not in contexts]
    finding(
        not missing_checks,
        "the pull-request checks are required: " + ", ".join(required_checks),
        "Rules → Require status checks to pass; missing: " + (", ".join(missing_checks) or "none"),
    )
    finding(
        "required_status_checks" in rules
        and bool(status_checks.get("strict_required_status_checks_policy")),
        "the branch must be up to date with main before merge",
        "Rules → Require branches to be up to date before merging",
    )
    finding(
        "non_fast_forward" in rules,
        "force pushes to main are refused",
        "Rules → Block force pushes",
    )
    finding(
        "deletion" in rules,
        "main cannot be deleted",
        "Rules → Restrict deletions",
    )
    if bypass:
        finding(
            False,
            "the ruleset can be bypassed by: " + ", ".join(sorted(set(bypass)))
            + " (a bypass for the release job's record commit is expected)",
            "Rules → Bypass list; keep it to the release workflow's identity, not the repository "
            "admin role and not a person",
        )
else:
    if protection_status not in ("200", "404"):
        sys.exit(
            "REPOSITORY CONTROLS: COULD NOT CHECK: the protection settings of "
            f"{repo}@{branch} could not be read (HTTP {protection_status} for the branch, "
            f"{ruleset_status} for the rulesets).\n"
            "  A private repository needs a token with administration: read; a public one needs no\n"
            "  token at all. A 403 means the credentials were refused, not that a rule is missing."
        )
    source = "no rule at all"
    finding(False, f"{branch} has no branch protection rule and no active ruleset",
            f"Settings → Branches → Add branch protection rule, or Settings → Rules → New ruleset")

# --- F-11: signed commits -------------------------------------------------------------------
if signed_status not in ("200", "404") and not has_ruleset:
    sys.exit(
        "REPOSITORY CONTROLS: COULD NOT CHECK: the signed-commit requirement of "
        f"{repo}@{branch} could not be read (HTTP {signed_status})."
    )
finding(
    requires_signature,
    "every commit on main must carry a signature GitHub can verify",
    f"Settings → Branches → {branch} → Require signed commits, or Rules → Require signed commits",
)

failed = [item for item in findings if not item["ok"]]
if failed:
    print(f"REPOSITORY CONTROLS: FAIL: {len(failed)} of {len(findings)} settings are not in place "
          f"({source})", file=sys.stderr)
    for item in findings:
        mark = "ok  " if item["ok"] else "MISS"
        print(f"  [{mark}] {item['text']}", file=sys.stderr)
        if not item["ok"]:
            print(f"         fix: {item['fix']}", file=sys.stderr)
    if has_protection:
        print(f"  Settings page: {settings_url}", file=sys.stderr)
    print(f"  Rules page:    {rules_url}", file=sys.stderr)
    print("  These are repository settings: no source change can turn them on, so this check stays "
          "red until a maintainer changes them. docs/REPOSITORY_CONTROLS.md lists every one.",
          file=sys.stderr)
    sys.exit(1)

print(f"REPOSITORY CONTROLS: PASS: {len(findings)} settings hold on {repo}@{branch} ({source})")
PY
