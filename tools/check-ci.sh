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

echo "########## accessibility: four layers ##########"
# The Stage 1A/1B exit gate, as four layers rather than one, because each of them can fail
# in a way the others cannot:
#
#   1. the offline audit   — every page rendered from views.js and read as text: inline
#                            style/handlers under the CSP, one main and one h1, a name on
#                            every control, a CSRF token on every POST form, a name on every
#                            SVG, and no "she/her" in the copy. No database, no network,
#                            no browser.
#   2. axe-core            — the same renders in a real Chromium against the real
#                            stylesheet, held to WCAG 2.1 A/AA. Contrast, target size and
#                            anything else that depends on the page being laid out.
#   3. Pa11y               — the same pages through Pa11y's own WCAG2AA pipeline, so a
#                            rule that changes meaning upstream surfaces here even when the
#                            tags layer 2 pins have not moved.
#   4. Compose semantics   — the Android half: headings, merged statuses, the announced
#                            progress range, the 48dp floor, colour literals.
#
# Layers 2 and 3 need a Chrome or Chromium; `portal/test/a11y/browser.mjs` says which one
# it used and fails with an instruction when there is none. A gate that skips itself when
# it cannot run is worse than no gate.

# Layer 1: the audit that also runs inside the portal unit sweep below, named here so a
# later edit to that sweep cannot drop it without failing this line.
if ( cd portal && node --test test/a11y-csp-audit.test.mjs ); then
  echo "A11Y LAYER 1 (offline markup audit): PASS"
else
  echo "A11Y LAYER 1 (offline markup audit): FAIL" >&2
  fail=1
fi

# Layer 2: axe-core in Chromium.
if ( cd portal && node --test test/a11y/axe.test.mjs ); then
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): PASS"
else
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): FAIL" >&2
  fail=1
fi

# Layer 3: Pa11y, WCAG2AA, errors only.
if ( cd portal && node --test test/a11y/pa11y.test.mjs ); then
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): PASS"
else
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): FAIL" >&2
  fail=1
fi

# Layer 4: the Compose semantics contract. It reads the app's own source, so it needs the
# JDK and SDK preflight the Android half uses and nothing else. `--tests` runs this class
# alone, so a screen that lost its heading or its 48dp floor is named here instead of
# inside a 600-test task.
if (
  # shellcheck source=android-env.sh
  . "$here/android-env.sh" &&
    cd "$here/../android" &&
    ./gradlew --no-daemon --console=plain \
      :app:testDebugUnitTest --tests 'com.jeffers.phonediary.ui.ComposeSemanticsContractTest'
); then
  echo "A11Y LAYER 4 (Compose semantics contract): PASS"
else
  echo "A11Y LAYER 4 (Compose semantics contract): FAIL" >&2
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
