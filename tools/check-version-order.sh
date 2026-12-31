#!/usr/bin/env bash
# Refuses a build whose versionCode is not strictly above the highest published one.
#
# Why this exists: the daily counter is a file, and more than one process can build
# against different files. An interactive shell and a service that disagree about
# where the counter lives can then hand out a versionCode that is already published:
# adb install -r refuses it with INSTALL_FAILED_VERSION_DOWNGRADE, and F-Droid shows
# no update. Signing and debuggable checks cannot see this, because the artifact is
# fine — it is just older than the one already out.
#
#   tools/check-version-order.sh <published-apk-dir> <package> <versionCode> [versionName]
#
# Exit 0: the code is strictly above the highest published code for the package.
# Exit 1: it is at or below that maximum.
# Exit 2: the arguments or the directory are unusable (fails closed).
set -euo pipefail

REPO_DIR=${1:-}
PACKAGE=${2:-}
VERSION_CODE=${3:-}
VERSION_NAME=${4:-}

usage() {
  printf 'usage: %s <published-apk-dir> <package> <versionCode> [versionName]\n' "${0##*/}" >&2
}

if [[ -z "$REPO_DIR" || -z "$PACKAGE" || -z "$VERSION_CODE" ]]; then
  usage
  exit 2
fi
if [[ ! "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
  echo "error: versionCode must be a non-negative integer (got '$VERSION_CODE')" >&2
  exit 2
fi
if [[ ! -d "$REPO_DIR" ]]; then
  echo "error: published APK directory not found: $REPO_DIR" >&2
  echo "  set FDROID_REPO_DIR, or PD_SKIP_VERSION_ORDER=1 for a build that publishes nowhere" >&2
  exit 2
fi

shopt -s nullglob
published=("$REPO_DIR/${PACKAGE}"_*.apk)
if (( ${#published[@]} == 0 )); then
  printf 'ok: no published %s APKs in %s; %s is the first\n' "$PACKAGE" "$REPO_DIR" "$VERSION_CODE"
  exit 0
fi

max=0
max_name=''
for apk in "${published[@]}"; do
  name=${apk##*/}
  code=${name#*_}
  code=${code%.apk}
  if [[ ! "$code" =~ ^[0-9]+$ ]]; then
    echo "error: unrecognised published artifact name: $name" >&2
    exit 2
  fi
  if (( 10#$code > max )); then
    max=$((10#$code))
    max_name=$name
  fi
done

if (( 10#$VERSION_CODE > max )); then
  printf 'ok: %s is above the published maximum %s (%s)\n' "$VERSION_CODE" "$max" "$max_name"
  exit 0
fi

if [[ -n "$VERSION_NAME" ]]; then
  printf 'refusing: %s (%s) is versionCode %s, not above the published maximum %s (%s)\n' \
    "$PACKAGE" "$VERSION_NAME" "$VERSION_CODE" "$max" "$max_name" >&2
else
  printf 'refusing: versionCode %s is not above the published maximum %s (%s)\n' \
    "$VERSION_CODE" "$max" "$max_name" >&2
fi
echo "  bump versionCode above $((10#$max)) and rebuild (tools/version-sync.sh, or -PpdVersionCode=$((10#$max + 1)))" >&2
exit 1