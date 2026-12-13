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
#
# The first three task names are deliberately unqualified. Gradle resolves an
# unqualified name in every project that has the task, so `ktlintCheck` here means
# :core-security:ktlintCheck, :core-data:ktlintCheck, :core-ui:ktlintCheck,
# :feature-guard:ktlintCheck, :feature-admin:ktlintCheck and :app:ktlintCheck. A
# `:app:` prefix would cover only the last one — which is how the split could land
# with four modules nobody ever formatted. The two that stay qualified are app-only
# by nature: only an application has a unit-test suite and an APK.
echo "== android quality gates =="
echo "  jdk: $JAVA_HOME"
echo "  sdk: $ANDROID_HOME"
"$PWD/gradlew" --no-daemon --console=plain \
  ktlintCheck detekt lintDebug \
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
  exit "$status"
fi

# The compiled manifest, after the build that produced it. Source-level checks cannot see
# a receiver the manifest merger renamed, a build-type flag, or an APK that was already
# built before the change; aapt2 can. This is the CI shape of the gate (--allow-debug
# skips only the release-signing check, which needs the key this host does not use for a
# debug build), and tools/test-verify-dpc-manifest.sh proves every rejection it claims.
echo
echo "== DPC manifest gate =="
dpc_status=0
"$here/test-verify-dpc-manifest.sh" || dpc_status=1
"$here/verify-dpc-manifest.sh" --allow-debug \
  --apk "$PWD/app/build/outputs/apk/debug/app-debug.apk" || dpc_status=1
if [ "$dpc_status" -eq 0 ]; then
  echo "DPC GATE: PASS"
else
  echo "DPC GATE: FAIL" >&2
  exit 1
fi

# The dependency pin list itself, before the build reads it: a verification-metadata file
# that has been switched back to "do not check" reads exactly like one that is doing its
# job (R12-SC-08), and the negative controls prove each rule bites.
echo
echo "== gradle dependency pins =="
pin_status=0
python3 "$here/check-gradle-pins.py" || pin_status=1
python3 "$here/test_check_gradle_pins.py" >/dev/null || pin_status=1
if [ "$pin_status" -eq 0 ]; then
  echo "GRADLE PINS: PASS"
else
  echo "GRADLE PINS: FAIL" >&2
  exit 1
fi
