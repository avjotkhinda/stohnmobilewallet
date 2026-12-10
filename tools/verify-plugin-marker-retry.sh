#!/usr/bin/env bash
set -euo pipefail
# Fails when a retry list no longer matches the plugin-marker wording Gradle actually printed.
#
# Both resolution gates retry on a cause line, so the plugin-marker alternative is only worth
# anything while it names what Gradle writes: after a Gradle upgrade rewords "could not resolve
# plugin artifact" (or the marker failure starts arriving as a request line), the retry matches
# nothing, a Plugin Portal blip reddens the metadata job again, and nothing in the tree notices -
# the two lists still agree with each other, and no test reads a Gradle message.
#
# The fixture below is copied verbatim from two red metadata jobs, both on Gradle 9.9.3:
#   * a local Gradle 9.9.3 run with the compose plugin pointed at a nonexistent version
#   * a local Gradle 9.9.3 run with the detekt plugin pointed at a nonexistent version
# The fixture is tied to the wrapper's Gradle version on purpose: a fixture checked against an older
# distribution says nothing about the messages the new one prints, so an upgrade fails here until
# the wording is captured again from a real red metadata job.
recorded_gradle=${PLUGIN_MARKER_RECORDED_GRADLE:-9.9.3}

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

wrapper=gradle/wrapper/gradle-wrapper.properties
[[ -f $wrapper ]] || { echo "PLUGIN MARKER RETRY: FAIL: $wrapper is missing" >&2; exit 1; }
wrapper_gradle=$(sed -n 's|^distributionUrl=.*gradle-\([0-9][^-]*\)-bin\.zip$|\1|p' "$wrapper")
[[ -n $wrapper_gradle ]] || { echo "PLUGIN MARKER RETRY: FAIL: $wrapper does not name a Gradle version" >&2; exit 1; }

if [[ $wrapper_gradle != "$recorded_gradle" ]]; then
  cat >&2 <<EOF
PLUGIN MARKER RETRY: FAIL: the wrapper is on Gradle $wrapper_gradle, but the retry fixture was
captured on Gradle $recorded_gradle. The retry matches a cause line, so reword it against the new
Gradle before trusting it: redden the metadata job once with the marker failure, copy the
"could not resolve plugin artifact" lines into this script, and update recorded_gradle.
EOF
  exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fixture="$work/marker.txt"
negative="$work/negative.txt"

cat > "$fixture" <<'EOF'
* What went wrong:
Plugin [id: 'org.jetbrains.kotlin.plugin.compose', version: '2.4.21', apply: false] was not found in any of the following sources:

- Gradle Core Plugins (plugin is not in 'org.gradle' namespace)
- Included Builds (No included builds contain this plugin)
- Plugin Repositories (could not resolve plugin artifact 'org.jetbrains.kotlin.plugin.compose:org.jetbrains.kotlin.plugin.compose.gradle.plugin:2.4.21')
  Searched in the following repositories:
    Google
    maven(https://maven-central.storage-download.googleapis.com/maven2)
    MavenRepo
    Gradle Central Plugin Repository

* What went wrong:
Plugin [id: 'io.gitlab.arturbosch.detekt', version: '1.23.8', apply: false] was not found in any of the following sources:

- Gradle Core Plugins (plugin is not in 'org.gradle' namespace)
- Included Builds (No included builds contain this plugin)
- Plugin Repositories (could not resolve plugin artifact 'io.gitlab.arturbosch.detekt:io.gitlab.arturbosch.detekt.gradle.plugin:1.23.8')
  Searched in the following repositories:
    Google
    maven(https://maven-central.storage-download.googleapis.com/maven2)
    MavenRepo
    Gradle Central Plugin Repository
EOF

# The lists deliberately match cause lines, not the failing request: a genuine 404 also prints
# "Could not GET '...'", and a real pin drift its own line, so neither may earn a retry.
cat > "$negative" <<'EOF'
Could not GET 'https://repo.maven.apache.org/maven2/org/ow2/asm/asm-tree/9.9.1/asm-tree-9.9.1.pom'. Received status code 404 from server: Not Found
Could not GET 'https://repo.maven.apache.org/maven2/io/gitlab/arturbosch/detekt/io.gitlab.arturbosch.detekt.gradle.plugin/1.23.8/io.gitlab.arturbosch.detekt.gradle.plugin-1.23.8.pom'. Received status code 404 from server: Not Found
Dependency verification failed for configuration ':app:debugRuntimeClasspath'
EOF

markers=$(grep -c 'could not resolve plugin artifact' "$fixture")
if [[ $markers -ne 2 ]]; then
  echo "PLUGIN MARKER RETRY: FAIL: the fixture should hold 2 marker causes, found $markers" >&2
  exit 1
fi
marker_causes=$(grep 'could not resolve plugin artifact' "$fixture")

status=0
check() {
  local path=$1 variable=$2
  if [[ ! -f $path ]]; then
    echo "  $path is missing" >&2
    return 1
  fi
  local pattern count
  pattern=$(sed -n "s/^$variable='\(.*\)'$/\1/p" "$path")
  count=$(grep -c "^$variable='" "$path" || true)
  if [[ $count -ne 1 || -z $pattern ]]; then
    echo "  $path should assign $variable on exactly one line, found $count" >&2
    return 1
  fi
  if ! grep -qE "$pattern" "$fixture"; then
    echo "  $path's $variable does not match a recorded marker failure" >&2
    return 1
  fi
  if ! printf '%s\n' "$marker_causes" | grep -qE "$pattern"; then
    echo "  $path's $variable only matches around the marker, not the cause line itself" >&2
    return 1
  fi
  if grep -qE "$pattern" "$negative"; then
    echo "  $path's $variable also matches a 404 request or a pin failure, which it must not retry" >&2
    return 1
  fi
}

check tools/resolve-every-configuration.sh network_failure || status=1
check tools/verify-metadata-minimal.sh transient || status=1

if (( status != 0 )); then
  echo "PLUGIN MARKER RETRY: FAIL: the retry no longer matches Gradle $recorded_gradle's wording" >&2
  exit 1
fi

echo "PLUGIN MARKER RETRY: PASS: both retry lists match the marker wording of Gradle $recorded_gradle (2 recorded failures), and neither retries a 404 request or a pin failure"
