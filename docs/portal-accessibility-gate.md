# Portal accessibility gate

The Portal accessibility gate has four layers. From the repository root, run the complete
web gate with one command:

```sh
./tools/check-a11y.sh
```

It exits non-zero when any layer reports a violation. The script runs the offline, host
browser, Pa11y, snapshot-route, and zero-JavaScript contracts, then builds the isolated
Docker Compose `a11y` profile. The profile is opt-in and is removed automatically when the
script exits.

The underlying Layer 4 invocation is:

```sh
docker compose \
  --project-name phone-diary-a11y \
  --file compose.a11y.yml \
  --profile a11y \
  up --build --abort-on-container-exit --exit-code-from a11y
```

Use the explicit Compose command when debugging the container boundary. Clean it up with:

```sh
docker compose \
  --project-name phone-diary-a11y \
  --file compose.a11y.yml \
  --profile a11y \
  down --volumes --remove-orphans
```

## Layer 1 — `a11y:node`

`portal/test/a11y/run-node-audit.mjs` renders the shared `RENDERS` fixture set and scans the
resulting documents without a browser, database, network request, or browser download. It
checks for:

- a non-empty `lang` on `<html>`;
- `alt` on images and image areas;
- skipped heading levels;
- duplicate non-empty `id` values; and
- accessible names for buttons and form controls.

Fragments are framed with the real Portal layout before they are checked. From `portal/`:

```sh
npm run a11y:node
node --test test/a11y/node-audit.test.mjs
node --test test/a11y-csp-audit.test.mjs
```

The broken-fixture assertions stay in the gate, so a scanner that cannot fail is not
accepted as a pass.

## Layer 2 — `a11y:axe`

`portal/test/a11y/axe.test.mjs` serves the shared pages over loopback HTTP, including the
Account, Passkeys, and Sessions pages with the account sub-navigation, and runs the pinned
`axe-core` bundle in headless Chrome against the WCAG A/AA tag set. Serious and critical
violations fail the layer. Lower-impact findings remain visible in the test output and may
only be recorded as a page- and target-specific entry in `portal/test/a11y/axe-baseline.json`;
the allowlist never applies to serious or critical findings.

The browser test contains `/control/button-name`, a deliberately unnamed button. It must be
reported as a blocking `button-name` violation, proving that the browser layer can fail.
`test/a11y/axe-gate.test.mjs` also tests the severity threshold and baseline matcher without
launching a browser.

## Layer 3 — config-driven Pa11y

`portal/test/a11y/pa11y.config.json` is the single Pa11y policy used by the local runner,
`node:test`, and Compose:

- standard: `WCAG2AA`;
- runner: `axe`;
- warnings are printed but do not fail the layer; and
- every Pa11y `error` fails the layer.

The `ignore` array is intentionally empty. Do not add a selector there without fixing the
page first and documenting the reviewed exception in this file. The negative control at
`/control/image-alt` must produce an `image-alt` error on every run.

From `portal/`:

```sh
npm run a11y:pa11y
```

`A11Y_BASE_URL` may point the runner at the Compose service; without it, the runner starts
its own loopback fixture server.

## Layer 4 — isolated Compose profile

`compose.a11y.yml` is not the normal development stack. All three services are gated by the
`a11y` profile, and no port is published to the host:

1. `portal` boots the real Portal process (`node src/index.js`) with a host-override for the
   private Compose network. Its `/sign-in` healthcheck proves the app, templates, static
   assets, and host guard started successfully; it uses an intentionally unreachable
   Supabase URL because this gate does not exercise database-backed mutations.
2. `a11y-fixtures` builds from the locked `portal/package-lock.json`, serves the real Portal
   renderers and stylesheet, and exposes `/health` for the fixture healthcheck. This keeps
   the deterministic 71-render matrix independent of authentication state.
3. `a11y` waits for both services to become healthy, starts the pinned Debian Chromium, runs
   axe and Pa11y against all shared renders plus the real app's `/sign-in`, and uses the
   private Compose network for every request.
4. `--exit-code-from a11y` makes a browser violation fail the documented command.

This makes the container boundary reproducible from a clean checkout without requiring a
local Node installation or a shared Supabase instance. The Dockerfile installs the pinned
Portal dependency graph, the app's required pure source assets, and the image's `chromium`;
it never changes the normal dev stack.

## CI

The host Portal job runs Layers 1–3 and the route-level contracts. The separate
`portal-a11y-compose` job invokes the `a11y` profile from a clean checkout, waits for the
Portal app and fixture healthchecks, and propagates the axe/Pa11y runner status. The regular
Android `ComposeSemanticsContractTest` remains a separate Android source contract; it is not the
web Docker Compose layer described here.
