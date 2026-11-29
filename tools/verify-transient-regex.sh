#!/usr/bin/env bash
set -euo pipefail
# Fails when the two transient-failure retry regexes disagree.
#
# Both resolution gates - resolve-every-configuration.sh and verify-metadata-minimal.sh - retry a
# whole Gradle resolution when, and only when, the log names a network cause. Each carries its own
# copy of that cause list because neither script can source the other: one is a gate that runs
# first, the other deletes and regenerates verification-metadata.xml, and a shared file would have
# to be shipped to both. The copies are kept equal by a comment on each, which is no guard at all:
# add a cause to one side and that gate retries a failure the other still reports on the first
# attempt, so the same flaky fetch is transient in one job and fatal in the other.
#
# The comparison is over the regex's top-level alternatives, not its bytes. The two copies are
# already written in a different order, and order cannot change whether `grep -E` matches a cause;
# comparing sorted sets catches a cause added, removed or reworded on one side while letting a
# harmless reordering through.

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

python3 - <<'PY'
import re
import sys

# (file, the variable holding its copy of the cause list)
COPIES = [
    ("tools/resolve-every-configuration.sh", "network_failure"),
    ("tools/verify-metadata-minimal.sh", "transient"),
]

failures = []


def alternatives(value):
    """The top-level alternatives, splitting on `|` only outside parentheses.

    `Connection (reset|refused)` is one cause, not two, so a plain split would compare its halves
    separately and call a rewrite of the group a drift.
    """
    parts, current, depth, escaped = [], [], 0, False
    for character in value:
        if escaped:
            current.append(character)
            escaped = False
            continue
        if character == "\\":
            current.append(character)
            escaped = True
            continue
        if character == "(":
            depth += 1
        elif character == ")":
            depth -= 1
        if character == "|" and depth == 0:
            parts.append("".join(current))
            current = []
            continue
        current.append(character)
    parts.append("".join(current))
    return parts


found = {}
for path, variable in COPIES:
    try:
        text = open(path, encoding="utf-8").read()
    except OSError as error:
        failures.append(f"cannot read {path}: {error}")
        continue
    pattern = re.compile(rf"^{re.escape(variable)}='(.*)'$", re.M)
    matches = pattern.findall(text)
    if len(matches) != 1:
        failures.append(
            f"{path} should assign {variable} on exactly one line, found {len(matches)}"
        )
        continue
    causes = alternatives(matches[0])
    duplicates = sorted({cause for cause in causes if causes.count(cause) > 1})
    if duplicates:
        failures.append(f"{path} lists {', '.join(map(repr, duplicates))} more than once")
    found[path] = set(causes)

if len(found) == len(COPIES):
    (first_path, first), (second_path, second) = list(found.items())
    for cause in sorted(first - second):
        failures.append(f"{second_path} is missing {cause!r}, which {first_path} retries")
    for cause in sorted(second - first):
        failures.append(f"{first_path} is missing {cause!r}, which {second_path} retries")

if failures:
    print(f"TRANSIENT REGEX: FAIL: {len(failures)} problem(s):", file=sys.stderr)
    for failure in failures:
        print(f"  {failure}", file=sys.stderr)
    sys.exit(1)

print(f"TRANSIENT REGEX: PASS: both retry lists carry the same {len(first)} cause(s)")
PY
