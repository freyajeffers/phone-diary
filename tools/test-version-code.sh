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

# The default counter path must not follow XDG_STATE_HOME. An interactive shell and
# a service can export different values, and two counters for one day are how a
# lower code gets allocated. The version task reads but does not allocate, so this
# does not touch the real counter.
XDG_STATE=$(mktemp -d "${TMPDIR:-$ROOT/.hermes/cache/scratch}/phone-diary-xdg.XXXXXX")
trap 'rm -f "$STATE" "$LOCK"; rm -rf "$XDG_STATE"' EXIT
mkdir -p "$XDG_STATE/phone-diary"
printf 'date=20261206\nlast=99\n' > "$XDG_STATE/phone-diary/build-counter.properties"
chmod 600 "$XDG_STATE/phone-diary/build-counter.properties"

xdg_output=$(
  cd "$ROOT/android"
  XDG_STATE_HOME="$XDG_STATE" ./gradlew --no-daemon -q :app:phoneDiaryVersion \
    -PpdBuildDate=20261206 --console=plain 2>&1
)
grep -q 'PHONE_DIARY_STATE_FILE=.*\.config/phone-diary/build-counter.properties' <<<"$xdg_output" || {
  printf 'expected the documented config counter, not the XDG one, got:\n%s\n' "$xdg_output" >&2
  exit 1
}
grep -q '^last=99$' "$XDG_STATE/phone-diary/build-counter.properties" || {
  printf 'the XDG_STATE_HOME counter was read or written:\n' >&2
  cat "$XDG_STATE/phone-diary/build-counter.properties" >&2
  exit 1
}
printf 'default counter path ignores XDG_STATE_HOME: PASS\n'

printf 'version code allocator: PASS\n'
