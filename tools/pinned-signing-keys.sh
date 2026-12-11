#!/usr/bin/env bash
# What `-PpdPinnedSigningKeys` must contain (R12-A2-02).
#
# The app verifies a policy only against a key compiled into the APK; a key id it was not
# built with is refused (see `PinnedSigningKeys`). That pin travels as one Gradle string of
# `keyId:base64(PEM)` pairs, because a `buildConfigField` is a single string and a PEM's
# newlines cannot survive in one. This prints that string for one key so a release never has
# to be assembled by hand from a public key and a base64 tool.
#
#   tools/pinned-signing-keys.sh local-dev-1 ~/.hermes/cache/scratch/pd-signing/pub.pem
#
#   ./gradlew :app:assembleRelease -PpdPinnedSigningKeys="$(tools/pinned-signing-keys.sh ...)"
#
# A second key is a second argument set, joined by a comma:
#   tools/pinned-signing-keys.sh a key-a.pem
#   tools/pinned-signing-keys.sh b key-b.pem
#   -PpdPinnedSigningKeys="$(... a ...),$(... b ...)"
set -euo pipefail

usage() {
  echo "usage: $0 <key-id> <public-key.pem>" >&2
  echo "  prints keyId:base64(PEM) for -PpdPinnedSigningKeys" >&2
}

if [[ $# -ne 2 ]]; then
  usage
  exit 2
fi

key_id=$1
pem_file=$2

if [[ ! -f $pem_file ]]; then
  echo "error: no such file: $pem_file" >&2
  exit 1
fi

# The app refuses anything that is not a PEM public key, so refuse it here rather than
# producing a value that silently drops a pin at runtime.
if ! grep -q -- "-----BEGIN PUBLIC KEY-----" "$pem_file"; then
  echo "error: $pem_file is not a PEM public key (no -----BEGIN PUBLIC KEY-----)" >&2
  exit 1
fi

# The id ends up in a Java string literal and in `signing_keys.key_id`; the app's parser
# splits on the first colon, so a colon in the id would be read as the separator.
if [[ ! $key_id =~ ^[A-Za-z0-9._-]{1,64}$ ]]; then
  echo "error: a key id is 1-64 characters of [A-Za-z0-9._-] (no colon)" >&2
  exit 1
fi

payload=$(base64 -w0 < "$pem_file")
printf '%s:%s\n' "$key_id" "$payload"
