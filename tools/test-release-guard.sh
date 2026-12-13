#!/usr/bin/env bash
# The release guard's two halves: source immutability, and the wrapper pin.
#
# Both are preconditions a release cannot proceed without, and both are the kind of check
# that silently stops working — a guard that compares a stale constant, or a script that
# grew a `set -a; source` back, still exits 0. So each one gets a negative control here.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
# shellcheck disable=SC1091
source "$ROOT/tools/release-guard.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
git init -q
git config user.name "Release guard test"
git config user.email "release-guard@example.invalid"
printf 'tracked\n' > tracked.txt
git add tracked.txt
git commit -qm initial

require_clean_release_tree
assert_release_revision_unchanged

printf 'dirty\n' > untracked.txt
if require_clean_release_tree 2>/dev/null; then
  echo "expected dirty checkout to be rejected" >&2
  exit 1
fi
rm untracked.txt

require_clean_release_tree
assert_release_revision_unchanged

# --- the wrapper pin (R10-SC-03) -------------------------------------------------------
WRAPPER="$ROOT/android/gradle/wrapper/gradle-wrapper.jar"
require_pinned_wrapper "$WRAPPER"

# A pin that does not match the jar it guards is a gate that always fails, which someone
# then deletes. The constant and the file have to be changed together.
recorded=$(sed -n 's/^GRADLE_WRAPPER_SHA256_EXPECTED=//p' "$ROOT/tools/release-guard.sh" | head -1)
actual=$(sha256sum "$WRAPPER" | cut -d' ' -f1)
if [[ "$recorded" != "$actual" ]]; then
  echo "GRADLE_WRAPPER_SHA256_EXPECTED is stale: $recorded != $actual" >&2
  exit 1
fi

# One byte is enough: this is the file that runs before any other check.
tampered="$work/gradle-wrapper.jar"
cp "$WRAPPER" "$tampered"
printf 'x' >>"$tampered"
if require_pinned_wrapper "$tampered" 2>/dev/null; then
  echo "expected a tampered gradle-wrapper.jar to be rejected" >&2
  exit 1
fi

# --- the release script's own source rules --------------------------------------------
python3 "$ROOT/tools/test_release_audit.py" >/dev/null

printf 'release guard tests: PASS\n'
