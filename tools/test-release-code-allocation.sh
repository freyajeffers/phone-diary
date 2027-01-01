#!/usr/bin/env bash
# The release path must allocate from one counter, in every environment.
#
# The bug this guards: a build could read a counter from XDG_STATE_HOME while the
# release service read ~/.config, so two counters for one day existed and the lower
# one handed out a versionCode that was already published. This runs the real release
# script's allocation (tools/build-release.sh --print-version-code, which allocates
# through the same Gradle counter and the same published-order check) twice from the
# same starting counter in environments that disagree about XDG_STATE_HOME, and asserts
# the same code and the same counter file. It also asserts that an ambient
# PD_BUILD_STATE_FILE cannot redirect the release, and that a counter reset behind the
# published maximum is refused before a build.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
TMP=$(mktemp -d "${TMPDIR:-/tmp}/phone-diary-release-code.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

# A throwaway HOME keeps the canonical counter in the temp tree, but Gradle's user
# home and the SDK must stay real, or every run rebuilds the dependency cache and
# looks for the Android platform under the fake home.
REAL_HOME=$HOME
GRADLE_USER_HOME=${GRADLE_USER_HOME:-$REAL_HOME/.gradle}
TEST_ANDROID_HOME=${ANDROID_HOME:-$REAL_HOME/Android/Sdk}
TEST_ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$TEST_ANDROID_HOME}

DATE=$(TZ=America/Los_Angeles date +%Y%m%d)
CANON=$TMP/home/.config/phone-diary/build-counter.properties
XDG=$TMP/xdg/phone-diary/build-counter.properties
OTHER=$TMP/other/phone-diary/build-counter.properties
REPO=$TMP/repo
mkdir -p "$(dirname "$CANON")" "$(dirname "$XDG")" "$(dirname "$OTHER")" "$REPO"

seed() {
  printf 'date=%s\nlast=%s\n' "$DATE" "$1" > "$2"
  chmod 600 "$2"
}
seed 7 "$CANON"
seed 99 "$XDG"
seed 99 "$OTHER"

code_of() { sed -n 's/^PHONE_DIARY_VERSION_CODE=//p' <<<"$1" | tail -1; }
state_of() { sed -n 's/^PHONE_DIARY_STATE_FILE=//p' <<<"$1" | tail -1; }

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

# run_release [env assignments...] -- runs the release script's resolution only.
run_release() {
  local label=$1
  shift
  local output
  if ! output=$(env "$@" HOME=$TMP/home GRADLE_USER_HOME=$GRADLE_USER_HOME \
      ANDROID_HOME=$TEST_ANDROID_HOME ANDROID_SDK_ROOT=$TEST_ANDROID_SDK_ROOT \
      FDROID_REPO_DIR=$REPO \
      "$ROOT/tools/build-release.sh" --print-version-code 2>&1); then
    printf '%s\n' "$output" >&2
    fail "$label: the release script refused to resolve a code"
  fi
  printf '%s\n' "$output"
}

expect_code() {
  local label=$1 output=$2 expected=$3
  local code state
  code=$(code_of "$output")
  state=$(state_of "$output")
  [[ $code == "$expected" ]] || fail "$label: got code '$code', expected '$expected' (output:\n$output)"
  [[ $state == "$CANON" ]] || fail "$label: used counter '$state', expected the canonical '$CANON'"
  printf 'ok: %s resolved %s from %s\n' "$label" "$code" "$state"
}

# 1. A divergent XDG counter (last=99) must not win.
output=$(run_release "XDG divergent" XDG_STATE_HOME="$TMP/xdg")
expect_code "XDG divergent" "$output" "${DATE}08"
grep -q '^last=99$' "$XDG" || fail "the XDG counter was read or written: $(cat "$XDG")"
grep -q '^last=8$' "$CANON" || fail "the canonical counter did not advance: $(cat "$CANON")"

# 2. Same starting counter, no XDG at all: identical allocation.
seed 7 "$CANON"
output=$(run_release "no XDG" -u XDG_STATE_HOME)
expect_code "no XDG" "$output" "${DATE}08"
grep -q '^last=8$' "$CANON" || fail "the canonical counter did not advance: $(cat "$CANON")"

# 3. An ambient PD_BUILD_STATE_FILE must not redirect the release either.
seed 7 "$CANON"
output=$(run_release "ambient PD_BUILD_STATE_FILE" PD_BUILD_STATE_FILE="$OTHER" XDG_STATE_HOME="$TMP/xdg")
expect_code "ambient PD_BUILD_STATE_FILE" "$output" "${DATE}08"
grep -q '^last=99$' "$OTHER" || fail "the ambient counter was read or written: $(cat "$OTHER")"

# 4. An explicit -PpdVersionCode skips the counter and does not advance it.
seed 7 "$CANON"
output=$(env HOME=$TMP/home GRADLE_USER_HOME=$GRADLE_USER_HOME \
  ANDROID_HOME=$TEST_ANDROID_HOME ANDROID_SDK_ROOT=$TEST_ANDROID_SDK_ROOT \
  FDROID_REPO_DIR=$REPO \
  "$ROOT/tools/build-release.sh" --print-version-code -PpdVersionCode="${DATE}08" 2>&1) \
  || fail "explicit code: the release script refused (output:\n$output)"
expect_code "explicit code" "$output" "${DATE}08"
grep -q '^last=7$' "$CANON" || fail "the explicit path advanced the counter: $(cat "$CANON")"

# 5. A counter reset behind the published maximum is refused before any build.
seed 1 "$CANON"
printf 'placeholder\n' > "$REPO/com.jeffers.phonediary_${DATE}08.apk"
set +e
output=$(env XDG_STATE_HOME="$TMP/xdg" HOME=$TMP/home GRADLE_USER_HOME=$GRADLE_USER_HOME \
  ANDROID_HOME=$TEST_ANDROID_HOME ANDROID_SDK_ROOT=$TEST_ANDROID_SDK_ROOT \
  FDROID_REPO_DIR=$REPO "$ROOT/tools/build-release.sh" --print-version-code 2>&1)
status=$?
set -e
(( status != 0 )) || fail "a counter reset behind the published maximum was accepted (output:\n$output)"
grep -q 'not above the published maximum' <<<"$output" \
  || fail "the refusal did not name the published maximum (output:\n$output)"
printf 'ok: a counter reset behind the published maximum is refused\n'

# 6. The CI path: an explicit code with the order check skipped needs no local repo
# (the workflow verifies it against the published index itself).
output=$(env PD_SKIP_VERSION_ORDER=1 FDROID_REPO_DIR=$TMP/does-not-exist \
  HOME=$TMP/home GRADLE_USER_HOME=$GRADLE_USER_HOME \
  "$ROOT/tools/build-release.sh" --print-version-code -PpdVersionCode="${DATE}08" 2>&1) \
  || fail "skip+explicit: the release script refused (output:\n$output)"
grep -q "PHONE_DIARY_VERSION_CODE=${DATE}08" <<<"$output" \
  || fail "skip+explicit did not resolve the explicit code (output:\n$output)"
printf 'ok: skip+explicit resolves without a local repo\n'

# 7. Skipping the order check without an explicit code is refused: there is no
# counter to trust and no code to check.
set +e
output=$(env PD_SKIP_VERSION_ORDER=1 FDROID_REPO_DIR=$TMP/does-not-exist \
  HOME=$TMP/home GRADLE_USER_HOME=$GRADLE_USER_HOME \
  "$ROOT/tools/build-release.sh" --print-version-code 2>&1)
status=$?
set -e
(( status != 0 )) || fail "skip without an explicit code was accepted (output:\n$output)"
grep -q 'requires an explicit' <<<"$output" \
  || fail "the skip refusal did not say an explicit code is required (output:\n$output)"
printf 'ok: skip without an explicit code is refused\n'

printf 'release versionCode allocation: PASS\n'