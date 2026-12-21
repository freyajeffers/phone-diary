# Parent portal

Self-hosted parent dashboard. It is a **second client of the same API** the
Android app uses: every read goes through RLS with the caller's own JWT, and
every mutation is an RPC. The portal holds no service-role key and no table
write privileges.

Spec: `docs/04-parent-portal.md` §13.10. Stack: **Hono + `@hono/node-server`**,
which that section explicitly allows alongside Next standalone. Hono was chosen
because it needs no build step and no client framework: pages are server-rendered,
with only same-origin authentication glue and the vendored Supabase browser SDK
needed for OAuth/WebAuthn. No third-party scripts are loaded.

## Running it

```bash
# local stack must be up: npx supabase start
cd portal
npm ci           # .npmrc sets ignore-scripts=true: no dependency lifecycle script runs
./run.sh         # http://127.0.0.1:8091 (the deployed service owns :8090)
```

`npm ci` rather than `npm install`: the lockfile is what CI installs, and the
Playwright version in it decides which Chromium build the visual goldens are
compared against. `portal/.npmrc` sets `ignore-scripts=true`, so no dependency's
install hook runs here either; the two things one would fetch are installed
explicitly where they are used:

```bash
npx --no-install playwright install --with-deps chromium   # the pinned browser
```

and nothing for Puppeteer, because `test/a11y/browser.mjs` drives an
already-installed Chrome. `tools/check-portal-deps.py` fails if the Playwright
version in `package.json` stops being exact, if the lockfile disagrees with it,
or if `ignore-scripts` disappears; `tools/test_check_portal_deps.py` proves each
of those rules can fire.

`run.sh` replaces a previous portal that still holds the port, and refuses to
touch anything else on it. That exists because a stale instance keeps serving old
code while answering `/health` with 200 — twice that looked like "the change did
not work" when the change was fine and the process was old.

`/health` reports `version`, `commit`, `started_at`, and `uptime_seconds`
alongside the upstream status, so "which build is live?" is answerable without
guessing. It is a readiness probe, not a public diagnostic dump: the upstream
status and target hostname are the only dependency metadata exposed.

## What is implemented

| Route | State |
|---|---|
| `/sign-in`, `/sign-out` | done — magic link, Google, and passkey sign-in; password sign-in is development-only; CSRF protection and server-side logout |
| `/f/:familyId` | done — device cards, policy state, last check-in, today's usage |
| `/f/:familyId/devices/:deviceId` | done — usage table, recent commands, pause/resume/bonus form |
| `/f/:familyId/devices/:deviceId/policy` | done — JSON editor, publish through `sign-policy` then `rpc_publish_policy_v1` |
| `/f/:familyId/requests` | done — pending commands |
| `/f/:familyId/reports` | done — 7-day foreground time per device |

Publishing is the interesting path: the portal never signs anything itself. It
asks `sign-policy` for a signature over the canonical bytes Postgres computed,
then passes that signature to the publish RPC. A concurrent edit is caught by
`expected_revision` and surfaced as "someone else published while you were
editing" rather than silently overwriting.

## Current gaps against §13.10 / §13.11

These are the remaining release-alignment items; the list intentionally does not
repeat features that are already implemented.

- **Step-up authentication** is not yet enforced on the most sensitive diary,
  audit, and data-management actions.
- **MFA management** and a dedicated `/mfa` route are not implemented.
- **Asset manifesting** is not complete: CSS still uses a stable unhashed URL.
- **Production operational hardening** remains separate from the portal code:
  the `/health` upstream timeout and minimal public metadata policy are tracked in
  the remediation plan, as are version-controlled production service units.

## Verifying it

`portal/test/e2e.sh` drives the real HTTP surface against the local stack and
asserts against the database, not just the HTML:

```bash
./portal/test/e2e.sh
```

It covers sign-in (including a wrong password), the overview totals, the device
page, issuing a pause command (checked as a queued row), publishing a policy
(checked as revision 2 with a real Ed25519 signature and body hash), malformed
JSON, a policy missing its emergency-calling exception, reports, and sign-out
invalidating access.

## Layout

```
portal/
├── src/
│   ├── index.js      # Hono app, routes, security headers, CSRF
│   ├── session.js    # cookie ⇄ Supabase session, refresh, sign-in
│   ├── env.js        # configuration with local defaults
│   ├── views.js      # server-rendered HTML + CSS constant
│   └── lib/
│       ├── queries.js  # family-scoped reads (RLS does the authorizing)
│       └── format.js   # relative time, durations, escaping
└── test/e2e.sh
```

Plain ESM with JSDoc types rather than TypeScript: the host's Node is not built
with TypeScript support, and this mirrors the Edge Functions, which run the same
way.
