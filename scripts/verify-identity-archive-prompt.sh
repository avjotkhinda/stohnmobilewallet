#!/usr/bin/env bash
set -euo pipefail
# usage: scripts/verify-identity-archive-prompt.sh [ARCHIVE.enc] [CERT_SHA256] [KEY_FINGERPRINT]
#
# The same check as scripts/verify-identity-archive.sh, for a passphrase you hold yourself. It
# asks for the passphrase on the terminal with echo off, so the value is not shown, not kept in a
# shell history and not passed on a command line. It writes the passphrase to a mode-600 temporary
# file, hands that file to the verifier, and removes the file on every exit path.
#
# The default archive is the canonical one in artifacts/release-signing/. Extra arguments are
# passed through to the verifier, so a different certificate or key can be named.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ARCHIVE="${1:-$ROOT/artifacts/release-signing/stohn-release-identity-2026-12-03.tar.gz.enc}"

[[ "$#" -le 1 || -n "${1:-}" ]] || { echo "usage: $0 [ARCHIVE.enc] [CERT_SHA256] [KEY_FINGERPRINT]" >&2; exit 1; }
[[ -t 0 ]] || { echo "run this in a terminal: the passphrase is read without echo" >&2; exit 1; }
[[ -r "$ARCHIVE" ]] || { echo "archive is not readable: $ARCHIVE" >&2; exit 1; }

PASSFILE="$(umask 077; mktemp "${TMPDIR:-/tmp}/stohn-identity-pass.XXXXXX")"
passphrase=""
cleanup(){ passphrase=""; rm -f "$PASSFILE"; }
trap cleanup EXIT HUP INT TERM

printf 'Archive passphrase (input is hidden): ' >&2
IFS= read -rs passphrase || true
printf '\n' >&2
[[ -n "$passphrase" ]] || { echo "no passphrase given" >&2; exit 1; }
printf '%s\n' "$passphrase" > "$PASSFILE"
passphrase=""

bash "$ROOT/scripts/verify-identity-archive.sh" "$ARCHIVE" "$PASSFILE" "${@:2}"
