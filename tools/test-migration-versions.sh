#!/usr/bin/env bash
# Negative controls for tools/check-migration-versions.sh.
#
# The guard is only useful if it fails on the exact defect it exists to catch and
# passes on a clean chain. Both cases run in a temporary directory.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

pass=0
fail=0

expect_ok() {
  local label=$1 dir=$2
  if "$root/tools/check-migration-versions.sh" "$dir" >/dev/null 2>&1; then
    echo "ok   - $label"
    pass=$((pass + 1))
  else
    echo "FAIL - $label (expected unique versions)"
    fail=$((fail + 1))
  fi
}

expect_fail() {
  local label=$1 dir=$2
  if "$root/tools/check-migration-versions.sh" "$dir" >/dev/null 2>&1; then
    echo "FAIL - $label (expected duplicate version)"
    fail=$((fail + 1))
  else
    echo "ok   - $label"
    pass=$((pass + 1))
  fi
}

mkdir -p "$tmp/good" "$tmp/bad" "$tmp/badname"
: > "$tmp/good/20260101000000_first.sql"
: > "$tmp/good/20260101000001_second.sql"
expect_ok "unique versions" "$tmp/good"

: > "$tmp/bad/20260101000000_first.sql"
: > "$tmp/bad/20260101000000_second.sql"
expect_fail "duplicate versions" "$tmp/bad"

: > "$tmp/badname/not-a-migration.sql"
expect_fail "malformed filename" "$tmp/badname"

printf '\n%d passed, %d failed\n' "$pass" "$fail"
(( fail == 0 ))
