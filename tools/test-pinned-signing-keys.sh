#!/usr/bin/env bash
# tools/pinned-signing-keys.sh, one rule at a time.
#
# The value it prints becomes a compiled-in APK string that decides which policy signing keys
# a phone will believe, so the failure that matters is a *plausible* wrong answer: a key id
# with a colon in it would be read as the separator and silently shift the split, and a file
# that is not a PEM would produce a pin the app drops at runtime.
set -euo pipefail
cd "$(dirname "$0")/.."
TOOL=tools/pinned-signing-keys.sh
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0

pass() { printf 'ok   %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; failures=$((failures + 1)); }

# A real public key, made here rather than committed.
openssl genpkey -algorithm ed25519 -out "$work/priv.pem" >/dev/null 2>&1
openssl pkey -in "$work/priv.pem" -pubout -out "$work/pub.pem" >/dev/null 2>&1

out=$("$TOOL" local-dev-1 "$work/pub.pem")
if [[ $out == local-dev-1:* ]]; then pass "prints keyId:base64"; else fail "prints keyId:base64: $out"; fi
if [[ ${out#*:} == "$(base64 -w0 < "$work/pub.pem")" ]]; then
  pass "the payload is the PEM, base64"
else
  fail "the payload is not the PEM's base64"
fi
if printf '%s' "${out#*:}" | base64 -d | grep -q -- "-----BEGIN PUBLIC KEY-----"; then
  pass "the payload decodes to a PEM public key"
else
  fail "the payload does not decode to a PEM"
fi

# A refusal, not a guess: each of these would otherwise produce a value that silently drops
# the pin at runtime, which is the bug the pin exists to close.
if "$TOOL" local-dev-1 "$work/absent.pem" >/dev/null 2>&1; then fail "accepted a missing file"; else pass "refuses a missing file"; fi
if "$TOOL" "dev:1" "$work/pub.pem" >/dev/null 2>&1; then fail "accepted a colon in the key id"; else pass "refuses a colon in the key id"; fi
if "$TOOL" "" "$work/pub.pem" >/dev/null 2>&1; then fail "accepted an empty key id"; else pass "refuses an empty key id"; fi
printf 'not a key\n' > "$work/not-a-key.pem"
if "$TOOL" local-dev-1 "$work/not-a-key.pem" >/dev/null 2>&1; then fail "accepted a non-PEM file"; else pass "refuses a non-PEM file"; fi
if "$TOOL" only-one-argument >/dev/null 2>&1; then fail "accepted a missing argument"; else pass "refuses a missing argument"; fi

if ((failures > 0)); then
  printf '%d case(s) failed\n' "$failures" >&2
  exit 1
fi
echo "all pinned-signing-keys cases pass"
