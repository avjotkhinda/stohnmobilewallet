#!/usr/bin/env bash
set -euo pipefail
# Fails when a pinned action in .github/workflows/ still runs on a deprecated Node.js runtime.
#
# Pinning an action to a commit says which code runs, not which runtime it needs, so a pin can be
# perfectly immutable and still name a release that runs on node20. That is how the node20
# deprecation arrived here: every job carried the runner's warning for months, and nothing in the
# build failed - the warnings were only visible on the run page, one annotation per job, until
# someone thought to look. Pins alone cannot catch the next one for the same reason, and neither
# can a comment beside the pin: a bump that lands an older release is exactly the change that
# leaves the comment looking right.
#
# So this reads the runtime from the action itself, at the pinned commit: the `runs.using:` value
# in the action.yml the pin resolves to, fetched from raw.githubusercontent.com. Anything that
# still declares node12, node16 or node20 fails the step, naming the action, its pinned version
# comment and its replacement. Locally pinned paths (./...) and docker:// images are not Node.js
# actions and are skipped; a composite action reports no runtime of its own, so it is skipped too -
# the actions it calls are only visible when they are pinned in this repository.
#
# The fetch has to succeed for the answer to mean anything: three attempts, then a failure, because
# "could not read the runtime" is not the same as "runs on node24" and must not pass as if it were.
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

python3 - <<'PY'
import glob
import os
import re
import sys
import time
import urllib.error
import urllib.request

DEPRECATED = {
    "node12": "node20",
    "node16": "node24",
    "node20": "node24",
}
# A pin is `uses: owner/repo[/sub/path]@<commit> # vX.Y.Z`; the comment is the only place the
# release is written down, so it is what a bump has to change.
USES = re.compile(r"^\s*(?:-\s*)?uses:\s*([^\s#]+)\s*(?:#\s*(\S+))?")
RUNS = re.compile(r"^runs:\s*$", re.M)
USING = re.compile(r"^[ \t]+using:\s*['\"]?([A-Za-z0-9_.-]+)", re.M)

token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or ""

fetched = {}
failures = []


def fail(message):
    failures.append(message)


def fetch(url):
    """The action.yml text at that URL, or None after the retries are spent."""
    if url in fetched:
        return fetched[url]
    request = urllib.request.Request(url, headers={"User-Agent": "verify-action-runtimes"})
    if token:
        request.add_header("Authorization", "Bearer " + token)
    text = None
    # 404 is deterministic for a given commit, so it is not retried; everything else (5xx,
    # timeouts, connection resets, 429) is transient and gets a few attempts with backoff,
    # because a single blip must not fail the whole build, but "could not read" must not pass.
    for attempt in range(5):
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                text = response.read().decode("utf-8", "replace")
            break
        except urllib.error.HTTPError as error:
            if error.code == 404:
                text = None
                break
            if error.code == 429:
                retry_after = error.headers.get("Retry-After") if error.headers else None
                delay = float(retry_after) if retry_after and retry_after.isdigit() else (2 ** attempt)
                if attempt < 4:
                    time.sleep(min(delay, 30))
                    continue
            if attempt == 4:
                print(f"could not read {url}: HTTP {error.code}", file=sys.stderr)
                text = None
                break
            time.sleep(min(2 ** attempt, 8))
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            if attempt == 4:
                print(f"could not read {url}: {error}", file=sys.stderr)
                text = None
                break
            time.sleep(min(2 ** attempt, 8))
    fetched[url] = text
    return text


def action_yaml(owner, repo, sha, sub):
    """(text, url) for the action.yml of a pin, falling back to action.yaml."""
    prefix = f"https://raw.githubusercontent.com/{owner}/{repo}/{sha}/"
    if sub:
        prefix += sub.rstrip("/") + "/"
    for name in ("action.yml", "action.yaml"):
        url = prefix + name
        text = fetch(url)
        if text is not None:
            return text, url
    return None, prefix + "action.yml/action.yaml"


def runtime_of(text):
    match = RUNS.search(text)
    if not match:
        return None
    using = USING.search(text[match.end():])
    return using.group(1) if using else None


pins = []
for path in sorted(glob.glob(".github/workflows/*.yml")):
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            match = USES.match(line)
            if not match:
                continue
            pins.append((path, number, match.group(1).strip("'\""), match.group(2) or ""))

seen = {}
checked = 0
for path, number, ref, version in pins:
    if ref.startswith("./") or ref.startswith("docker://"):
        continue
    if "@" not in ref:
        fail(f"{path}:{number} runs {ref} without a commit pin; the runtime cannot be read from a tag")
        continue
    target, sha = ref.rsplit("@", 1)
    parts = target.split("/")
    if len(parts) < 2:
        fail(f"{path}:{number} names {ref}, which is not owner/repo@commit")
        continue
    owner, repo = parts[0], parts[1]
    sub = "/".join(parts[2:])
    key = (owner, repo, sha, sub)
    if key not in seen:
        text, url = action_yaml(owner, repo, sha, sub)
        seen[key] = (text, url)
    text, url = seen[key]
    where = f"{owner}/{repo}{'/' + sub if sub else ''} @ {sha[:8]}{' ' + version if version else ''}"
    if text is None:
        fail(f"{path}:{number} {where}: could not read {url}; the runtime is unchecked, not current")
        continue
    using = runtime_of(text)
    if using is None:
        fail(f"{path}:{number} {where}: {url} declares no runs.using, so the runtime is unchecked")
        continue
    if using in DEPRECATED:
        replacement = DEPRECATED[using]
        fail(
            f"{path}:{number} {where}: runs on {using}, which GitHub's runners now flag as "
            f"deprecated; bump this pin to a release that declares {replacement} and update the "
            f"version comment beside it"
        )
        continue
    checked += 1

if failures:
    print(f"ACTION RUNTIMES: FAIL: {len(failures)} pinned action(s) not on a current Node.js runtime:", file=sys.stderr)
    for failure in failures:
        print(f"  {failure}", file=sys.stderr)
    sys.exit(1)

print(
    f"ACTION RUNTIMES: PASS: {checked} pinned action run(s) checked in "
    f"{len({path for path, _number, _ref, _version in pins})} workflow file(s), none on a "
    f"deprecated Node.js runtime"
)
PY
