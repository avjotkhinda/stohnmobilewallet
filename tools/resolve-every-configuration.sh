#!/usr/bin/env bash
#
# Resolves every configuration under strict dependency verification, riding out a flaky fetch.
#
# This is the other direction from the metadata gate: verify-metadata-minimal.sh fails when the
# committed file pins something the build no longer needs, while this run fails when a
# configuration needs an artifact the committed file does not pin, or pins with the wrong checksum.
# Gradle's own verification does the work while resolving, so a failure names the artifact.
#
# A note on the silent pass: a knocked-out repository that is only tried after the working ones
# never raises here - every configuration still resolves from the live repos, so the task exits 0
# and this wrapper never sees a failure to retry. That is not a network failure this script can
# catch; it is a repository-liveness problem. tools/resolve-all-configurations.init.gradle guards
# the other half: it collects unresolvedModuleDependencies (with their causes) in a lenient phase
# and fails when any remain, and refuses to pass when zero configurations resolved. Strict
# resolution still rethrows on a verification failure, so retries never turn a real pin drift green.
#
# --refresh-dependencies sends every request to the network, and CI deliberately has no setup-gradle
# cache before this step, so a flaky Maven Central or Plugin Portal fetch fails a job whose commit
# builds fine - which is how the step went red twice in three runs (a missing jar, then the Kotlin
# Compose plugin marker). Gradle's built-in in-process retry does not cover that: after three attempts
# it disables the repository for the rest of the build, so a blip becomes "artifact not found". The
# retry is therefore the script's own - the whole resolution runs up to five times, and a retry
# happens only when the log shows the failure was the network. Nothing here tunes Gradle through an
# internal property: those knobs are undocumented, read by name in ErrorHandlingModuleComponentRepository,
# and could be renamed or dropped by a Gradle upgrade, so the layer that matters is one this repository
# controls rather than one that silently disappears.
#
# The retry never touches the pin check. A verification failure is reported on the first attempt, and
# the exit status is always the last attempt's, so a retry can make a flaky fetch green but can never
# turn a real pin failure green.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"

attempts=5
log="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/resolve-every-configuration.log"

# Matched against the log to decide whether a failure was the network. Only cause lines appear here,
# never the failing request: a genuine 404 prints "Could not GET '...'" too, so matching the request
# would spend three resolutions on an artifact that does not exist. This is the same distinction
# Gradle's NetworkingIssueVerifier draws when deciding to retry in-process. Kept identical to the copy
# in verify-metadata-minimal.sh, since both resolutions fail in the same ways.
#
# The plugin-marker cause is the one artifact-shaped line in the list, and it is here because at default
# logging it is the only failure that does not say which kind of failure it was: a Gradle Plugin Portal
# 429, a repository Gradle disabled and a mirror blip all print the same "could not resolve plugin
# artifact" as an unpublished marker, with no status code anywhere in the log. That is how three
# metadata runs went red on a marker the live repositories do serve (a missing jar, then the Kotlin
# Compose marker, then detekt's). A marker that really is unpublished fails all five attempts, and this
# exits with the last attempt's status, so the retry can only turn a blip green: it never skips the pin
# check above and can never make a missing marker resolve.
network_failure='Read timed out|connect timed out|Connection (reset|refused)|Remote host terminated|SSLException|unexpected end of stream|Received status code 5[0-9][0-9]|Received status code 429|Temporary failure in name resolution|Network is unreachable|is disabled due to earlier error|could not resolve plugin artifact'

for ((attempt = 1; attempt <= attempts; attempt++)); do
  echo "::group::resolveEveryConfiguration (attempt $attempt of $attempts)"
  set +e
  ./gradlew --no-daemon --refresh-dependencies --console=plain \
    -I tools/resolve-all-configurations.init.gradle resolveEveryConfiguration 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  set -e
  echo "::endgroup::"

  if [[ $status -eq 0 ]]; then
    exit 0
  fi
  # A pin or checksum failure is the answer this step exists to produce: retrying it would only turn
  # a real drift into a slower red. Gradle states it in one documented line, whatever the cause
  # (unpinned artifact, wrong checksum, untrusted key), so that is the whole marker.
  if grep -q 'Dependency verification failed' "$log"; then
    echo "::error title=Dependency verification failed::An artifact this build needs is unpinned or pinned to a different checksum. Retries do not apply; see the log above."
    exit "$status"
  fi
  if [[ $attempt -ge $attempts ]] || ! grep -qE "$network_failure" "$log"; then
    exit "$status"
  fi

  # Five attempts with a 30s step: a Maven Central 429 (HTTP Too Many Requests) has outlasted
  # the first three attempts with 20s/40s waits, so the retry has to ride out a longer window.
  backoff=$((attempt * 30))
  echo "::warning title=Transient repository failure::Attempt $attempt of $attempts failed on a network fetch; retrying in ${backoff}s."
  sleep "$backoff"
done
