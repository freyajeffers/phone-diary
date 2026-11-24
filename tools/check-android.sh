#!/usr/bin/env bash
# The Android half of CI, run locally with the same command CI runs.
#
# Why this exists: `tools/check-ux.sh` covers the portal and the database, and the
# Android job ran only in GitHub Actions. That let the local gate report PASS for days
# while every push failed, because `ktlintCheck` covers per-source-set tasks
# (ktlintMainSourceSetCheck, ktlintAndroidTestSourceSetCheck, …) and nothing local ever
# invoked them. A green local run must mean a green push, or the gate is decoration.
set -uo pipefail
cd "$(dirname "$0")/../android"

# The host profile exports JAVA_HOME=25, and `${JAVA_HOME:-17}` happily uses it: AGP parses
# Kotlin badly under 25 and detekt fails with a bare "25.0.5.1" that reads like a version
# mismatch. Verify the version rather than trusting the variable. PD_ALLOW_ANY_JDK=1 skips
# the check for someone deliberately testing a newer JDK.
JDK17=/usr/lib/jvm/java-17-openjdk-arm64
java_major() { "${1}/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1; }
if [ "${PD_ALLOW_ANY_JDK:-0}" != "1" ]; then
  if [ "$(java_major "${JAVA_HOME:-}")" != "17" ]; then
    if [ -x "$JDK17/bin/java" ]; then
      [ -n "${JAVA_HOME:-}" ] && echo "note: JAVA_HOME=${JAVA_HOME} is not 17; using $JDK17" >&2
      export JAVA_HOME="$JDK17"
    else
      echo "error: no JDK 17 found; detekt and AGP both need it (set PD_ALLOW_ANY_JDK=1 to try anyway)." >&2
      exit 1
    fi
  fi
fi

export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$ANDROID_HOME}

if [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "error: JAVA_HOME=$JAVA_HOME has no java binary." >&2
  echo "  AGP needs JDK 17; the host default (25) fails to parse Kotlin." >&2
  exit 1
fi
if [ ! -d "$ANDROID_HOME/platforms" ]; then
  echo "error: ANDROID_HOME=$ANDROID_HOME has no platforms directory." >&2
  exit 1
fi

# Kept byte-identical to .github/workflows/ci.yml's "Quality gates" step. If one
# changes, change both — a mirror that runs a different command is worse than none,
# because it is trusted.
echo "== android quality gates =="
echo "  jdk: $JAVA_HOME"
echo "  sdk: $ANDROID_HOME"
"$PWD/gradlew" --no-daemon --console=plain \
  :app:ktlintCheck :app:detekt :app:lintDebug \
  :app:testDebugUnitTest :app:assembleDebug
status=$?

if [ "$status" -eq 0 ]; then
  echo "ANDROID GATES: PASS"
else
  echo "ANDROID GATES: FAIL" >&2
  # Point at the reports rather than making the reader re-run the build.
  for report in \
    app/build/reports/ktlint/*/*.txt \
    app/build/reports/detekt/*.txt \
    app/build/reports/lint-results-*.txt; do
    [ -f "$report" ] && echo "  report: $report" >&2
  done
fi
exit "$status"
