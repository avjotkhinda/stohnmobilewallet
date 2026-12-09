#!/usr/bin/env bash
# Installs the pinned patchelf and puts it in front of PATH for the following steps.
#
#   scripts/install-patchelf.sh
#
# The PRoot bundle's sha256 is a function of patchelf's output: patchelf rewrites libproot.so's
# ELF, so a different version produces different bytes and the RuntimeManifest comparison fails.
# The version used to come from the runner image, which meant an image update could change it
# silently. This downloads one release binary, checks its sha256, and fails before the build when
# either the version or the artifact moved - a changed patchelf has to be a deliberate re-pin.
#
# The static x86_64 release tarball, not the distribution package: the same binary on every
# runner, independent of which patchelf Ubuntu happens to ship.
# scripts/build-proot-android-bundle.sh refuses to run with any other version.
set -euo pipefail

VERSION=0.18.0
ARCH=x86_64
# sha256 of patchelf-0.18.0-x86_64.tar.gz from the NixOS/patchelf release.
SHA256=ce84f2447fb7a8679e58bc54a20dc2b01b37b5802e12c57eece772a6f14bf3f0
URL="https://github.com/NixOS/patchelf/releases/download/${VERSION}/patchelf-${VERSION}-${ARCH}.tar.gz"

dest="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/patchelf-${VERSION}"
rm -rf "$dest"
mkdir -p "$dest"
archive="$dest/patchelf.tar.gz"

if ! curl --silent --fail --location --max-time 120 --output "$archive" "$URL"; then
  echo "FAIL: could not download patchelf ${VERSION} from ${URL}" >&2
  exit 1
fi

actual="$(sha256sum "$archive" | cut -d' ' -f1)"
if [[ "$actual" != "$SHA256" ]]; then
  {
    echo "FAIL: patchelf ${VERSION} tarball hash mismatch"
    echo "  expected: ${SHA256}"
    echo "  actual:   ${actual}"
    echo "  The release asset changed. Re-pin it deliberately and re-record the bundle pins;"
    echo "  do not accept a binary that is only close enough."
  } >&2
  exit 1
fi

tar -xzf "$archive" -C "$dest"
if [[ "$("$dest/bin/patchelf" --version 2>/dev/null || true)" != "patchelf ${VERSION}" ]]; then
  echo "FAIL: the extracted binary does not report patchelf ${VERSION}" >&2
  exit 1
fi

# GITHUB_PATH entries are prepended for the following steps, so a distribution patchelf in
# /usr/bin cannot shadow this one.
if [[ -n "${GITHUB_PATH:-}" ]]; then
  echo "$dest/bin" >> "$GITHUB_PATH"
else
  echo "patchelf ${VERSION} is at $dest/bin; add it to PATH to use it" >&2
fi
"$dest/bin/patchelf" --version
