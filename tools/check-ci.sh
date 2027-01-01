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
#   1. the offline audit   — every page rendered from views.js and read as text: lang and
#                            alt declarations, heading progression, unique ids, named
#                            controls, plus the existing CSP, landmark, CSRF, SVG and copy
#                            contracts. No database, no network, no browser.
#   2. axe-core            — the same renders in a real Chromium against the real
#                            stylesheet, held to WCAG 2.1 A/AA. Contrast, target size and
#                            anything else that depends on the page being laid out.
#   3. Pa11y               — the same pages through Pa11y's own WCAG2AA pipeline, so a
#                            rule that changes meaning upstream surfaces here even when the
#                            tags layer 2 pins have not moved.
#   4. Compose a11y service — an isolated Docker Compose profile that health-checks the
#                            Portal fixture, then runs axe and Pa11y against it.
#
# The Android Compose semantics contract remains a separate Android source contract below;
# it is not the Docker Compose web accessibility layer.
#
# Layers 2 and 3 need a Chrome or Chromium; `portal/test/a11y/browser.mjs` says which one
# it used and fails with an instruction when there is none. A gate that skips itself when
# it cannot run is worse than no gate.

# Layer 1: the named offline command plus its negative fixture and the existing CSP audit.
# No browser or network is needed by any of these checks.
if ( cd portal && npm run a11y:node && node --test test/a11y/node-audit.test.mjs && node --test test/a11y-csp-audit.test.mjs ); then
  echo "A11Y LAYER 1 (offline Node + markup audit): PASS"
else
  echo "A11Y LAYER 1 (offline Node + markup audit): FAIL" >&2
  fail=1
fi

# Layer 2: axe-core in Chromium, with the serious/critical threshold unit-tested first.
if ( cd portal && node --test test/a11y/axe-gate.test.mjs && npm run a11y:axe ); then
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): PASS"
else
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): FAIL" >&2
  fail=1
fi

# Layer 2b: the snapshot overlay's own axe run. Layer 2 serves static renders with an empty
# /assets script, so it never runs the overlay's script and never sees the dialog it builds
# or the fragment it injects. This drives the real page, script and fragment route and audits
# the modal shut and open (schematic and bounds, desktop and phone), plus focus/dialog
# semantics. A gate that only sees the closed page would pass a modal with no close control.
if ( cd portal && node --test test/a11y/snapshot-modal.test.mjs ); then
  echo "A11Y LAYER 2b (snapshot modal axe, closed and open): PASS"
else
  echo "A11Y LAYER 2b (snapshot modal axe, closed and open): FAIL" >&2
  fail=1
fi

# Layer 3: config-driven Pa11y, WCAG2AA, errors only.
if ( cd portal && npm run a11y:pa11y ); then
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): PASS"
else
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): FAIL" >&2
  fail=1
fi

# The snapshot route and page, audited through the real route in both locales and both
# preview modes. Its own block rather than a line appended to the layers above because it
# is the one a11y test that renders from the route instead of from `pages.mjs`, and a
# failure there should name the route rather than the whole page list.
if ( cd portal && node --test test/a11y/screen-snapshot-a11y.test.mjs ); then
  echo "A11Y SNAPSHOT ROUTE (axe + Pa11y, EN/ES): PASS"
else
  echo "A11Y SNAPSHOT ROUTE (axe + Pa11y, EN/ES): FAIL" >&2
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

# Layer 4: the isolated Docker Compose a11y profile. Its portal fixture has a healthcheck;
# the runner starts only after that check and propagates axe/Pa11y's status to this command.
compose=(docker compose --project-name phone-diary-a11y --file "$here/../compose.a11y.yml" --profile a11y)
if "${compose[@]}" up --build --abort-on-container-exit --exit-code-from a11y; then
  echo "A11Y LAYER 4 (Compose a11y service, axe + Pa11y): PASS"
else
  echo "A11Y LAYER 4 (Compose a11y service, axe + Pa11y): FAIL" >&2
  fail=1
fi
"${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1 || true

# Android's Compose semantics source contract is a separate gate from the four web layers.
if (
  # shellcheck source=android-env.sh
  . "$here/android-env.sh" &&
    cd "$here/../android" &&
    ./gradlew --no-daemon --console=plain \
      :app:testDebugUnitTest --tests 'com.jeffers.phonediary.ui.ComposeSemanticsContractTest'
); then
  echo "ANDROID COMPOSE SEMANTICS CONTRACT: PASS"
else
  echo "ANDROID COMPOSE SEMANTICS CONTRACT: FAIL" >&2
  fail=1
fi

echo
echo "########## stage 1b exit gate: the visual matrices ##########"
# The two screenshot matrices, one per surface. They are here rather than inside the halves
# above because they need a pinned browser and a golden set, and because a failure in either
# is a different kind of answer: the gates above say "this rule is broken", these say "this
# page is not the page we agreed to ship".
#
# Portal: 120 page images — four layout archetypes, five themes, three widths, both 100% and
# 200% type scales — each preceded by a horizontal-overflow measurement, so a golden that was
# "accepted" without being read still fails when a row stops fitting. The snapshot modal adds
# six more: the open dialog at each of the three widths, as a viewport photograph (with the
# backdrop) and as an element capture (the panel alone), for 126 tracked screenshots total.
if ( cd portal && npm run test:visual ); then
  portal_actual=$(find portal/test/visual/__screenshots__ -type f -name '*.png' | wc -l)
  if [ "$portal_actual" -eq 126 ]; then
    echo "VISUAL MATRIX (portal, page matrix + snapshot modal): PASS — $portal_actual screenshot comparisons, 0 failed"
  else
    echo "VISUAL MATRIX (portal): rendered $portal_actual expected screenshots; expected 126 (120 page + 6 modal)" >&2
    fail=1
  fi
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
  summary="android/app/build/test-results/roborazzi/debug/results-summary.json"
  if [ -s "$report" ] && ! grep -q '<failure' "$report" && [ -s "$summary" ]; then
    actual=$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["summary"]["total"])' "$summary")
    if [ "$actual" -eq 270 ]; then
      echo "VISUAL MATRIX (Android, 5 themes x 3 widths x 2 font scales): PASS — $actual screenshot comparisons, 0 failed"
    else
      echo "VISUAL MATRIX (Android): rendered $actual screenshots; expected 270" >&2
      fail=1
    fi
  else
    echo "VISUAL MATRIX (Android): the matrix class did not run, failed, or produced no summary" >&2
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
if python3 tools/test_check_privacy_claims.py >"${TMPDIR:-/tmp}/pd-privacy-claims-tests.log" 2>&1; then
  echo "PRIVACY CLAIM DRIFT SELF-TESTS: PASS — $(sed -n 's/^Ran \([0-9][0-9]*\) tests.*/\1 tests/p' "${TMPDIR:-/tmp}/pd-privacy-claims-tests.log" 2>/dev/null | tail -1)"
else
  echo "PRIVACY CLAIM DRIFT SELF-TESTS: FAIL" >&2
  python3 tools/test_check_privacy_claims.py || true
  fail=1
fi
if python3 tools/check-privacy-claims.py; then
  echo "PRIVACY CLAIM DRIFT: PASS"
else
  echo "PRIVACY CLAIM DRIFT: FAIL" >&2
  fail=1
fi
if bash tools/test-rpc-catalog.sh; then
  echo "RPC CATALOG: PASS"
else
  echo "RPC CATALOG: FAIL" >&2
  fail=1
fi

echo
echo "########## internationalization ##########"
# Phase 20's translation gate. Three portal layers, because each fails differently:
#
#   1. the catalogs   — parity with the English source (same keys, same placeholders, same
#                       plural categories), a sentence for every notice and form-error
#                       code, no key that nothing renders, and CLDR selecting the count.
#   2. the ratchet    — how much English is still compiled into the renderers, per file,
#                       allowed only to fall. A page that is not translated is counted
#                       rather than described as finished.
#   3. the browser    — a translated page at 320px in Spanish and mirrored, held to the
#                       same WCAG 2.2 AA tags as the accessibility gate with the portal's
#                       own script blocked. Its control pages run first.
#
# The Android half is the contract by name: the per-app locale declaration against the
# catalogs, every format specifier and plural form across both languages, and no time mask
# or physical side in the main sources. Both run here so a green local gate means the
# workflow's steps have run too.
if ( cd portal && node --test test/i18n.test.mjs test/i18n-coverage.test.mjs test/i18n/browser.test.mjs ); then
  echo "I18N PORTAL (catalogs, coverage ratchet, RTL in a browser): PASS"
else
  echo "I18N PORTAL: FAIL" >&2
  fail=1
fi
if (
  # shellcheck source=android-env.sh
  . "$here/android-env.sh" &&
    cd "$here/../android" &&
    ./gradlew --no-daemon --console=plain \
      :app:testDebugUnitTest --tests 'com.jeffers.phonediary.i18n.I18nContractTest'
); then
  echo "I18N ANDROID (localeConfig, catalogs, plurals): PASS"
else
  echo "I18N ANDROID: FAIL" >&2
  fail=1
fi

echo
echo "########## schema discipline ##########"
# Three static gates that cost seconds and cover failures a green pgTAP run cannot
# see: duplicate migration versions (Supabase's schema_migrations.version primary
# key cannot record two files with one timestamp), a migration that removes
# something an older APK still sends, and a coupling to a Supabase-provided seam
# that the portability runbook never mentions. All three carry negative-control
# suites, run here by name so an edit to either one cannot quietly drop it.
if ./tools/check-migration-versions.sh; then
  echo "MIGRATION VERSIONS (unique timestamps): PASS"
else
  echo "MIGRATION VERSIONS: FAIL" >&2
  fail=1
fi
if bash tools/test-migration-versions.sh; then
  echo "MIGRATION VERSION TESTS (with negative controls): PASS"
else
  echo "MIGRATION VERSION TESTS: FAIL" >&2
  fail=1
fi
if bash tools/test-migrate-run-status.sh; then
  echo "MIGRATE RUNNER STATUS TESTS (with negative controls): PASS"
else
  echo "MIGRATE RUNNER STATUS TESTS: FAIL" >&2
  fail=1
fi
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
echo "########## offline chain verification (W12-02F / W12-02G) ##########"
# The verifier a parent or a child runs on an exported bundle. Zero dependencies, Node
# standard library only; its own test suite builds real Ed25519/P-256 signed fixtures and
# tampers with each of the six links in turn.
if node --test "$here/../tools/verify-family-chain.test.mjs"; then
  echo "OFFLINE CHAIN VERIFIER (six links, tamper-refusing): PASS"
else
  echo "OFFLINE CHAIN VERIFIER: FAIL" >&2
  fail=1
fi
# The zero-install browser verifier: CSP hashes sealed, wordlist parity, under the line
# budget, then the shipped page driven in Chromium over the same fixtures.
if node tools/verify-standalone/seal.mjs --check && node --test tools/verify-standalone/verify-standalone.test.mjs; then
  echo "STANDALONE VERIFIER (structure, CSP, wordlist parity): PASS"
else
  echo "STANDALONE VERIFIER: FAIL" >&2
  fail=1
fi
if ( cd portal && npx playwright test --config playwright.verify.config.mjs ); then
  echo "STANDALONE VERIFIER IN CHROMIUM (six links, tamper-refusing): PASS"
else
  echo "STANDALONE VERIFIER IN CHROMIUM: FAIL" >&2
  fail=1
fi

echo
echo "########## red team (the absence of a way past the product) ##########"
# Every other section here proves a *feature*. This one proves the absence of a bypass,
# and it is the only section whose pass can be wrong in a way nobody notices: an attack
# that could not run looks exactly like one that was refused unless the tool says so.
# Two steps, in this order:
#
#   1. the suite's own tests — each attack is run against this repository (must be
#      BLOCKED) and against a copy whose defence was broken on purpose (must be
#      BYPASSED), so a rule that stopped firing fails here rather than passing upstairs;
#   2. the attacks themselves, after `check-ux` has left a database up. Exit 1 is a
#      finding; exit 3 is an attack that could not be executed, which is a failure of
#      this gate and not a pass. docs/15-threat-model.md §25.1 says why.
if python3 tools/test_redteam.py >"${TMPDIR:-/tmp}/pd-redteam-tests.log" 2>&1; then
  echo "RED TEAM TESTS (every attack proved able to fail): PASS"
else
  echo "RED TEAM TESTS: FAIL" >&2
  python3 tools/test_redteam.py
  fail=1
fi
if python3 tools/redteam/redteam.py --markdown "${TMPDIR:-/tmp}/pd-redteam.md"; then
  echo "RED TEAM (13 attacks, all blocked): PASS"
else
  echo "RED TEAM: FAIL — a bypass, or an attack that could not be executed" >&2
  cat "${TMPDIR:-/tmp}/pd-redteam.md" 2>/dev/null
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
echo "########## witnessing and offline verification ##########"
# The half of the integrity story that runs outside this host: a monitor a parent runs in her
# own account, and two verifiers that check an export with no network. Five steps, because
# they fail differently:
#
#   1. the monitor — every check, the state file, quiet hours, the object-lock and write-token
#      posture, and the SigV4 signer against botocore's known answers;
#   2. the Python verifier — the rule set, the eighteen fixture bundles and their expected
#      findings, the PDF's own cross-reference table;
#   3. the shipped page — the bytes in verify.html run in a `vm`, its CSP hashes recomputed, and
#      every rule and every derived number compared with the Python half;
#   4. the fixture file still matches its generator;
#   5. verify.html still matches its sources and its CSP hashes.
#
# Neither verifier is the other's oracle: the expected findings and the derived statistics are
# written by the generator, so an implementation that drifts fails on both sides.
witnessing=0
if python3 tools/witness/test_deadman_monitor.py >"${TMPDIR:-/tmp}/pd-witness-tests.log" 2>&1; then
  echo "WITNESS MONITOR: PASS — $(grep -c '\.\.\. ok' "${TMPDIR:-/tmp}/pd-witness-tests.log" 2>/dev/null || echo 0) cases"
else
  echo "WITNESS MONITOR: FAIL" >&2
  python3 tools/witness/test_deadman_monitor.py || true
  witnessing=1
fi
# The contract document (docs/specs/KB-S0-5A2-contract.md) is normative for the three
# components above, and this holds it to the code: a renamed check, a changed severity or a
# threshold moved without the document fails here, not in a reviewer's memory.
if python3 tools/witness/test_witnessing_contract.py >"${TMPDIR:-/tmp}/pd-witness-contract.log" 2>&1; then
  echo "WITNESS CONTRACT (document vs code): PASS"
else
  echo "WITNESS CONTRACT (document vs code): FAIL" >&2
  python3 tools/witness/test_witnessing_contract.py || true
  witnessing=1
fi
# The simulated run: a real S3-compatible endpoint on loopback (SigV4 verified, write-once
# enforced), checkpoints appended by the real worm_put client, ticks run by the real monitor
# CLI, and every resulting chk_*.json validated against the contract's schema. The unit
# tests prove each check fires; this proves the pieces are wired to each other.
if python3 tools/witness/drill_worm_checkpoints.py >"${TMPDIR:-/tmp}/pd-witness-drill.log" 2>&1; then
  echo "WITNESS DRILL (simulated run against a live endpoint): PASS"
else
  echo "WITNESS DRILL (simulated run against a live endpoint): FAIL" >&2
  tail -40 "${TMPDIR:-/tmp}/pd-witness-drill.log" || true
  witnessing=1
fi
if python3 tools/verify/test_verify_bundle.py >"${TMPDIR:-/tmp}/pd-verify-tests.log" 2>&1; then
  echo "OFFLINE VERIFIER (python): PASS — $(sed -n 's/^Ran \([0-9][0-9]*\) tests.*/\1 tests/p' "${TMPDIR:-/tmp}/pd-verify-tests.log" 2>/dev/null | tail -1)"
else
  echo "OFFLINE VERIFIER (python): FAIL" >&2
  python3 tools/verify/test_verify_bundle.py || true
  witnessing=1
fi
if node --test tools/verify/test_verify_html.mjs >"${TMPDIR:-/tmp}/pd-verify-page.log" 2>&1; then
  echo "OFFLINE VERIFIER (shipped page): PASS — $(sed -n 's/^# pass \([0-9]*\)$/\1 tests/p' "${TMPDIR:-/tmp}/pd-verify-page.log" 2>/dev/null | tail -1)"
else
  echo "OFFLINE VERIFIER (shipped page): FAIL" >&2
  node --test tools/verify/test_verify_html.mjs || true
  witnessing=1
fi
# The monitor's own RED/AMBER classification, recomputed offline from a bundle: the
# checkpoint schema, WORM slot discipline, the scoped write-token rule and the verdict.
# Both halves (posture.py and the page) are held to one generated case file.
if python3 tools/verify/test_posture.py >"${TMPDIR:-/tmp}/pd-posture-tests.log" 2>&1; then
  echo "OFFLINE VERIFIER (posture classification): PASS — $(sed -n 's/^Ran \([0-9][0-9]*\) tests.*/\1 tests/p' "${TMPDIR:-/tmp}/pd-posture-tests.log" 2>/dev/null | tail -1)"
else
  echo "OFFLINE VERIFIER (posture classification): FAIL" >&2
  python3 tools/verify/test_posture.py || true
  witnessing=1
fi
# The browser acceptance check: the shipped page opened over file:// in Chromium,
# every fixture bundle dropped through the real file input, and the network log must
# contain nothing but the page itself. Skipped where no Chromium is installed (the CI
# tools runner has none; the static CSP/parity tests above still run there).
if command -v node >/dev/null 2>&1 && node tools/verify/browser_check.mjs --probe-only >/dev/null 2>&1; then
  if node tools/verify/browser_check.mjs >"${TMPDIR:-/tmp}/pd-verify-browser.log" 2>&1; then
    echo "OFFLINE VERIFIER (browser, file://): PASS — $(tail -1 "${TMPDIR:-/tmp}/pd-verify-browser.log")"
  else
    echo "OFFLINE VERIFIER (browser, file://): FAIL" >&2
    tail -40 "${TMPDIR:-/tmp}/pd-verify-browser.log" || true
    witnessing=1
  fi
  # The integration run: a live monitor cycle over the drill's loopback endpoint, the
  # resulting objects packaged as a witness bundle, and that one bundle handed to both
  # verifiers (the Python CLI and the shipped page). The unit suites prove each piece; this
  # proves the seam between them -- that the bytes a real tick leaves are the bytes both
  # verifiers accept, and that a RED tick and each tamper are caught by both.
  if python3 tools/verify/integration_run.py >"${TMPDIR:-/tmp}/pd-integration.log" 2>&1; then
    echo "WITNESS INTEGRATION (monitor -> bundle -> both verifiers): PASS"
  else
    echo "WITNESS INTEGRATION (monitor -> bundle -> both verifiers): FAIL" >&2
    tail -60 "${TMPDIR:-/tmp}/pd-integration.log" || true
    witnessing=1
  fi
else
  echo "OFFLINE VERIFIER (browser, file://): SKIPPED — no Chromium on this machine"
  echo "WITNESS INTEGRATION (monitor -> bundle -> both verifiers): SKIPPED — no Chromium on this machine"
fi
if python3 tools/verify/test_witness_bundle.py >"${TMPDIR:-/tmp}/pd-witness-bundle-tests.log" 2>&1; then
  echo "WITNESS BUNDLE VERIFIER: PASS — $(sed -n 's/^Ran \([0-9][0-9]*\) tests.*/\1 tests/p' "${TMPDIR:-/tmp}/pd-witness-bundle-tests.log" 2>/dev/null | tail -1)"
else
  echo "WITNESS BUNDLE VERIFIER: FAIL" >&2
  python3 tools/verify/test_witness_bundle.py || true
  witnessing=1
fi
if python3 tools/verify/gen-fixtures.py --check; then
  echo "VERIFY FIXTURES (generator drift): PASS"
else
  echo "VERIFY FIXTURES: FAIL" >&2
  witnessing=1
fi
if python3 -W ignore tools/verify/gen-witness-fixtures.py --check; then
  echo "WITNESS BUNDLE FIXTURES (generator drift): PASS"
else
  echo "WITNESS BUNDLE FIXTURES: FAIL" >&2
  witnessing=1
fi
if python3 tools/verify/build_verify.py --check; then
  echo "VERIFY PAGE (source drift, CSP hashes): PASS"
else
  echo "VERIFY PAGE: FAIL" >&2
  witnessing=1
fi
if [ "$witnessing" -eq 0 ]; then
  echo "WITNESSING: PASS"
else
  echo "WITNESSING: FAIL" >&2
  fail=1
fi

# The server side of witnessing: the anchoring daemon that builds zero-PII checkpoints,
# speaks RFC 3161 and Rekor hashedrekord, signs S3/R2 PUTs by hand and appends to the
# parent's bucket. No network, no bucket, no signing key leaves the fixtures.
if node --test tools/witness/anchor-chains.test.mjs >"${TMPDIR:-/tmp}/pd-anchor-tests.log" 2>&1; then
  echo "WITNESS ANCHORING: PASS — $(sed -n 's/^# pass \([0-9]*\)$/\1 tests/p' "${TMPDIR:-/tmp}/pd-anchor-tests.log" 2>/dev/null | tail -1)"
else
  echo "WITNESS ANCHORING: FAIL" >&2
  node --test tools/witness/anchor-chains.test.mjs || true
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
echo "########## launch gate: definition, ledger and negative controls ##########"
# The v1.0.0 launch gate (tools/release-gate.sh) is only as good as the checklist that
# defines it: a dropped row, a renamed script or a ledger that no longer parses would
# otherwise surface on launch day. These three checks are cheap and offline — the gate
# itself, which needs the portal, the stack and eventually a handset, stays a deliberate
# run (tools/release-gate.sh), not a step in this mirror.
if python3 tools/launch/test_launch_gate.py >"${TMPDIR:-/tmp}/pd-launch-gate-tests.log" 2>&1; then
  echo "LAUNCH GATE NEGATIVE CONTROLS: PASS — $(grep -c '^test_' "${TMPDIR:-/tmp}/pd-launch-gate-tests.log" 2>/dev/null || echo 0) cases"
else
  echo "LAUNCH GATE NEGATIVE CONTROLS: FAIL" >&2
  tail -40 "${TMPDIR:-/tmp}/pd-launch-gate-tests.log" >&2
  fail=1
fi
if python3 tools/launch/checklist.py verify-definition; then
  echo "LAUNCH GATE DEFINITION (every plan bullet covered): PASS"
else
  echo "LAUNCH GATE DEFINITION: FAIL" >&2
  fail=1
fi
if python3 tools/launch/evidence.py --check; then
  echo "LAUNCH GATE EVIDENCE LEDGER: PASS"
else
  echo "LAUNCH GATE EVIDENCE LEDGER: FAIL" >&2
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
# The drill's artifact handling (digest-pinned image, digest taken over the stream that is
# decrypted, no plaintext dump), the embedder's sandbox and credential, the stack
# firewall's DOCKER-USER rules, and the ops status page's exit status: each one is a
# property that fails silently in production, so each one is checked here and in the
# workflow (R12-SC-04..08).
python3 tools/backup/test_verify_restore.py || plumbing=1
python3 tools/backup/test_verify_restore_stream.py || plumbing=1
python3 deploy/test_embed_worker.py || plumbing=1
python3 deploy/test_stack_firewall.py || plumbing=1
node --test tools/ops/test_worker_token.mjs || plumbing=1
bash tools/ops/test_status.sh || plumbing=1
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
# The release allocator: one pinned counter in every environment, and a reset counter
# refused before a build. Runs on the host with the real Gradle allocator (no device,
# no keystore: --print-version-code stops before the build).
bash tools/test-release-code-allocation.sh || plumbing=1
# The signing allowlist: every copy of the release certificate (the Android updater, the
# portal page, the release scripts, the watcher pin) is held to one file, and the checker's
# own negative controls prove it can notice a disagreement (R10-SC-02).
python3 tools/test_check_signing_allowlist.py >"${TMPDIR:-/tmp}/pd-allowlist-tests.log" 2>&1 || plumbing=1
python3 tools/check-signing-allowlist.py || plumbing=1
# The QR lockfile's own digest is pinned beside the hash-checked install, and the guard
# reading it is proved to refuse a tampered lock (R10-SC-01).
bash tools/test-qr-lock-pin.sh || plumbing=1

# The Wave S0-2B cutover gate's operator handle: it reports the fleet verdict, records
# nothing when the fleet is not ready, and never prints the connection string. The SQL
# half (readiness, append-only record) is pgTAP 71.
./tools/fleet/test-envelope-v2-cutover.sh || plumbing=1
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

# ci.yml also runs the Edge Functions suite, the First-run e2e, and
# `--diffoscope require`; this mirror runs the exit gates and the named checks
# above, so its claim is deliberately narrower than the whole workflow.
echo
if [ "$fail" -eq 0 ]; then
  echo "CI MIRROR: PASS — exit gates and named checks; see ci.yml for the full job"
else
  echo "CI MIRROR: FAIL" >&2
fi
exit "$fail"
