#!/usr/bin/env bash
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
printf 'release guard tests: PASS\n'
