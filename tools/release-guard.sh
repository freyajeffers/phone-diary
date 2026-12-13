#!/usr/bin/env bash
# Release-only source immutability checks. This file never reads credentials.
set -euo pipefail

RELEASE_REVISION=""

require_clean_release_tree() {
  local status
  status=$(git status --porcelain=v1 --untracked-files=all)
  if [[ -n "$status" ]]; then
    echo "error: release requires a clean checkout; refusing to package dirty source" >&2
    printf '%s\n' "$status" >&2
    return 1
  fi
  RELEASE_REVISION=$(git rev-parse --verify HEAD)
}

assert_release_revision_unchanged() {
  local current
  current=$(git rev-parse --verify HEAD)
  if [[ -z "$RELEASE_REVISION" || "$current" != "$RELEASE_REVISION" ]]; then
    echo "error: source revision changed during release; refusing to continue" >&2
    echo "  expected ${RELEASE_REVISION:-<unset>}" >&2
    echo "  actual   $current" >&2
    return 1
  fi
}

# The wrapper jar is code that runs before any of the checks above: `./gradlew` executes
# it, and by then the keystore password is in the command's environment. A swapped jar
# arrives with a normal-looking pull request and reads that password, and
# `distributionSha256Sum` does not cover it — that only protects the Gradle distribution
# the wrapper downloads, not the wrapper that downloads it.
#
# The expected hash is a constant rather than an environment override on purpose: a
# variable an attacker can set is not a pin. Updating Gradle means updating this line in
# the same commit, which is exactly the review that needs.
GRADLE_WRAPPER_SHA256_EXPECTED=621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8

release_guard_root() {
  cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd
}

require_pinned_wrapper() {
  local root wrapper actual
  root=$(release_guard_root)
  wrapper="${1:-$root/android/gradle/wrapper/gradle-wrapper.jar}"
  if [[ ! -f "$wrapper" ]]; then
    echo "error: gradle-wrapper.jar not found at $wrapper" >&2
    return 1
  fi
  actual=$(sha256sum "$wrapper" | cut -d' ' -f1)
  if [[ "$actual" != "$GRADLE_WRAPPER_SHA256_EXPECTED" ]]; then
    echo "error: gradle-wrapper.jar is not the pinned one" >&2
    echo "  expected $GRADLE_WRAPPER_SHA256_EXPECTED" >&2
    echo "  actual   $actual" >&2
    echo "  refusing to run a wrapper that can read the release keystore password" >&2
    return 1
  fi
}
