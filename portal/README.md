# Parent portal

Self-hosted parent dashboard. It is a **second client of the same API** the
Android app uses: every read goes through RLS with the caller's own JWT, and
every mutation is an RPC. The portal holds no service-role key and no table
write privileges.

Spec: `docs/04-parent-portal.md` §13.10. Stack: **Hono + `@hono/node-server`**,
which that section explicitly allows alongside Next standalone. Hono was chosen
because it needs no build step and no client framework, so the whole portal is
readable ESM and the 60 KB client-JS budget is met by shipping no client JS at
all.

## Running it

```bash
# local stack must be up: npx supabase start
cd portal
npm install
./run.sh         # http://127.0.0.1:8090
```

`run.sh` replaces a previous portal that still holds the port, and refuses to
touch anything else on it. That exists because a stale instance keeps serving old
code while answering `/health` with 200 — twice that looked like "the change did
not work" when the change was fine and the process was old.

`/health` reports `version`, `commit`, `started_at`, and `uptime_seconds`
alongside the upstream status, so "which build is live?" is answerable without
guessing.

`/health` reports readiness and the upstream Supabase status.

## What is implemented

| Route | State |
|---|---|
| `/sign-in`, `/sign-out` | done — password sign-in, CSRF double-submit, server-side logout call |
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

## Deliberate gaps against §13.10 / §13.11

These are not oversights; they are the next slice, listed so nobody assumes the
portal is further along than it is.

- **No server-side session record.** Tokens live in an `HttpOnly` cookie and rely
  on GoTrue refresh-token rotation. The spec also wants a session list,
  reuse detection, idle timeout, and "sign out everywhere". A `portal_sessions`
  table plus a session id in the cookie is the missing piece.
- **No step-up authentication** on sensitive routes (`diary`, `audit`, `data`).
- **Routes not built:** `/onboarding`, `/invite/[token]`, `/people`,
  `/settings/data`, `/audit`, `/account/security`, and the device `diary` view.
- **No MFA/`/mfa` route.**
- **No asset manifest.** CSS is served from a constant with a one-year cache
  header but no content hash; the spec wants hashed names.
- **Family membership is assumed, not asserted.** RLS enforces it; the UI does
  not separately gate owner-only actions before they fail server-side.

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
