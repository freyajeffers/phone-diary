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
