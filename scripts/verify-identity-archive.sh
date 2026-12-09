#!/usr/bin/env bash
set -euo pipefail
# usage: scripts/verify-identity-archive.sh ARCHIVE.enc PASSPHRASE_FILE [CERT_SHA256] [KEY_FINGERPRINT]
#
# The repeatable form of the manual archive listing. It decrypts the offline release identity
# archive into a temporary directory that is removed on exit, refuses the archive unless every
# required file is present, and pins the two values that decide whether the contents are this
# app's identity:
#
#   CERT_SHA256      SHA-256 of the keystore certificate. Defaults to signerSha256 in
#                    runtime/release-baseline.json, the value the release job enforces.
#   KEY_FINGERPRINT  SHA-256 of the DER public key. Defaults to the pinned
#                    STOHN_RELEASE_SIGNING_KEY_FINGERPRINT that scripts/sign-release-checksums.sh checks.
#
# The passphrase file is passed to `openssl enc -pass file:`, which reads its first line. Keep it at
# mode 600 and out of the repository; it is never printed.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ARCHIVE="${1:?usage: $0 ARCHIVE.enc PASSPHRASE_FILE [CERT_SHA256] [KEY_FINGERPRINT]}"
PASSFILE="${2:?usage: $0 ARCHIVE.enc PASSPHRASE_FILE [CERT_SHA256] [KEY_FINGERPRINT]}"
CERT="${3:-$(python3 -c "import json,sys; print(json.load(open(sys.argv[1])).get('signerSha256',''))" \
  "$ROOT/runtime/release-baseline.json")}"
KEY="${4:-e1fc6845ccb06076ee1499e3613925772ae5cd465d730dbb2252f56a8d2bb62b}"
REQUIRED="release.jks KEYSTORE_PASSWORD.txt stohn-release-signing-key.pem stohn-release-signing-key.pem.b64"
fail(){ echo "IDENTITY ARCHIVE: FAIL: $*" >&2; exit 1; }

[[ -s "$ARCHIVE" ]] || fail "archive missing or empty: $ARCHIVE"
[[ -s "$PASSFILE" ]] || fail "passphrase file missing or empty: $PASSFILE"
mode="$(stat -c '%a' "$PASSFILE")"
(( 8#$mode & 077 )) && fail "passphrase file is readable by group or others (mode $mode); run chmod 600 on it"
command -v openssl >/dev/null || fail "openssl unavailable"
command -v tar >/dev/null || fail "tar unavailable"
KEYTOOL="$(command -v keytool || echo "${JAVA_HOME:-/nonexistent}/bin/keytool")"
[[ -x "$KEYTOOL" ]] || fail "keytool unavailable; set JAVA_HOME to a JDK"

WORK="$(umask 077; mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 \
  -in "$ARCHIVE" -pass "file:$PASSFILE" -out "$WORK/identity.tar.gz" \
  || fail "decryption failed: wrong passphrase or damaged archive"
tar -xzf "$WORK/identity.tar.gz" -C "$WORK" || fail "the decrypted file is not a readable tar archive"

for name in $REQUIRED; do
  [[ -s "$WORK/$name" ]] || fail "required file missing or empty: $name"
done

# A .b64 that does not decode to the file beside it restores the wrong key while looking complete.
base64 -d "$WORK/stohn-release-signing-key.pem.b64" | cmp -s - "$WORK/stohn-release-signing-key.pem" \
  || fail "stohn-release-signing-key.pem.b64 is not the base64 of stohn-release-signing-key.pem"
if [[ -e "$WORK/STOHN_RELEASE_STORE_FILE_B64.txt" ]]; then
  base64 -w0 "$WORK/release.jks" | cmp -s - "$WORK/STOHN_RELEASE_STORE_FILE_B64.txt" \
    || fail "STOHN_RELEASE_STORE_FILE_B64.txt is not the base64 of release.jks"
fi

cert="$("$KEYTOOL" -list -v -keystore "$WORK/release.jks" \
  -storepass "$(cat "$WORK/KEYSTORE_PASSWORD.txt")" -alias stohn-release 2>/dev/null \
  | sed -n 's/^[[:space:]]*SHA256: //p' | head -1 | tr -d ':[:space:]' | tr 'A-F' 'a-f')"
[[ -n "$cert" ]] || fail "keytool read no certificate from release.jks; the store password or alias is wrong"
[[ "$cert" = "$CERT" ]] || fail "keystore certificate is $cert, expected $CERT"

fingerprint="$(openssl pkey -in "$WORK/stohn-release-signing-key.pem" -pubout -outform DER | sha256sum | cut -d' ' -f1)"
[[ "$fingerprint" = "$KEY" ]] || fail "signing key fingerprint is $fingerprint, expected $KEY"

echo "keystore certificate: $cert"
echo "signing key fingerprint: $fingerprint"
echo "IDENTITY ARCHIVE: PASS: keystore, its password, the signing key and its .b64 are present and both fingerprints match"
