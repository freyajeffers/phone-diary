#!/usr/bin/env bash
# The Android half of CI, run locally with the same command CI runs.
#
# Why this exists: `tools/check-ux.sh` covers the portal and the database, and the
# Android job ran only in GitHub Actions. That let the local gate report PASS for days
# while every push failed, because `ktlintCheck` covers per-source-set tasks
# (ktlintMainSourceSetCheck, ktlintAndroidTestSourceSetCheck, …) and nothing local ever
# invoked them. A green local run must mean a green push, or the gate is decoration.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/../android"

# The JDK/SDK preflight is shared with tools/check-ci.sh's targeted semantics run, so the
# two cannot disagree about which Java compiles the app. See tools/android-env.sh.
# shellcheck source=android-env.sh
. "$here/android-env.sh"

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
    app/build/reports/detekt/*.md \
    app/build/reports/lint-results-*.txt; do
    [ -f "$report" ] && echo "  report: $report" >&2
  done
fi
exit "$status"
