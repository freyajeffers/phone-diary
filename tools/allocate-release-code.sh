#!/usr/bin/env bash
# Allocate the next release versionCode from one counter, or check an explicit one.
#
# Why this is a separate tool: tools/build-release.sh must not depend on ambient
# state, and its Gradle invocation is audited to run under `env` with the release
# keystore password. Allocation needs a second, secret-free Gradle run, so it lives
# here and build-release.sh passes the answer to the build as -PpdVersionCode.
#
# The counter path is this script's decision, not the environment's: the canonical
# ~/.config/phone-diary/build-counter.properties, or --build-state-file PATH. A
# PD_BUILD_STATE_FILE or XDG_STATE_HOME exported by a shell or a service manager is
# ignored (with a warning), because that is how two counters for one day came to
# exist at the same time and the lower one could hand out a published code.
#
# Allocation happens once, under Gradle's file lock, and the answer is checked
# against the highest published versionCode before any APK is built: a deleted,
# restored, or reset counter fails the release instead of producing a downgrade.
#
#   tools/allocate-release-code.sh [--build-state-file PATH] [--repo DIR]
#                                 [--package NAME] [--timezone ZONE]
#                                 [--explicit-code CODE]
#
# stdout: PHONE_DIARY_VERSION_CODE=<code>, PHONE_DIARY_STATE_FILE=<path>
# stderr: progress. exit 0 ok; 1 allocation or published-order refusal;
#         2 usage.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STATE_FILE=$HOME/.config/phone-diary/build-counter.properties
REPO_DIR=${FDROID_REPO_DIR:-$HOME/Projects/fdroid-repo-public/repo}
PACKAGE=com.jeffers.phonediary
TIMEZONE=America/Los_Angeles
EXPLICIT_CODE=""

usage() {
  cat <<'EOF'
usage: allocate-release-code.sh [options]

  --build-state-file PATH  counter to read/write (default: ~/.config/phone-diary/build-counter.properties)
  --repo DIR               published APKs to check against (default: $FDROID_REPO_DIR, or the F-Droid repo)
  --package NAME           package whose published maximum applies (default: com.jeffers.phonediary)
  --timezone ZONE          date zone for a new counter (default: America/Los_Angeles)
  --explicit-code CODE     check CODE instead of allocating; the counter is not touched
EOF
}

while (($#)); do
  case $1 in
    --build-state-file) STATE_FILE=${2:?--build-state-file needs a path}; shift 2 ;;
    --build-state-file=*) STATE_FILE=${1#*=}; shift ;;
    --repo) REPO_DIR=${2:?--repo needs a directory}; shift 2 ;;
    --repo=*) REPO_DIR=${1#*=}; shift ;;
    --package) PACKAGE=${2:?--package needs a name}; shift 2 ;;
    --package=*) PACKAGE=${1#*=}; shift ;;
    --timezone) TIMEZONE=${2:?--timezone needs a zone}; shift 2 ;;
    --timezone=*) TIMEZONE=${1#*=}; shift ;;
    --explicit-code) EXPLICIT_CODE=${2:?--explicit-code needs a code}; shift 2 ;;
    --explicit-code=*) EXPLICIT_CODE=${1#*=}; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

# The release path does not inherit a counter choice from the environment. A leaked
# XDG_STATE_HOME is the historical bug; an ambient PD_BUILD_STATE_FILE is the same
# class of mistake, so it is ignored and said out loud.
if [[ -n ${PD_BUILD_STATE_FILE:-} && ${PD_BUILD_STATE_FILE} != "$STATE_FILE" ]]; then
  echo "warning: ignoring ambient PD_BUILD_STATE_FILE=$PD_BUILD_STATE_FILE; using $STATE_FILE (pass --build-state-file to choose it)" >&2
fi

DATE=$(TZ="$TIMEZONE" date +%Y%m%d)
if [[ ! $DATE =~ ^[0-9]{8}$ ]]; then
  echo "error: cannot determine a YYYYMMDD date in $TIMEZONE" >&2
  exit 1
fi

if [[ -n $EXPLICIT_CODE ]]; then
  [[ $EXPLICIT_CODE =~ ^[0-9]+$ ]] || {
    echo "error: --explicit-code must be a non-negative integer (got '$EXPLICIT_CODE')" >&2
    exit 2
  }
  CODE=$EXPLICIT_CODE
  echo "checking explicit versionCode $CODE (counter not touched)" >&2
else
  # shellcheck source=android-env.sh
  . "$ROOT/tools/android-env.sh"
  if ! OUTPUT=$(cd "$ROOT/android" && ./gradlew --console=plain :app:phoneDiaryVersion \
      -PpdBuildStateFile="$STATE_FILE" \
      -PpdBuildDate="$DATE" \
      -PpdAllocateBuild=true 2>&1); then
    echo "error: allocation build failed; no code was allocated" >&2
    printf '%s\n' "$OUTPUT" >&2
    exit 1
  fi
  CODE=$(printf '%s\n' "$OUTPUT" | sed -n 's/^PHONE_DIARY_VERSION_CODE=//p' | tail -1)
  if [[ ! $CODE =~ ^[0-9]+$ ]]; then
    echo "error: Gradle did not report an allocated versionCode" >&2
    printf '%s\n' "$OUTPUT" >&2
    exit 1
  fi
  echo "allocated $CODE from $STATE_FILE (date $DATE)" >&2
fi

if [[ ! -d $REPO_DIR ]]; then
  echo "error: published APK directory not found: $REPO_DIR" >&2
  echo "  set FDROID_REPO_DIR, or pass --repo; a release must not guess that nothing is published" >&2
  exit 1
fi
if ! "$ROOT/tools/check-version-order.sh" "$REPO_DIR" "$PACKAGE" "$CODE"; then
  echo "error: refusing versionCode $CODE: it is not above the published maximum for $PACKAGE in $REPO_DIR" >&2
  exit 1
fi

printf 'PHONE_DIARY_VERSION_CODE=%s\nPHONE_DIARY_STATE_FILE=%s\n' "$CODE" "$STATE_FILE"