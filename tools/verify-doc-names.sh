#!/usr/bin/env bash
set -euo pipefail
# Fails when a page tells the reader to use a name that no longer exists.
#
# ALERTS.md is not the only page written by hand. BUILD.md tells people which scripts to run and
# which workflow and job produce a release; ARCHITECTURE.md and ROADMAP.md name the same scripts
# from a different angle. None of those names is generated, so renaming a script or a workflow
# leaves the page pointing at something that is not there - a reader runs a missing file, or goes
# looking for a job that was renamed - and no compiler, link checker or test notices. ALERTS.md's
# workflow table and step list already have their own checker; this is the same idea for the rest.
#
# Three kinds of check:
#   * script names. Every "scripts/..." or "tools/..." path has to exist, and every bare
#     "foo.sh"/"foo.py" has to resolve under scripts/ or tools/, because a page that says
#     "run verify-restore-path.sh" is just as broken when the file is gone. This covers all pages,
#     including ALERTS.md, which names the alert scripts in prose.
#   * names that mean a workflow, a job or a step. These are listed by hand with the page that uses
#     them and the workflow they belong to. A rename on either side fails: the page stops naming
#     the entry (so the list is no longer checking what a reader sees) or the workflow no longer
#     has it. Free prose is deliberately not guessed at - "Keystore decode" in BUILD.md describes a
#     step without being its name - so only the names a reader would search the Actions tab for are
#     here.
#   * job completeness for the android-build workflow. Every job that workflow defines has
#     to be named by each page that lists android-build jobs, so a page that drops one (a
#     stale "two jobs" row, a missing list item) fails too.


root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

python3 - <<'PY'
import glob
import os
import re
import sys

docs = {
    os.path.basename(path): open(path, encoding="utf-8").read()
    for path in sorted(glob.glob("docs/*.md"))
}
failures = []
checked = 0


def fail(message):
    failures.append(message)


# 1. Script names, with or without their directory. A path is unambiguous; a bare name is resolved
# the way a reader would have to, by trying the two directories the project keeps scripts in.
PATH = re.compile(r"(?<![\w./-])((?:scripts|tools)/[A-Za-z0-9_][A-Za-z0-9_./-]*\.(?:sh|py))(?![\w.-])")
BARE = re.compile(r"(?<![\w./-])([A-Za-z0-9_][A-Za-z0-9_.-]*\.(?:sh|py))(?![\w.-])")
WORKFLOW_PATH = re.compile(r"(?<![\w./-])(\.github/workflows/[A-Za-z0-9_.-]+\.yml)(?![\w.-])")

for name, text in docs.items():
    for path in sorted(set(PATH.findall(text))):
        checked += 1
        if not os.path.isfile(path):
            fail(f"{name} names {path}, which does not exist; a renamed or deleted script leaves "
                 f"the page telling the reader to run nothing")
    for bare in sorted(set(BARE.findall(text))):
        checked += 1
        candidates = (os.path.join("scripts", bare), os.path.join("tools", bare), bare)
        if not any(os.path.isfile(candidate) for candidate in candidates):
            fail(f"{name} names {bare}, and no scripts/ or tools/ file has that name")
    for path in sorted(set(WORKFLOW_PATH.findall(text))):
        checked += 1
        if not os.path.isfile(path):
            fail(f"{name} links {path}, which does not exist")


# Some scripts are the only way to check something a page describes, and nothing imports them, so a
# page that stops naming one leaves the reader with no route to the check at all - and the loops
# above would pass, because they only test the names a page still has. These have to be named by at
# least one page and to exist, so a rename has to update the page and this list together.
REQUIRED_SCRIPTS = [
    # The offline identity archive check, described in BUILD.md: the archive is the only copy of the
    # keystore and signing key, and this is the one script that lists it instead of trusting a note.
    "scripts/verify-identity-archive.sh",
    # The same check for a passphrase the operator holds, which keeps it off the command line.
    "scripts/verify-identity-archive-prompt.sh",
]
for required in REQUIRED_SCRIPTS:
    checked += 1
    if not os.path.isfile(required):
        fail(f"{required} is required by this check but does not exist; a rename has to update both "
             f"this list and the page that names it")
    elif not any(required in text for text in docs.values()):
        fail(f"no page under docs/ names {required}, so a reader is never pointed at it and this "
             f"check would keep passing after the pages dropped the name")


def job_names(workflow):
    """The job ids under `jobs:`, stopping at the next top-level key.

    Read from the `jobs:` line rather than every two-space key: `on:` also has indented keys
    (`push`, `pull_request`), and those are triggers, not jobs a reader could look for.
    """
    lines = workflow.splitlines()
    try:
        start = next(index for index, line in enumerate(lines) if line.rstrip() == "jobs:")
    except StopIteration:
        return set()
    names = set()
    for line in lines[start + 1:]:
        if line and not line.startswith(" "):
            break
        match = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if match:
            names.add(match.group(1))
    return names


def step_names(workflow):
    return {
        match.group(1).strip()
        for match in re.finditer(r"^\s*-\s+name:\s*(.+?)\s*$", workflow, re.M)
    }


# (page, the name the page uses, workflow file, what the name means)
EXPECTED = [
    ("BUILD.md", "android-build", "android-build.yml", "workflow"),
    ("BUILD.md", "pin-liveness", "pin-liveness.yml", "workflow"),
    ("BUILD.md", "schedule-watchdog", "schedule-watchdog.yml", "workflow"),
    ("BUILD.md", "alert-test", "alert-test.yml", "workflow"),
    ("BUILD.md", "build", "android-build.yml", "job"),
    ("BUILD.md", "release", "android-build.yml", "job"),
    ("BUILD.md", "metadata-minimal", "android-build.yml", "job"),
    ("BUILD.md", "release-smoke", "android-build.yml", "job"),
    ("BUILD.md", "reproducibility", "android-build.yml", "job"),
    ("BUILD.md", "reproducibility-compare", "android-build.yml", "job"),
    ("BUILD.md", "Build pinned PRoot Android bundle", "android-build.yml", "step"),
    ("ROADMAP.md", "build", "android-build.yml", "job"),
    ("ROADMAP.md", "release", "android-build.yml", "job"),
    ("ROADMAP.md", "metadata-minimal", "android-build.yml", "job"),
    ("ROADMAP.md", "release-smoke", "android-build.yml", "job"),
    ("ROADMAP.md", "reproducibility", "android-build.yml", "job"),
    ("ROADMAP.md", "reproducibility-compare", "android-build.yml", "job"),
]

bodies = {}
for doc, literal, workflow, kind in EXPECTED:
    checked += 1
    text = docs.get(doc)
    if text is None:
        fail(f"{doc} is missing, so its reference to {literal!r} cannot be checked")
        continue
    # The other direction: if the page stops naming it, this list is checking something no reader
    # sees any more, and would keep passing on a name the page has already replaced.
    if literal not in text:
        fail(f"{doc} no longer names {literal!r}, so this check is stale; update the page and this "
             f"list together")
        continue

    path = os.path.join(".github/workflows", workflow)
    if kind == "workflow":
        if not os.path.isfile(path):
            fail(f"{doc} names the workflow {literal!r}, but {path} does not exist")
        continue
    if not os.path.isfile(path):
        fail(f"{doc} names {literal!r} in {workflow}, but that workflow file does not exist")
        continue
    body = bodies.setdefault(path, open(path, encoding="utf-8").read())
    if kind == "job":
        if literal not in job_names(body):
            fail(f"{doc} names the {workflow} job {literal!r}, but that file has no such job")
    elif kind == "step":
        if literal not in step_names(body):
            fail(f"{doc} quotes {workflow} step {literal!r}, but no step has that name")


# Every job the android-build workflow defines has to be named by each page that lists
# android-build jobs, so a page that drops one (a stale "two jobs" row, a missing list
# item) fails too.
android_build_path = os.path.join(".github", "workflows", "android-build.yml")
job_list_pages = sorted(
    {doc for doc, literal, workflow, kind in EXPECTED if workflow == "android-build.yml" and kind == "job"}
)
if os.path.isfile(android_build_path):
    android_build_jobs = job_names(open(android_build_path, encoding="utf-8").read())
    for page in job_list_pages:
        text = docs.get(page)
        if text is None:
            continue
        for job in sorted(android_build_jobs):
            checked += 1
            if re.search(r"(?<![\w-])" + re.escape(job) + r"(?![\w-])", text) is None:
                fail(f"{page} does not name the android-build job {job!r}, so it lists fewer android-build jobs than the workflow defines")

if failures:
    print(f"DOC NAMES: FAIL: {len(failures)} name(s) do not resolve:", file=sys.stderr)
    for failure in failures:
        print(f"  {failure}", file=sys.stderr)
    sys.exit(1)

print(f"DOC NAMES: PASS: {checked} name(s) across {len(docs)} page(s) resolve")
PY
