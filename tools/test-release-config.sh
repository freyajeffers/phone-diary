#!/usr/bin/env bash
# The release configuration parser, with the shapes a real file has had.
#
# This is the function that replaced `set -a; source "$CFG"` (R10-SC-01), so it has to
# read everything sourcing read — quotes, `export`, CRLF from an editor, a value that
# itself contains `=` (a base64 key), a repeated assignment — while never exporting
# anything, and it has to tell PD_RELEASE_KEYSTORE apart from PD_RELEASE_KEYSTORE_PASSWORD.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
# shellcheck disable=SC1091
source "$ROOT/tools/release-config.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cfg="$work/release.env"

expect() {
  local label=$1 want=$2 name=$3 got
  got=$(pd_config_value "$cfg" "$name")
  if [ "$got" != "$want" ]; then
    echo "FAIL $label: $name = '$got', wanted '$want'" >&2
    exit 1
  fi
  echo "ok: $label"
}

printf '%s\n' \
  '# a comment with = in it' \
  'PD_RELEASE_KEYSTORE=/home/example/release.p12' \
  'PD_RELEASE_KEYSTORE_PASSWORD="s3cret with spaces"' \
  "PD_SUPABASE_ANON_KEY='quoted=single'" \
  'export PD_SUPABASE_URL=https://example.invalid/' \
  'PD_PINNED_SIGNING_KEYS=key-1:YWJjZA==' \
  'PD_PORTAL_URL=https://portal.example' \
  'PD_PORTAL_URL=https://portal.example/last-wins' \
  >"$cfg"

expect "a plain value" /home/example/release.p12 PD_RELEASE_KEYSTORE
expect "the password is not confused with the keystore" "s3cret with spaces" PD_RELEASE_KEYSTORE_PASSWORD
expect "single quotes are stripped" "quoted=single" PD_SUPABASE_ANON_KEY
expect "an export prefix is accepted" "https://example.invalid/" PD_SUPABASE_URL
expect "a value may contain =" "key-1:YWJjZA==" PD_PINNED_SIGNING_KEYS
expect "the last assignment wins" "https://portal.example/last-wins" PD_PORTAL_URL
expect "an absent name is empty" "" PD_NOT_SET

printf 'PD_SOMETHING=crlf-value\r\n' >"$cfg"
expect "CRLF is tolerated" crlf-value PD_SOMETHING

printf 'PD_SPACED = padded\n' >"$cfg"
expect "a name with spaces around = is not a name" "" PD_SPACED

# Nothing is exported: the whole point. A value that arrives in the environment has
# already leaked to every child process.
printf 'PD_SECRET_CANARY=leaked\n' >"$cfg"
pd_config_value "$cfg" PD_SECRET_CANARY >/dev/null
if [[ -n "${PD_SECRET_CANARY:-}" ]]; then
  echo "FAIL the parser exported a value into the environment" >&2
  exit 1
fi
echo "ok: nothing is exported"

if pd_config_value "$work/absent.env" PD_X >/dev/null; then
  echo "FAIL an unreadable file must fail" >&2
  exit 1
fi
echo "ok: an unreadable file fails rather than returning empty silently"

printf 'release configuration tests: PASS\n'
