#!/usr/bin/env bash
# Run the Portal's four accessibility layers in one reproducible command.
#
# Layers 1-3 run from the checked-out Portal. Layer 4 builds the isolated Docker Compose
# a11y profile, waits for its healthcheck, and runs the same axe/Pa11y policy against the
# service over the Compose network. The profile is opt-in and is torn down on exit.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

fail=0
project="phone-diary-a11y"
compose=(docker compose --project-name "$project" --file "$PWD/compose.a11y.yml" --profile a11y)

cleanup() {
  "${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT INT TERM

echo "########## accessibility: four layers ##########"

# Layer 1: offline markup and Portal structure. No browser, database, or network.
if ( cd portal && npm run a11y:node && node --test test/a11y/node-audit.test.mjs && node --test test/a11y-csp-audit.test.mjs ); then
  echo "A11Y LAYER 1 (offline Node + markup audit): PASS"
else
  echo "A11Y LAYER 1 (offline Node + markup audit): FAIL" >&2
  fail=1
fi

# Layer 2: axe-core in Chromium against the real stylesheet.
if ( cd portal && node --test test/a11y/axe-gate.test.mjs && npm run a11y:axe ); then
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): PASS"
else
  echo "A11Y LAYER 2 (axe-core, WCAG A/AA): FAIL" >&2
  fail=1
fi

# Layer 2b: the real snapshot overlay lifecycle and its open-state axe scan.
if ( cd portal && node --test test/a11y/snapshot-modal.test.mjs ); then
  echo "A11Y LAYER 2b (snapshot modal axe, closed and open): PASS"
else
  echo "A11Y LAYER 2b (snapshot modal axe, closed and open): FAIL" >&2
  fail=1
fi

# Layer 3: config-driven Pa11y. The runner fails only when Pa11y reports an error; warnings
# remain visible, and pa11y.config.json has no ignored selectors.
if ( cd portal && npm run a11y:pa11y ); then
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): PASS"
else
  echo "A11Y LAYER 3 (Pa11y, WCAG2AA): FAIL" >&2
  fail=1
fi

# Route-level snapshot accessibility remains adjacent to the four shared-render layers.
if ( cd portal && node --test test/a11y/screen-snapshot-a11y.test.mjs ); then
  echo "A11Y SNAPSHOT ROUTE (axe + Pa11y, EN/ES): PASS"
else
  echo "A11Y SNAPSHOT ROUTE (axe + Pa11y, EN/ES): FAIL" >&2
  fail=1
fi

# No-JavaScript parity is an accessibility-adjacent contract: every page must stand alone
# before enhancement, and the same controls prove that the comparison can fail.
if ( cd portal && node --test test/nojs/zero-js-parity.test.mjs ); then
  echo "ZERO-JS PARITY (scripts off vs on, with negative controls): PASS"
else
  echo "ZERO-JS PARITY: FAIL" >&2
  fail=1
fi

# Layer 4: isolated Compose profile. `up` waits for both the real Portal app and the
# deterministic fixture service before the a11y runner starts; --exit-code-from propagates
# axe/Pa11y's verdict to this command.
if "${compose[@]}" up --build --abort-on-container-exit --exit-code-from a11y; then
  echo "A11Y LAYER 4 (Compose a11y service, axe + Pa11y): PASS"
else
  echo "A11Y LAYER 4 (Compose a11y service, axe + Pa11y): FAIL" >&2
  fail=1
fi

if [ "$fail" -eq 0 ]; then
  echo "A11Y GATE: PASS (layers 1-4)"
else
  echo "A11Y GATE: FAIL" >&2
  exit 1
fi
