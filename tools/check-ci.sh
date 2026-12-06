#!/usr/bin/env bash
# Both CI jobs, locally, plus the Stage 1A exit gate that runs by name.
#
# The two halves were separate scripts and only one of them was ever run by hand, so a
# green local run said nothing about half of what a push has to pass. This runs both and
# reports each, then fails if either did.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

fail=0

echo "########## stage 1a exit gate ##########"
# These two also run inside the halves below (the portal units and the unit-test task), and
# running them here by name is what stops a later edit to either half from dropping them
# silently. Both are quick and neither needs a database or a network, so a broken page or a
# lost heading fails in seconds rather than after the long gates.
if ( cd portal && node --test test/a11y-csp-audit.test.mjs ); then
  echo "PORTAL A11Y/CSP AUDIT: PASS"
else
  echo "PORTAL A11Y/CSP AUDIT: FAIL" >&2
  fail=1
fi
# The semantics contract reads the app's own source, so it needs the JDK and SDK preflight
# the Android half uses and nothing else. `--tests` runs this class alone, so a screen that
# lost its heading or its 48dp floor is named here instead of inside a 600-test task.
if (
  # shellcheck source=android-env.sh
  . "$here/android-env.sh" &&
    cd "$here/../android" &&
    ./gradlew --no-daemon --console=plain \
      :app:testDebugUnitTest --tests 'com.jeffers.phonediary.ui.ComposeSemanticsContractTest'
); then
  echo "COMPOSE SEMANTICS CONTRACT: PASS"
else
  echo "COMPOSE SEMANTICS CONTRACT: FAIL" >&2
  fail=1
fi

echo
echo "########## portal and database ##########"
if ./tools/check-ux.sh; then
  echo "PORTAL GATE: PASS"
else
  echo "PORTAL GATE: FAIL" >&2
  fail=1
fi

echo
echo "########## android ##########"
if ./tools/check-android.sh; then
  :
else
  fail=1
fi

echo
if [ "$fail" -eq 0 ]; then
  echo "CI MIRROR: PASS — the exit gate and both jobs, same commands as the workflow"
else
  echo "CI MIRROR: FAIL" >&2
fi
exit "$fail"
