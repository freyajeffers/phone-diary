#!/usr/bin/env bash
# Exercises the published-versionCode guard without an Android build or a device.
#
# The guard is the half of the release rule that a build cannot check itself: the
# counter is a file, and a build can legally read a different file than the one
# that published the last release. These fixtures cover the comparisons and the
# fail-closed cases, not the Kotlin allocator.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
CHECK="$ROOT/tools/check-version-order.sh"
PKG=com.jeffers.phonediary
OTHER=com.jeffers.notimindlite

SCRATCH="${TMPDIR:-$ROOT/.hermes/cache/scratch}"
[[ -n "${TMPDIR:-}" || -d "$SCRATCH" ]] || mkdir -p "$SCRATCH"
WORK=$(mktemp -d "$SCRATCH/version-order.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

make_repo() {
  local dir=$1
  shift
  mkdir -p "$dir"
  local code
  for code in "$@"; do : > "$dir/${PKG}_${code}.apk"; done
}

expect_rc() { # <expected> <dir> <code> [needle]
  local want=$1 dir=$2 code=$3 needle=${4:-}
  local out rc
  set +e
  out=$("$CHECK" "$dir" "$PKG" "$code" 2>&1)
  rc=$?
  set -e
  [[ "$rc" == "$want" ]] || fail "code $code: wanted exit $want, got $rc ($out)"
  if [[ -n "$needle" ]] && ! grep -qF -- "$needle" <<<"$out"; then
    fail "code $code: output did not contain '$needle': $out"
  fi
}

published="$WORK/published"
make_repo "$published" 2026120602 2026120608 2026120650

expect_rc 0 "$published" 2026120651 ''                      # one past the maximum
expect_rc 0 "$published" 2026120701 ''                      # next day
expect_rc 1 "$published" 2026120650 'not above the published maximum 2026120650'
expect_rc 1 "$published" 2026120608 'not above the published maximum 2026120650'
expect_rc 1 "$published" 2026120602 'not above the published maximum 2026120650'
# The refusal has to tell the release engineer what to do next, not only what failed.
expect_rc 1 "$published" 2026120650 'bump versionCode above 2026120650 and rebuild'

# A package-scoped check must not refuse because another app was published.
other="$WORK/other"
mkdir -p "$other"
: > "$other/${OTHER}_999999.apk"
expect_rc 0 "$other" 1 ''

# An empty repository means this is the first publication.
mkdir -p "$WORK/empty"
expect_rc 0 "$WORK/empty" 1 ''

# Fail closed on a missing directory, a bad code, and an unrecognised artifact name.
set +e
"$CHECK" "$WORK/nope" "$PKG" 2026120651 >/dev/null 2>&1
[[ $? == 2 ]] || fail "missing directory: wanted exit 2, got $?"
"$CHECK" "$published" "$PKG" 12x >/dev/null 2>&1
[[ $? == 2 ]] || fail "non-numeric code: wanted exit 2, got $?"
"$CHECK" "$published" "$PKG" '' >/dev/null 2>&1
[[ $? == 2 ]] || fail "empty code: wanted exit 2, got $?"
set -e

weird="$WORK/weird"
make_repo "$weird" 2026120650
: > "$weird/${PKG}_notacode.apk"
expect_rc 2 "$weird" 2026120651 'unrecognised published artifact name'

printf 'published versionCode guard: PASS\n'
