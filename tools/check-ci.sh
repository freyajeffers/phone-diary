#!/usr/bin/env bash
# Both CI jobs, locally, plus the Stage 1A and 1B exit gates that run by name.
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

# The zero-JS parity gate. Separate from the accessibility layers because it asks a
# different question: not "can this page be used", but "does this page work at all without
# the one script the portal ships", and "does turning that script on add anything a parent
# could not already read". It renders every page twice in one Chromium — scripts off, then
# on — and fails when the first render cannot stand alone or the second one removes,
# rewrites or supplies content outside a `data-enhance-only` region. Two control pages run
# through the same checks first, so the gate proves it can fail before it reports a pass.
if ( cd portal && node --test test/nojs/zero-js-parity.test.mjs ); then
  echo "ZERO-JS PARITY (scripts off vs on, with negative controls): PASS"
else
  echo "ZERO-JS PARITY: FAIL" >&2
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
echo "########## stage 1b exit gate: the visual matrices ##########"
# The two screenshot matrices, one per surface. They are here rather than inside the halves
# above because they need a pinned browser and a golden set, and because a failure in either
# is a different kind of answer: the gates above say "this rule is broken", these say "this
# page is not the page we agreed to ship".
#
# Portal: 72 images — four layout archetypes, five themes, three widths, 200% type in every
# theme and 100% in the light one — each preceded by a horizontal-overflow measurement, so a
# golden that was "accepted" without being read still fails when a row stops fitting.
if ( cd portal && npx playwright test ); then
  echo "VISUAL MATRIX (portal, 5 themes x 3 widths x 200% type): PASS"
else
  echo "VISUAL MATRIX (portal): FAIL" >&2
  fail=1
fi

# Android: five themes x three widths x 100%/200% font through Robolectric's native
# graphics, compared against the committed PNGs. The filter keeps this to the matrix class;
# the report check beside it is what stops a renamed class from turning the step green
# without rendering anything.
if (
  # shellcheck source=android-env.sh
  . "$here/android-env.sh" &&
    cd "$here/../android" &&
    ./gradlew --no-daemon --console=plain \
      :app:verifyRoborazziDebug --tests 'com.jeffers.phonediary.ui.PhoneDiaryVisualMatrixTest'
); then
  report="android/app/build/test-results/testDebugUnitTest/TEST-com.jeffers.phonediary.ui.PhoneDiaryVisualMatrixTest.xml"
  if [ -s "$report" ] && ! grep -q '<failure' "$report"; then
    echo "VISUAL MATRIX (Android, 5 themes x 3 widths x 2 font scales): PASS — $(grep -c '<testcase' "$report") matrix methods, 60 renders compared"
  else
    echo "VISUAL MATRIX (Android): the matrix class did not run or failed" >&2
    fail=1
  fi
else
  echo "VISUAL MATRIX (Android): FAIL" >&2
  fail=1
fi

echo
echo "########## licence, attribution and governance ##########"
# GPL-3.0 is a promise about the whole distributed artifact, not about the files we wrote:
# a dependency, a transitive artifact, or an unclassified licence breaks it while every
# other gate stays green. The audit classifies every declared Android coordinate and every
# locked portal package against tools/licensing/policy.json, refuses Google Play Services,
# Firebase and advertising SDKs by coordinate anywhere in the verification metadata, and
# holds NOTICE to the attribution the distributed licences require — including the copy the
# app ships in assets/. The self-tests run first because a gate that cannot fail is
# decoration, and they build their own deliberately broken repositories to prove it can.
if node tools/licensing/test_license_audit.mjs >"${TMPDIR:-/tmp}/pd-licence-tests.log" 2>&1; then
  echo "LICENCE AUDIT SELF-TESTS: PASS — $(grep -c '^ok ' "${TMPDIR:-/tmp}/pd-licence-tests.log" 2>/dev/null || echo 0) cases"
else
  echo "LICENCE AUDIT SELF-TESTS: FAIL" >&2
  tail -40 "${TMPDIR:-/tmp}/pd-licence-tests.log" >&2
  fail=1
fi
if node tools/licensing/license-audit.mjs; then
  echo "LICENCE AUDIT: PASS"
else
  echo "LICENCE AUDIT: FAIL" >&2
  fail=1
fi

# The other half of an open-source release: the documents a stranger needs, saying the
# things that make them useful (a private channel, severity tiers, the DCO line), the
# storefront inside F-Droid's character limits, and a devcontainer pinned to the JDK and
# SDK the modules compile against. Same shape as the licence audit — self-tests first,
# because each rule has a broken tree it is proved against.
if node tools/governance/check-docs.mjs --self-test >"${TMPDIR:-/tmp}/pd-governance-tests.log" 2>&1; then
  echo "GOVERNANCE SELF-TESTS: PASS — $(tail -1 "${TMPDIR:-/tmp}/pd-governance-tests.log" 2>/dev/null || echo 0)"
else
  echo "GOVERNANCE SELF-TESTS: FAIL" >&2
  tail -40 "${TMPDIR:-/tmp}/pd-governance-tests.log" >&2
  fail=1
fi
if node tools/governance/check-docs.mjs; then
  echo "GOVERNANCE DOCUMENTS: PASS"
else
  echo "GOVERNANCE DOCUMENTS: FAIL" >&2
  fail=1
fi

echo
echo "########## schema discipline ##########"
# Two static gates that cost seconds and cover the failures a green pgTAP run
# cannot see: a migration that removes something an older APK still sends, and a
# coupling to a Supabase-provided seam that the portability runbook never
# mentions. Both carry negative-control suites, run here by name so an edit to
# either one cannot quietly drop it.
if python3 tools/migrate/policy.py --check; then
  echo "MIGRATION DISCIPLINE (expand-and-contract): PASS"
else
  echo "MIGRATION DISCIPLINE: FAIL" >&2
  fail=1
fi
if python3 tools/migrate/test_policy.py >/dev/null 2>&1; then
  echo "MIGRATION DISCIPLINE TESTS (with negative controls): PASS"
else
  echo "MIGRATION DISCIPLINE TESTS: FAIL" >&2
  python3 tools/migrate/test_policy.py
  fail=1
fi
if python3 tools/migrate/portability.py --strict; then
  echo "PORTABILITY SEAMS (every seam documented): PASS"
else
  echo "PORTABILITY SEAMS: FAIL" >&2
  fail=1
fi
if python3 tools/migrate/test_portability.py >/dev/null 2>&1; then
  echo "PORTABILITY TESTS (with negative controls): PASS"
else
  echo "PORTABILITY TESTS: FAIL" >&2
  python3 tools/migrate/test_portability.py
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
echo "########## diary search retrieval ##########"
# The plan's blocking retrieval SLAs, measured rather than asserted: MRR@5 >= 0.85,
# Hit@1 >= 0.75, hybrid p95 < 250 ms, and `total` covering the rows beside it. The
# vectors are recorded in the fixture, so this is deterministic and needs no Ollama —
# the embedder being *absent* is itself one of the assertions (the search must fail
# fast to words rather than hang). `--scale` seeds filler events so the latency is
# measured against an HNSW index and not a sequential scan of 24 rows.
if node tools/eval/search-bench.mjs --scale "${PD_SEARCH_BENCH_SCALE:-2000}"; then
  echo "SEARCH RETRIEVAL: PASS"
else
  echo "SEARCH RETRIEVAL: FAIL" >&2
  fail=1
fi

echo
echo "########## hardware-in-the-loop bench (offline) ##########"
# The bench exists because a handset cannot be assumed, so its gate cannot assume one either.
# Two steps: the shipped OEM catalogue has to be something the matrix can diff, and every
# verdict rule is replayed over the fixtures in tools/fixtures/hil/ — eight captures across
# API 31-36, four vendors and both tiers — with a negative control per rule and a stub adb
# for the script's device path. A real phone is not attached on purpose: that is the run
# `tools/test-device-owner-hil.sh` does, and its output goes in the release ledger.
if python3 tools/hil/oem_matrix.py --check; then
  echo "OEM QUIRK MATRIX (shipped catalogue usable): PASS"
else
  echo "OEM QUIRK MATRIX: FAIL" >&2
  fail=1
fi
if python3 tools/test_hil_bench.py >"${TMPDIR:-/tmp}/pd-hil-tests.log" 2>&1; then
  echo "HIL BENCH (parsers, fixtures, negative controls): PASS — $(grep -c ' \.\.\. ok' "${TMPDIR:-/tmp}/pd-hil-tests.log" 2>/dev/null || echo 0) cases"
else
  echo "HIL BENCH: FAIL" >&2
  python3 tools/test_hil_bench.py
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
echo "########## release plumbing ##########"
# The tools a release depends on, exercised against fixtures they build themselves:
# the watcher's mirror hook, the signed-repository mirror and its failover check, and
# the comparer that decides the reproducibility verdict. None of it needs a bucket, a
# key or a network.
plumbing=0
python3 deploy/test_fdroid_watcher.py || plumbing=1
python3 deploy/test_fdroid_mirror.py || plumbing=1
python3 tools/test_reproducible_build.py || plumbing=1
# The backup unit and its completion sentinel: the one ops script whose failure is silent
# by design, run against a fake pg_dump/age so both the published and failed paths are
# exercised. /metrics and the SLO watchdog both read the file it writes.
python3 tools/backup/test_run_backup.py || plumbing=1
python3 tools/backup/test_dr_drill.py || plumbing=1
# The compiled-in policy signing pin (R12-A2-02): the value build-release.sh passes to
# Gradle, and the refusals that stop a plausible-but-wrong one from dropping the pin.
./tools/test-pinned-signing-keys.sh || plumbing=1
# The workflow itself, read as text: the licence and governance steps are asserted to be
# there and to run both halves, and the Supabase CLI is asserted to come from the lockfile
# rather than a floating install. Without this, "the audit runs in CI" is a sentence in a
# changelog that the next workflow edit silently makes false.
bash tools/test-ci-config.sh || plumbing=1
if [ "$plumbing" -eq 0 ]; then
  echo "RELEASE PLUMBING: PASS"
else
  echo "RELEASE PLUMBING: FAIL" >&2
  fail=1
fi

echo
echo "########## reproducible release build ##########"
# Two release builds from two copies of the tracked tree, compared with the signing
# block removed. This is the claim a published APK makes: the unsigned bytes are
# reproducible, so a third party can rebuild it and check our signature with
# apksigcopier. It is the slowest step here by design — a double build is what it
# costs to say "reproducible" instead of hoping.
if python3 tools/reproducible_build.py \
     --json "${TMPDIR:-/tmp}/pd-reproducible-$(git rev-parse --short HEAD).json"; then
  echo "REPRODUCIBLE BUILD: PASS"
else
  echo "REPRODUCIBLE BUILD: FAIL" >&2
  fail=1
fi

echo
if [ "$fail" -eq 0 ]; then
  echo "CI MIRROR: PASS — the exit gate and both jobs, same commands as the workflow"
else
  echo "CI MIRROR: FAIL" >&2
fi
exit "$fail"
