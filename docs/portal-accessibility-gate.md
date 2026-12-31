# Portal accessibility gate

The Portal accessibility gate is split into deterministic markup checks and a browser check.
Both commands run from `portal/`:

```sh
npm run a11y:node  # Layer 1: offline Node markup audit
npm run a11y:axe   # Layer 2: axe-core in headless Chrome
```

## Layer 1 — `a11y:node`

`test/a11y/run-node-audit.mjs` renders the shared `RENDERS` fixture set and scans the
resulting documents without a browser, database, network request, or browser download. It
checks for:

- a non-empty `lang` on `<html>`;
- `alt` on images and image areas;
- skipped heading levels;
- duplicate non-empty `id` values; and
- accessible names for buttons and form controls.

Fragments are framed with the real Portal layout before they are checked. The fixture
scanner can be exercised without loading the Portal runtime:

```sh
node test/a11y/run-node-audit.mjs \
  --fixture test/a11y/fixtures/a11y-node-broken.html  # exits non-zero
node test/a11y/run-node-audit.mjs \
  --fixture test/a11y/fixtures/a11y-node-clean.html   # exits zero
```

`test/a11y/node-audit.test.mjs` keeps the broken-fixture assertion in the gate, so a scanner
that cannot fail is not accepted as a pass.

## Layer 2 — `a11y:axe`

`test/a11y/axe.test.mjs` serves the shared pages over loopback HTTP, including the Account,
Passkeys, and Sessions pages with the account sub-navigation, and runs the pinned
`axe-core` bundle in headless Chrome against the WCAG A/AA tag set. Serious and critical
violations fail the layer. Lower-impact findings remain visible in the test output and may
only be recorded as a page- and target-specific entry in
`test/a11y/axe-baseline.json`; the allowlist never applies to serious or critical findings.

The browser test contains `/control/button-name`, a deliberately unnamed button. It must be
reported as a blocking `button-name` violation, proving that the browser layer can fail.
`test/a11y/axe-gate.test.mjs` also tests the severity threshold and the baseline matcher
without launching a browser.

## CI

The CI job uses `actions/setup-node` with npm caching keyed by both lockfiles. It installs the
locked Portal dependencies with lifecycle scripts and browser downloads disabled, then runs
`npm run a11y:node` before the explicit pinned-browser installation and `npm run a11y:axe`
after it. The offline command never invokes `npx`, fetches a package, or launches a browser.
