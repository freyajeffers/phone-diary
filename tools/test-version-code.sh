#!/usr/bin/env bash
# Verify the Gradle versionCode allocator without touching repository state.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STATE=$(mktemp "${TMPDIR:-$ROOT/.hermes/cache/scratch}/phone-diary-version-state.XXXXXX")
LOCK="$(dirname "$STATE")/.$(basename "$STATE").lock"
trap 'rm -f "$STATE" "$LOCK"' EXIT

run_version() {
  local date_code=$1
  shift
  (
    cd "$ROOT/android"
    ./gradlew --no-daemon --console=plain :app:phoneDiaryVersion \
      -PpdBuildDate="$date_code" \
      -PpdBuildStateFile="$STATE" \
      -PpdAllocateBuild=true \
      "$@"
  )
}

assert_code() {
  local expected=$1
  shift
  local output
  output=$(run_version "$@" 2>&1)
  if ! grep -q "PHONE_DIARY_VERSION_CODE=$expected" <<<"$output"; then
    printf 'expected %s, got:\n%s\n' "$expected" "$output" >&2
    exit 1
  fi
}

assert_code 2026120101 20261201
[[ "$(stat -c '%a' "$LOCK")" == "600" ]] || {
  printf 'counter lock is not owner-only\n' >&2
  exit 1
}
assert_code 2026120102 20261201
assert_code 2026120201 20261202
assert_code 2026120207 20261202 -PpdBuildNumber=7
assert_code 2026120202 20261202

printf 'version code allocator: PASS\n'
