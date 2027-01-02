# Parent portal

> Part of the Phone Diary specification. Index: [README](../README.md) · §12.7, §13.10, §13.11

### 12.7 Parent web dashboard specification

> This subsection lists the dashboard at plan level. Screen-by-screen behavior, routing, component inventory, state model, accessibility, auth/step-up flows, and portal testing are specified in **§13.10–§13.11 and §13.18**.

#### Screens

1. **Sign in / recovery:** authentication, device/session list, recovery warnings.
2. **Family overview:** devices, policy states, stale/offline banners, current pause/focus state.
3. **Device detail:** usage summary, health, permission dashboard, consent categories, recent audit events.
4. **Policy editor:** apps/categories, budgets, schedules, exceptions, domain rules, conflict preview.
5. **Requests:** bonus time, media/request queue, expiry, reason, approval/deny with audit explanation.
6. **Reports:** daily/weekly usage, completeness, trends, policy changes, no false precision.
7. **Data controls:** retention, export, delete, and consent documentation. Consent is
   enable-only; the portal does not offer a withdrawal control.
8. **Family administration:** adults, roles, invites, ownership transfer, recovery.

#### Dashboard invariants

- Every chart has a time window, timezone, source, completeness, and last sync time.
- Aggregated data never displays `0` when the source is unavailable; it displays unavailable/stale.
- A policy edit shows the resulting schedule and effective time before publish.
- Destructive actions require re-authentication and explicit confirmation.
- Raw sensitive content is hidden by default and access is auditable.
- A revoked or stale device is visually distinct from a device with no usage.
- The dashboard never claims a device is online merely because it was online at enrollment.

### 13.10 Parent portal specification

#### Stack

**The portal is a self-hosted server-rendered app.** Next.js in standalone mode, or Hono with server-rendered JSX, runs as a `systemd` service behind the existing reverse proxy and Cloudflare tunnel, with its own session cookie. Supabase provides identity and data; it does not serve HTML.

Rationale: free-tier Edge Functions cannot serve HTML without a paid custom domain and are explicitly not intended for frontend hosting; a page that renders slowly would also collide with the 2 s CPU budget. A host process has no such ceiling, and it can run the portal while every data operation stays in Edge Functions and RLS.

| Layer | Choice | Constraint |
|---|---|---|
| Runtime | Node 22 LTS (Next standalone) or Bun (Hono) | pinned version, one image |
| Rendering | SSR, streaming where useful | no client-side data fetching for primary content |
| Interactivity | progressive enhancement | JS ≤ 60 KB gzipped per page |
| Charts | server-rendered SVG plus a data table | no chart library shipped to the client |
| Styling | prebuilt CSS with design tokens | no runtime CSS-in-JS |
| Data access | Postgres through the session pooler with the caller's JWT | RLS applies |
| Sessions | `HttpOnly` cookie backed by a server session record | no tokens in JavaScript |
| Assets | host-served with immutable hashes | cached at the edge |

Hard requirements:

1. Runs behind TLS with HSTS and never listens on a public interface directly.
2. Every page renders with the caller's JWT; the portal never uses `service_role`.
3. Session cookie is `HttpOnly`, `Secure`, `SameSite=Lax`, rotated on privilege change.
4. Pagination, filtering, and date ranges are query-string driven GETs; mutations are POST with redirect-after-post.
5. Navigation, policy editing, and deletion work with JavaScript disabled.
6. No third-party scripts. CSP is `default-src 'self'`.
7. Mutations call the same RPCs the API uses; the portal never writes a tenant table directly.

#### Portal structure

```text
portal/
├── index.ts                # Hono app, middleware order, route table
├── middleware/
│   ├── session.ts          # cookie parse, JWT verify, refresh, redirect
│   ├── csrf.ts             # token issue and verify
│   ├── security.ts         # CSP, HSTS, referrer policy, frame-ancestors
│   └── errors.ts           # HTML error pages with request id
├── routes/
│   ├── auth.ts
│   ├── overview.ts
│   ├── device.ts
│   ├── policy.ts
│   ├── requests.ts
│   ├── reports.ts
│   ├── people.ts
│   ├── data.ts
│   └── audit.ts
├── views/
│   ├── layout.ts
│   ├── components/
│   └── pages/
├── assets/
│   ├── portal.css
│   └── portal.js           # ≤60 KB gzipped, enhancement only
└── lib/
    ├── db.ts               # pooled client per request
    ├── queries.ts          # family-scoped queries, RLS-dependent
    └── format.ts           # Intl date and number formatting
```

#### Rendering and caching rules

- Documents render per request; response is `Cache-Control: no-store`.
- Static assets carry content hashes and long cache lifetimes; the asset manifest deploys atomically with the function.
- A page needing more than three queries is a design defect — precompute in Postgres or a materialized view.
- Long lists paginate server-side with a cursor in the query string.
- A partial failure renders a per-section error state, not a 500 for the whole route.
- Redirects after POST prevent duplicate submissions on refresh.

#### Failure modes specific to a self-hosted portal

| Failure | Symptom | Mitigation |
|---|---|---|
| Reverse proxy misconfigured | 502 or cookie not set | config test in CI, health endpoint, explicit `Domain`/`Path` |
| Process restart | brief 502s | systemd restart policy plus a readiness gate |
| Event-loop blocking | slow pages under load | bounded queries, no sync crypto, no large JSON serialization |
| Upstream timeout | request hangs | proxy timeouts shorter than the app's own query budgets |
| Cookie misconfigured | login loop | `Secure` cookie, explicit domain, verified on the public hostname |
| Asset 404 after deploy | unstyled page | hashed manifest deployed with the function |

#### Client-side JavaScript budget

The enhancement bundle is capped, and the cap is tested in CI:

| Concern | Budget |
|---|---|
| Total JS per page | ≤ 60 KB gzipped |
| Blocking scripts | 0 (`type="module"`, `defer`) |
| Third-party requests | 0 |
| Layout shift from enhancement | 0 (no JS-dependent layout) |
| Charts | server SVG; no chart library shipped |

If a feature cannot fit the budget, it is server-rendered or dropped — not added as a framework.

#### Route map

| Route | Purpose | Auth | Step-up |
|---|---|---|---|
| `/sign-in` | OIDC sign-in | none | no |
| `/mfa` | second factor | partial session | no |
| `/invite/[token]` | accept invite | authenticated matching email | owner invite: yes |
| `/onboarding` | create family, name device | user | no |
| `/f/[familyId]` | overview | member | no |
| `/f/[familyId]/devices/[deviceId]` | device detail | member | no |
| `/f/[familyId]/devices/[deviceId]/policy` | policy editor | owner/parent | no |
| `/f/[familyId]/devices/[deviceId]/updates` | parent-pinned update approval | owner/parent | 2-of-2 co-sign when latched |
| `/f/[familyId]/devices/[deviceId]/diary` | events and snapshots | member, category-gated | sensitive read: yes |
| `/f/[familyId]/requests` | bonus/media requests | owner/parent | approval of media: yes |
| `/f/[familyId]/reports` | usage reports | member | no |
| `/f/[familyId]/people` | members and invites | owner/parent | invite: no, remove: yes |
| `/f/[familyId]/settings/data` | retention, export, deletion | owner | yes |
| `/f/[familyId]/audit` | audit log | member (scoped) | sensitive: yes |
| `/f/[familyId]/delete` | delete the family and issue a receipt | owner | sensitive: yes |
| `/deletion-receipt/[code]` | signed deletion receipt | none (64-hex code) | no |
| `/account/security` | sessions, MFA, recovery | user | no |

Unauthorized family ids return a generic not-found page, not a permission error that confirms existence.

#### Screen specifications

**Overview.** Device cards showing nickname, model, policy state (`active`, `stale`, `revoked`, `never synced`), last check-in relative time with absolute time on hover/focus, today's usage with completeness label, active pause/focus state, and pending requests. Empty state explains enrollment. A stale device shows a distinct banner with the age of the last sync and a "why this matters" link rather than a red alarm.

**Device detail.** Tabs: Overview, Usage, Policy, Permissions, Diary, Audit. The Permissions tab mirrors the device's consent records: category, state, disclosure version, granted timestamp, and native state. Consent is enable-only; a lost Android grant appears as a capability gap rather than a parent-side withdrawal. It must not offer a control that implies the parent can grant a native permission remotely.

**Policy editor.** Sections: Apps and categories, Daily budgets, Schedules, Focus and bedtime, Exceptions, Domains (feature-flagged). Behaviors:

- load current published revision and any draft;
- mark dirty state and guard navigation;
- validate on blur and on submit, with field-level errors from the API `issues` array;
- show a conflict panel that names both rules and the resolution;
- show an effect preview for the next seven days: which apps are blocked when, remaining budget per day;
- publish requires `If-Match` with the current revision; a `412` offers reload-and-merge rather than silently overwriting;
- after publish, show revision number, publisher, and the device ack state separately — publication is not application.

**Update approval.** The `/updates` page shows what the repository advertises for Phone Diary (version, version code, APK SHA-256, signer, build-evidence link) beside the pin the signed policy currently carries. *Approve & Pin Update* writes `device_owner.auto_update.release_gate` for that exact archive with an expiry of the chosen 7/14/30 days and publishes through the normal policy signature; a split-custody household gets the same second-parent co-sign page as any other publish. The page states plainly that the repository index is not verified here — the phone verifies `entry.jar` and the archive against the pin before installing.

**Requests.** Bonus-time and data requests as cards with requester, reason, expiry, and current state. Approve/deny writes an audit entry with a reason code. Media approvals require step-up and display exactly what will be captured and for how long. An expired request is visually distinct and cannot be approved.

**Reports.** Date range presets (today, 7 days, 30 days, custom ≤ 92 days), device filter, per-day stacked bars by category, top-apps table, completeness badges, and a "data source" footnote. Charts need a table equivalent and must not be the only representation of the data.

The page has four parts, in the order a parent asks the questions.

*What needs an answer.* The alert queue comes first: one row per fact, said as a comparison
rather than a score — "2h 30m on 2026-12-05, against 12m a day over the 2 days before it" —
with the rows it was computed from listed underneath as links (a summarized day anchors at
`#summary-<device>-<date>` on this same page; a diary entry goes to that phone's diary). An
unfamiliar record type is named rather than linked, because a link to a page that does not
show the row is worse than no link. Acknowledging is a POST with the page's own token; it
records that the alert was seen and says so, and the answered row offers no second
acknowledgement. Alerts that closed in the last two weeks are a separate disclosure, so the
queue's length means what it says.

*The days.* One row per phone, one column per date, and every cell carries the duration **and**
its completeness. A day with no report shows the words and no number at all: `0m` beside "no
report" is the one combination the page exists to avoid, and an absent day is an em dash. The
top apps behind each day are a `<details>`, not a tooltip, so the evidence is reachable by
keyboard and touch. Today's cell is marked "so far today" because the hourly rollup has not
closed it.

*What the phone was doing.* One sentence per phone from its latest context snapshot — battery,
power, network, Do Not Disturb — with the gaps named: "battery not available", "network not
permitted". A phone that reported no snapshot in seven days says exactly that.

*What closed.* The alerts that resolved themselves while the parent was away, collapsed and
counted.

**People.** Members with role, status, last active, and actions permitted by the matrix. Invites show pending/expired with resend and revoke. Removing a member requires confirmation that names the consequence.

**Data settings.** Retention controls limited to what the plan permits, export with scope checkboxes and format choice, deletion with typed confirmation and a receipt link. Deletion explains device-offline behavior and backup lag; it must not claim immediate erasure everywhere.

**Audit.** Filterable by action and actor, showing timestamp, actor label, action, target, and request id. Sensitive reads appear here. Entries never include content payloads.

#### Component inventory

`AppShell`, `FamilySwitcher`, `DeviceCard`, `PolicyStateBadge`, `StaleBanner`, `CompletenessBadge`, `UsageBarChart`, `UsageTable`, `BudgetEditor`, `ScheduleEditor`, `TimeWindowPicker`, `ConflictPanel`, `EffectPreview`, `PublishDialog`, `PermissionRow`, `ConsentBadge`, `RequestCard`, `ExpiryCountdown`, `AuditTable`, `EmptyState`, `ErrorState`, `ConfirmDestructive`, `StepUpDialog`, `ExportProgress`, `DeletionReceipt`.

Each interactive component needs: accessible name, role, keyboard operation, focus-visible style, disabled explanation, and a loading state.

#### State model per screen

Every data screen renders one of: `loading`, `ready`, `empty`, `partial`, `stale`, `error`, `forbidden`. A partial response (some devices unreachable) must render per-device state rather than failing the page. Errors show the request id and a retry action, never a raw exception.

#### Accessibility and responsiveness

- WCAG 2.2 AA: contrast, focus order, target size, no keyboard traps, visible focus.
- Full keyboard operability for the policy editor, including time pickers and conflict navigation.
- Charts: `role="img"` with a text summary plus a linked data table.
- Respect `prefers-reduced-motion`; no animation required to understand state.
- Breakpoints: 360 px single column, 768 px two column, 1280 px with persistent navigation.
- Text zoom to 200% without clipped controls; no fixed-height rows containing text.
- Localized dates, times, and numbers via `Intl` with the family timezone, never the browser's implicit zone for policy times.

#### Which instance is which

Two portals can run at once on this host, and they differ in what they write:

| Port | What | Backend | Notes |
|---|---|---|---|
| 8090 | development instance (`./run.sh`, or the tunnel target) | local stack, `127.0.0.1:54321` | what the E2E scripts use by default |
| 8091 | `phone-diary-portal.service` (user unit) |hosted project, `/home/freya/.config/phone-diary/hosted.env` | persists across logout |

`portal/test/e2e.sh` and `first-run.sh` create accounts, families, and policies, so they
ask `/health` for the backend `target` and refuse to run against anything that is not a
local stack unless `PD_ALLOW_REMOTE=1` is set. That guard exists because a red run once
turned out to be one environment rather than one bug.

#### Two portals, two targets (§12.7)

| Port | What | Target |
|---|---|---|
| 8090 | `phone-diary-portal.service` (user unit, `EnvironmentFile=~/.config/phone-diary/hosted.env`) | the **hosted** project |
| 8091 | a dev portal started by hand for tests: `(cd portal && PORT=8091 ./run.sh &)` | the local stack |

`tools/check-ux.sh` defaults to 8091 and fails closed if `/health` reports a target other
than loopback, because its gates create accounts, families, and devices. Never point a
gate at 8090. Kill the dev portal when finished; two portals holding different targets is
how a "passing" gate ends up testing the wrong database.

#### Deploying a change: a restart, and `/health` is the proof

The unit runs `node src/index.js` from the working tree, so there is no build step and no
artifact to publish — **the deploy is `systemctl --user restart
phone-diary-portal.service`**. Nothing pushes to this host, so a merged commit changes
nothing that a parent can reach until that restart happens.

That failure is silent: the unit answers `/health` with 200 either way, `/sign-in`
renders, and the only evidence is `/health.commit` lagging `git rev-parse HEAD`. On
2026-11-23 the deployed portal was twenty commits behind — every fix shipped that day was
absent from the public site, and every local gate still passed, because the gates talk to
8091 and the deployment is 8090. Check the two together before saying a change is live:

```bash
git rev-parse --short=12 HEAD
curl -s http://127.0.0.1:8090/health | python3 -c 'import sys,json;print(json.load(sys.stdin)["commit"])'
```

`portal/package.json` carries the version `/health` reports; keep it equal to the Android
`versionName` so the two halves of a release cannot drift apart.

#### Email sign-in is a switch, because it needs a mailer

Supabase's built-in mailer is not a deliverability story: on this project
`POST /auth/v1/otp` answers `429 over_email_send_rate_limit`, and a parent who is told
"check your email" waits for a message that was never sent.

`PORTAL_EMAIL_SIGNIN` takes three values, defaulting to `auto`:

| value | sign-in page | `POST /auth/magic-link` |
|---|---|---|
| `auto` (default) | offered until the mailer refuses once, then hidden for six hours with the explanation | attempts the send; a `429` is recorded and hidden from then on |
| `on` | always offered | sends, or explains a provider failure |
| `off` | never offered; "Email sign-in is not available on this portal yet", with Google named | `503` and the same sentence |

`auto` exists because Supabase exposes no way to ask whether SMTP is configured: a real
attempt is the only honest probe. The verdict lives in memory (`portal/src/lib/mailHealth.js`),
so a restart errs towards offering the form again rather than hiding it behind a stale
guess. Set `off` only to forbid email sign-in outright; the deployed portal runs `auto`.

The runtime path also maps a provider rate limit to a sentence that names both causes — the
mail service not being set up, or its hourly limit — rather than asking the parent to wait,
which never helps when there is no mailer.

#### Email sign-in needs a mailer, not an identity link

A parent who first signed in with Google can still use a magic link, and nothing has to be
set up first. GoTrue signs in **by address**, not by identity row, so a provider-created
account accepts a link sent to that address and lands on the same user.

Verified on the local stack rather than assumed: a user whose only identity was `google`
verified a magic-link token and signed in as the *same* user id, with the identity list
unchanged. That is also why `updateUser({ email })` is a no-op for such an account — an
add-email form was built once, did nothing, and was removed. `/account` states the fact
instead: "Email link — available", with the address named.

The remaining requirement for email sign-in is SMTP. Do not reintroduce an identity-linking
step for this case; the capability is already there.

#### The sign-in page only says what the portal wrote

`?notice=` and `?error=` are URL text, and `/sign-in` is the page a parent trusts without
thinking. Both are resolved through static maps in `portal/src/lib/sign-in-flash.js` — an
unknown key renders nothing at all. A link someone else writes therefore cannot put a
sentence of their choosing on the real sign-in page, which is what a reflected
"your session ended, sign in again here" would be.

The provider's own error text never reaches the page either. `/auth/callback` maps GoTrue's
`error_description` through `callbackErrorKey()` in `portal/src/lib/magic-link.js` onto one
of those keys (`link-expired`, `link-used`, `link-invalid`, `cancelled`, `state-mismatch`,
`rate-limited`, `sign-in-failed`) and logs the original for the operator. The same rule
covers an unclassifiable mailer failure: the page gets a sentence naming *Continue with
Google*, and the provider's words stay in the log.

Notices survive sign-out: `POST /sign-out` redirects to `?notice=signed-out`,
`POST /account/sessions/end-all` to `?notice=signed-out-everywhere`, and a session the
server ended leaves its reason in the two-minute `pd_signed_out` cookie. All three read
from the same maps — a new key has to be added there, in one place.

#### Sign-in remembers the page that asked

A bookmark to a device page used to sign a parent in and drop them on `/`. Every signed-out
redirect now goes through `signInRedirect()`, which parks the relative path in a
`pd_return_to` cookie (`HttpOnly`, `SameSite=Lax`, ten minutes) before sending the browser
to `/sign-in`; the callback, the development password route, and the browser-driven
passkey flow (through `next` in the `/auth/session` JSON) all consume it.

Only `safeReturnPath()` in `portal/src/session.js` decides what may be stored: a path that
starts with exactly one `/`, no backslashes, no control characters, at most 512 characters,
checked both as received and percent-decoded — so `//evil.com`, `https://evil.com`,
`/\evil.com` and `/%2F%2Fevil.com` are all refused and sign-in falls back to `/`. Auth
machinery (`/sign-in`, `/sign-out`, `/auth/*`, `/assets/*`, `/health*`) is refused as a
destination, because returning there would either loop or discard the sign-in.

#### First run: create a family, or join one

A signed-in account with no family lands on `/start`, which offers the two paths side by
side:

- **Start a new family** — a name, then a family with the caller as `owner`
  (`rpc_create_family_v1`). Idempotent per caller: a second submit returns the family it
  already made, so a double tap cannot create two households.
- **Join a family that already exists** — an invite the other parent sent
  (`rpc_accept_invite_v1`). The invite is a link; clicking it parks the token in a
  `pd_invite` cookie so it survives the sign-in wall and arrives prefilled on `/start`.
- An account that **already belongs to a family** never sees `/start` again, so an invite
  link used to redirect to its own overview and do nothing visible. `/join/:token` now
  answers with a confirmation page (`joinPage`) for that account — the token is carried
  in a hidden field and the button is a POST, because adding an account to another family
  is a change no prefetcher or embedded link should be able to make.

Neither path existed in the UI before, which is why a parent could not start: the
backend RPCs had no callers. Once a family exists, the overview offers the two things
that were also missing — **a pairing code** for the child's phone
(`rpc_create_pairing_code_v1`, 8 characters, single use, 15 minutes) and an **invite
link** for the other parent (`rpc_create_invite_v1`). Both are Post-Redirect-Get: the
POST issues and redirects (a reload must not issue a second code and cancel the one being
read out), and the value travels in a one-time `HttpOnly` cookie (`pd_pair_code`,
`pd_invite_created`) that the overview expires as it reads it. The invite link is
rebuilt from `publicBaseUrl()` at read time rather than stored as a URL, so a portal that
moves cannot hand out a link to where it used to be.

The code itself is shown twice, because there are two ways to get eight characters into a
phone: as letters grouped for typing (`ABCD-EFGH`, monospace, spaced), and as a QR of
`phonediary://pair?code=ABCDEFGH` the child's camera can open. `portal/src/lib/qr-svg.js`
draws the square — ISO/IEC 18004 versions 1-4 at error-correction level M, no dependency,
because the alternative is an image service that receives the one secret
on the page and a `img-src https:` exception in a CSP that otherwise has none. The 4-module
quiet zone is a white `<rect>` inside the SVG rather than margin in the stylesheet: it is
part of the code, and the dark and OLED themes would otherwise paint it black. The whole
symbol is one `<path>`, so adjacent modules cannot be separated by a hairline of blended
pixels at some zoom levels, and the SVG carries `role="img"` with a sentence while the
visible letters are `aria-hidden` in favour of an `sr-only` "Pairing code: A B C D E F G
H" — a screen reader reading `ABCD-EFGH` as a word hands over a code that cannot be typed.
A code that is not eight characters of the alphabet renders no square at all: a QR that
scans into "that code is not valid" is worse than none, because the parent cannot tell
which half of the screen lied.

#### The square for a fully managed phone

A phone that becomes the Device Owner is set up from a factory reset, where the welcome
screen is the only thing on it and a typed code is the hardest possible step. The
pairing panel therefore offers **Show a zero-touch QR code**
(`/f/:familyId/devices/provision-qr`) before the code: a page that names the phone, offers
to replace an existing one by name, and renders a QR of the Enterprise provisioning
document with the pairing secret in its admin extras bundle. The square lasts fifteen
minutes, pairs one phone, and has its own **Withdraw this square** button; asking for a
new one retires the previous one, exactly as §23.11 settled for typed codes. The same
encoder draws it, and it has to: the square carries the whole Enterprise provisioning
document — Android's own `android.app.extra.PROVISIONING_*` keys spelled out around the
five-key bundle — which is 640-720 bytes, a **version 18-22** symbol rather than the
version 3 a pairing link uses. `portal/src/lib/qr-svg.js` therefore covers versions 1-30,
and the square is drawn at up to 22rem rather than the 10rem a pairing square uses: below
about three pixels a module no camera resolves a symbol that dense. The token is rendered
in that one response and never stored by the portal; the page carries `no-store` like
every other, and the token appears in no URL, no cookie and no markup outside the square.
See §18.13 for what the token is worth and how the phone spends it.

#### A control says what it is, and a refusal says so

Four rules the parent-facing controls follow, because each was a defect first:

- **A pause is a length, chosen in one motion.** *Pause and bonus time* offers 15 minutes,
  30 minutes, 1 hour and *Until tomorrow (24 hours)* in a plain `<select>` — no JavaScript.
  The phone ends a pause at the command's own `expires_at` (`CommandApplier.applyPause`), so
  the preset becomes `p_ttl_seconds` (`pauseTtlSeconds()` in `portal/lib/portal-controls.js`,
  clamped to `rpc_issue_command_v1`'s 60–86400 s); the payload carries no `minutes`, because
  the device does not read one there. A pause shorter than the gap between check-ins can
  expire before it is picked up, which is why the panel says the phone reports back rather
  than claiming the pause is in force. *Resume* and *bonus time* are separate forms, so a
  select does not have to mean two different things depending on another field.
- **Errors are `role="alert"`; confirmations are `role="status"`.** `noticeSentence()`
  carries a tone with each sentence (`home-failed` and `home-expired` were previously the
  same green panel as `home-set`), `ackNotice()` announces an accepted revision as a status
  and a refused one as an alert, and `formErrorSentence()` is the one resolver for the
  codes a redirect can carry.
- **An expired form is a redirect to the page it was sent from.** Every mutation checks a
  double-submit token; a tab left open outlives it. `formErrorPath()` puts `?error=session`
  on the page the form lives on — the family overview, the phone's page, Requests, Limits,
  the policy page, `/start`, `/sign-in` — and the page announces it. Nothing renders a 400
  from a POST (a reload would re-post it) and nothing bounces silently to the overview,
  which is what the pairing-code and restore routes used to do.
- **A disclosure is a `<details>`, not a tooltip.** The *named by the phone* pill opens to
  say the child chose that name; a `title` attribute is reachable by a mouse and by nothing
  else. It renders after the heading, because `<details>` is flow content and a heading
  accepts phrasing content. Numeric fields carry `inputmode="numeric"`, so a phone shows a
  number pad rather than a full keyboard.

The theme links in the header change a cookie and nothing else, so they are GETs, and the
layout does not know the page path — the return address is the request's `Referer`, which
`themeBackTarget()` accepts only when its origin is this portal's (`publicBaseUrl()`) and
the path is not `/theme` itself. Without that check the switch would be an open redirect
handed to anyone who can put a link in front of a parent.

#### A child's ask is a landmark, not a row with two unlabelled buttons

An unanswered ask is the one thing on the portal that is a person waiting rather than a
number to read, and it was laid out twice: buttons reading "Give 15 min" and "No" that a
screen reader heard once per row with nothing to tell the rows apart, a duration written
"15 min" and spoken "fifteen min", and a relative phrase where a machine-readable time
belonged. `timeRequestTriage()` in `portal/src/views/time-requests.js` renders it once for both pages
that can answer one — the family overview, which leads with it, and Requests, where it
sits above the commands — so the two cannot drift apart again.

- **The overview leads with the ask.** It is the page a parent opens first, and the ask
  used to be one click away on Requests, so a waiting child was invisible to anyone who
  did not go looking. The section renders between the page's notices and its device
  summary, and only when something is waiting: no empty section, no zero-count banner.
- **The section is a landmark with a machine-readable time.** `<section class="card asks"
  aria-labelledby="asks-waiting">` names its `<h2>` ("1 ask waiting for an answer"), and
  the *When* column is a `<time datetime>` built by `isoDateTime()` — a Postgres timestamp
  printed with a space is not a `datetime`, and the browser drops the attribute rather
  than guessing at it.
- **The amount is a duration, spoken.** `accessibleDuration()` gives "15 minutes" and
  "1 hour 30 minutes" from the same arithmetic `duration()` displays, so the amount column
  and the button that grants it cannot disagree. Nothing in the views used it before this.
- **Every answer names the app and the phone.** The visible words are "Approve 15 minutes"
  and "Deny"; the accessible name is "Approve 15 minutes for YouTube on Freya phone". Five
  rows of a bare "Approve" are a list a screen-reader or speech-input user cannot navigate,
  and WCAG 2.5.3 is why the visible words are the start of the spoken name rather than
  replaced by it.
- **Answering needs no script and comes back where it was given.** Each answer is its own
  POST form carrying `csrf`, the page it was answered on, and the minutes asked for.
  `timeRequestReturnTarget()` accepts the family overview (`/f/<family>`, matched exactly —
  not `/f/<family>/reports`) because the overview shows the ask and repeats the
  confirmation; every other path still lands on Requests, which can always explain.

#### The header says a child is waiting

The count of waiting asks now rides on the *Requests* link in the family navigation, so
every family page says whether a child is waiting on an answer — not just the two pages
that list the asks. `pendingAsksCount()` is one family-wide query (`head: true` on
`time_requests`, filtered by `family_id` and `state = 'pending'`), asked once by the
`/f/*` guard and handed to `familyLayout()`; the badge is part of the frame, so no route
can forget it and none can disagree with the page beside it. A page with no family has no
Requests link and therefore no badge, and a failed count renders the page without one — a
decoration must not turn a working page into an error.

- **The digits are decoration; the sentence is the label.** The pill is `aria-hidden` and
  an sr-only `(2 pending)` follows it, so the link is announced once — "Requests (2
  pending)" — rather than "Requests 2 (2 pending)". The visible word still begins the
  spoken name, which is what WCAG 2.5.3 asks of speech input.
- **Nothing at zero, and nothing for a value that is not a count.** A pill reading 0 would
  sit in the header of every quiet day; a fraction, a negative, or a string with markup in
  it is a bug upstream and is left out rather than rounded into a plausible figure.
- **The count cannot wrap away from its link.** `header.bar nav a { white-space: nowrap }`
  keeps "Requests" and its pill on one line; the nav scrolls sideways at narrow widths
  (the mobile drawer is W02-27).
- **The header marks the page it is on.** The three family links carried
  `aria-current="page"`; the single *Account* link now carries it on `/account`,
  `/account/passkeys` and `/account/sessions`, so the one header link a signed-in parent
  uses most is no longer silent about where they are.

#### "Is the child home?"

Answered on the family card, per phone, once a parent has declared home:

- **At home** · last seen 4 minutes ago
- **300 m from home** · last seen 2 minutes ago
- *No location reported yet* — when the phone has never sent a fix

Home is declared on the same page: the panel offers the last place the phone reported,
states its age and accuracy, and asks how close should count (100 m, 150 m, 300 m, 1 km).
Nothing is inferred from movement, and "Forget where home is" removes it — see §21.1c for
the decision behind that.

### 13.11 Portal authentication and session security

- OIDC authorization code with PKCE; no implicit flow.
- Session stored in an `HttpOnly`, `Secure`, `SameSite=Lax` cookie issued by the portal function; no token in `localStorage` and no session state in client JavaScript.
- CSRF protection for mutations via double-submit token or strict `SameSite` plus origin checks. **Implemented:** one guard for every `POST`/`PUT`/`PATCH`/`DELETE` (`csrfGuard` in `portal/src/routes/middleware.js`, decision in `portal/src/lib/csrf.js`), not one copy per route. The token is a signed double-submit value (`pd1.<issued-at>.<nonce>.<HMAC-SHA256>`, key from `PORTAL_CSRF_SECRET`, 12-hour life) compared with `timingSafeEqual`; empty never matches, which closes the `"" === ""` bypass the inline copies had. `Origin` and `Sec-Fetch-Site` are checked as well — `same-site` is refused as well as `cross-site`, because a sibling subdomain is a different origin — and a refusal answers a form with a `303` back to the page it was drawn on (`?error=session`, "nothing was changed") while a foreign `Origin` gets a `403`, because "your tab expired" would be false. `__Host-pd_csrf` is `HttpOnly` and `SameSite=Strict` (the token is rendered into every form); the session cookie is `SameSite=Lax` so an emailed link or an OAuth redirect still arrives signed in. A magic link never signs anyone in on the `GET` that opens it: the link renders a page with one button, and the button's `POST` spends the token.
- MFA required for owners and parents before any sensitive action; step-up issues a short-lived claim recorded in the audit log.
- Refresh-token rotation with reuse detection: a replayed refresh token revokes the session family and alerts the account owner.
- Idle timeout (configurable, default 30 minutes) and absolute session lifetime (default 12 hours) for the portal. **Implemented:** each cookie names a row in
  `portal_sessions`; every request touches it, and half an hour without a request ends the
  session even though the tokens are still valid.
- Sign-out revokes server-side, not just the cookie. **Implemented:** the row is revoked
  first, so a copy of the cookie taken before sign-out is inert on its next request. It is
  a CSRF-protected `POST`, because a GET can be fired by a prefetcher, a link scanner, or
  any page able to embed an image; a `GET /sign-out` renders a confirmation page and ends
  nothing.
- **Where you are signed in** (`/account/sessions`) lists the live sessions, marks the row
  that is the browser making the request with a `Current session` badge, and renders each
  session's start, last use and idle deadline as a `<time datetime title>` (relative in the
  text, ISO in the attribute — `isoDateTime()` normalises whatever shape PostgREST
  printed — and the exact moment in the `title`, in UTC, because the server does not know
  the reader's zone and a relative time cannot be compared with anything). Every other row
  carries its own CSRF-protected `POST /account/sessions/:id/end`, so signing out a laptop
  left at work no longer costs the parent the browser they are using; the row that *is* this
  browser links to the sign-out form instead, because a POST there would revoke the row
  and leave the cookie behind. **Sign out other sessions** (`POST
  /account/sessions/end-others` → `rpc_portal_session_end_others_v1`) is the one-press
  version of that ordinary case — it ends every live row except the caller's own session,
  which it takes as an argument, so the safe bulk action can never sign a parent out of
  the browser they are reading the list in — and it is drawn only when another browser is
  actually signed in. **Sign out everywhere** is still there for "I do not recognise any
  of this": it revokes all of them before dropping this browser's cookie.
- Invite acceptance requires the authenticated email to match the invite email exactly.
- Recovery uses verified email plus MFA reset policy; recovery events are audited and shown in the session list.
- CSP with no `unsafe-inline` in production, `frame-ancestors 'none'`, HSTS, and `Referrer-Policy: no-referrer`.
- Sign-in and step-up are rate limited per account and per IP hash.

## Deployment on this host (§12.7)

The portal runs on `127.0.0.1:8090` and is published through the existing
`cloudflared` tunnel (`91a56e61-…`) as **portal.freyajeffers.rocks**.

- Ingress: `/etc/cloudflared/config.yml` → `portal.freyajeffers.rocks: http://127.0.0.1:8090`.
- DNS: a CNAME to the tunnel (`cloudflared tunnel route dns`).
- Access: application `phone-diary portal` (`6fc95a98-…`) bound to the reusable
  policy `webui-home-email-allow`, which covers the three parent addresses **and** a
  service token — so both humans and automation get in without a second policy.

Notes worth keeping:

- `curl` gets **403** on every hostname in this zone (`webui`, `hermes`, `portal`):
  that is bot protection, not Access. A browser sees the Access login. Do not read a
  403 as a broken app.
- Pass `PORTAL_PUBLIC_URL=https://portal.freyajeffers.rocks` when running behind the
  tunnel, or auth callbacks are computed from the proxy's own origin and magic links
  come back to the wrong host.
- **A public deployment now refuses to start unless its configuration is complete.** With
  `PORTAL_PUBLIC_URL` naming a real host (or `NODE_ENV=production` / `PORTAL_ENV=production`)
  the portal requires `PORTAL_ALLOWED_HOSTS` (`portal.freyajeffers.rocks`),
  `PORTAL_CSRF_SECRET` **and `PORTAL_SESSION_SECRET`** (`openssl rand -base64 32` each),
  refuses a `http://` or loopback public URL, and lists every problem in one startup error
  rather than one per restart. Signing keys, host lists and secrets live in
  `~/.config/phone-diary/hosted.env` (0600) — never in the unit file, which is
  world-readable. Both secrets have to survive restarts: without `PORTAL_CSRF_SECRET` the
  process mints a fresh key and every open form is dead, and without
  `PORTAL_SESSION_SECRET` every session, OAuth flow and step-up ticket is sealed with a key
  that dies with the process, so every restart signs every parent out. A request addressed
  to a hostname that is not on the allowlist is answered `421` before any handler reads it.
- Behind the Cloudflare tunnel, also set `PORTAL_TRUST_CF_PROXY=1`. The socket behind the
  tunnel is loopback for every request, so without it the rate limiter would put every parent
  in one bucket; with it, `cf-connecting-ip` — and only a single plausible address in it — is
  the caller's key. A development instance reached directly must leave it unset, or a caller
  could choose their own bucket by forging the header.
- Supabase Auth's Site URL and redirect allowlist must include
  `https://portal.freyajeffers.rocks/auth/callback` for magic links to return.
- `PORTAL_DEV_PASSWORD_LOGIN=1` mounts a password form for local testing. Without it
  the `POST /sign-in` route does not exist (404), which is what production gets.
- Optional direct OTLP/HTTP JSON trace export is configured via standard OpenTelemetry
  environment variables (`OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` or
  `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_HEADERS`, `OTEL_SERVICE_NAME`) in
  `~/.config/phone-diary/hosted.env` (0600). There is no default endpoint: when unset,
  trace export is completely disabled with zero network calls. Spans carry only
  low-cardinality route templates and Supabase operation names (zero PII).

## Google sign-in (§12.7)

- Google Cloud project **phone-diary-oauth-3619** (unorganised, so the consent screen
  stays in *Testing*: 100 users over the app's lifetime, and publishing to production
  needs verification an unorganised project cannot complete).
- OAuth client: *Phone Diary portal*, type Web, redirect
  `https://raqtetzymzzqskhukgzp.supabase.co/auth/v1/callback`.
- Supabase → Auth → Providers → Google holds the client ID/secret; the callback URL is
  shown on that page and must match the client exactly.
- Supabase → Auth → URL Configuration: Site URL `https://portal.freyajeffers.rocks`,
  redirect allowlist contains both the tunnel callback and `http://127.0.0.1:8090/auth/callback`.
- Credentials are kept out of the repo at `~/.config/phone-diary/google-oauth.env` (0600),
  and the hosted portal environment at `~/.config/phone-diary/hosted.env` (0600).
- **Verified end to end** (chooser → consent → callback → a session the pages render)
  against the hosted project, using `fboniface@unr.edu`. Testing mode has **two** test
  users because the console rejects `bonifacefreya@gmail.com` as "not associated with a
  Google Account or not eligible"; it is not a UI failure, and no third address can be
  added until one exists.

**Two things that will look like bugs and are not:**

1. Google sign-in is an authorization-code flow with **PKCE, held on the server**
   (`portal/src/lib/oauth-flow.js`). `/auth/google` mints a verifier, seals it into
   `__Host-pd_oauth_state` (`HttpOnly`, `SameSite=Lax`, ten minutes) and sends only
   `SHA-256(verifier)` to the provider. `/auth/callback` opens that cookie, deletes it
   before spending anything, exchanges the code with `grant_type=pkce`, and answers **403**
   when there is no pending flow — a callback that was not started in this browser, or a
   second visit to the same URL, has nothing to spend. There is no fragment flow: a page
   that reads `#access_token=…` puts a bearer token in reach of every script on it.
   `GET /auth/session/token` is gone for the same reason; passkey registration is proxied
   through `/account/passkeys/registration` (options) and `…/registration/verify`, so the
   page gets a challenge and never a token.
2. The portal sends `Content-Security-Policy: script-src 'self'`, so **inline scripts
   never run**. Browser-side auth logic lives in `/assets/portal-auth.js` and takes its
   configuration from a `<script type="application/json">` block. Any new page that
   adds an inline script will silently do nothing.

The passkey buttons are on that asset (`action: passkey-signin` / `passkey-register`),
which is why they work under that policy. While the browser's own prompt is open the
region holding the button is `aria-busy="true"` and a `role="status"` line says what is
being waited for — a disabled button is not re-announced, so the label change alone
reached only the people looking at the screen. The error sentence is written *after* the
region stops being busy: an `aria-busy` region holds its changes back. With scripts off
both pages carry a `<noscript>` that names the way out that still works (an email link or
Google, both of which finish on the server) instead of leaving a button that does nothing.

### What the device page says first

The page used to open with one line carrying the model, the policy pill and the clock,
put the phone's own time zone inside the collapsed *Phone details* drawer, and answer
"is a limit actually enforced?" five sections further down under the pause controls.
Those are the three things a parent opens the page to check, so they are now a
description list (`<dl class="facts">`) at the top: **Last check-in** (relative, with the
absolute time in the phone's own zone on a `<time datetime>` element), **Its own time
zone** (only claimed when the phone reported one — `deviceTimezone()` falls back to UTC
for the day arithmetic, but the card says "not reported yet" rather than passing UTC off
as the phone's zone), and **Will a limit hold?** (managed phone versus not managed, with
the link that explains or fixes it).

That block is the `#device-live-summary` refresh target, so it is rendered by one
function (`deviceSummarySection()`) for both the page and the fifteen-second `/live`
fragment: the two had drifted, and a page left open lost its enforcement and collection
warnings on the first refresh because only the page rendered them. Notices that depend on
RPCs the fragment does not run (capability warnings, collection gaps, the enforcement
warning) now sit outside the refreshed element, where a tick cannot erase them.

### The one script, and what the page is without it

`PORTAL_REFRESH_JS` (`/assets/device-refresh.js`) is the only script the device page
loads, and it is **strictly opt-in progressive enhancement**. The page is complete and
usable with scripts off — every fact, table and form is server-rendered — and the script
only replaces regions that already have content with a newer copy of themselves. Three
rules keep it there:

- **Opt-in, from one value.** `portal/src/views/live-refresh.js` produces both the
  `data-refresh-url` marker the page carries and the `<script>` tag in the frame from the
  same URL, so a page can never have the script without opting in, or opt in without the
  script. Without the marker the asset returns on its first line.
- **No content of its own.** The script writes to exactly one element it did not create:
  the empty, `hidden` `[data-refresh-status]` paragraph. Everything else it touches is
  swapped in from the `/live` fragment, which is rendered by the same functions as the
  page. `data-enhance-only` is the declared write surface — the live status line and the
  auth error boxes — and the parity gate treats text added outside it as content that was
  put in the wrong place.
- **No claim the page cannot keep.** The markup used to ship *"Live data refresh is active
  while this page is visible."*, which was false in every browser with scripts off: nothing
  on that page would ever refresh. The sentence now belongs to the script
  (*"Live updates are on…"*), and the server sends a `<noscript>` instead: *This page does
  not update itself. Reload it to see the latest check-in.*

Two gates hold the line. `portal/test/zero-js-contract.test.mjs` reads the markup and the
asset (opt-in pairing, hidden-or-empty enhancement regions, filled refresh targets, the
script's complete selector list). `portal/test/nojs/zero-js-parity.test.mjs` renders every
page in Chromium twice — scripts disabled, then enabled — and fails when the first render
cannot stand alone (no heading, no control, a POST form without CSRF, an empty refresh
target, a claim of a refresh it cannot perform) or when the second removes, rewrites or
supplies content outside a `data-enhance-only` region. Both carry negative controls — a
page whose text arrives from a script and one whose script deletes a paragraph — because a
gate that cannot fail is not a gate.

### The offline parent code

Under **Offline parent code** the device page offers one form: pick what the code is for —
30 extra minutes, a 15-minute pause, letting the blocked app open, or (owners only)
removing the phone — and the page returns eight digits. They are stored nowhere the browser
can keep them: the result page is rendered rather than redirected, sent `Cache-Control:
no-store`, and the digits are checked on the phone, so neither side needs the internet.
The code lasts about thirty seconds and is spent when the phone accepts it. The section
says "not set up yet" until the phone has registered its seed, which it does on its next
check-in; a phone with no seed is not offered a form that would fail.

### Offline bundle

A phone with no signal still records; it cannot tell anyone. The device page carries an
**Offline bundle** card for that case, and it is deliberately boring: one passphrase, one
control in each direction.

- **Download the policy bundle** writes the phone's latest *signed* revision into an
  encrypted file (`PDSN`, AES-256-GCM under a PBKDF2 key from the passphrase). The bytes of
  the canonical policy come from `rpc_sneakernet_policy_v1` — `body::text`, the exact string
  the phone hashes — rather than from `JSON.stringify`, because a re-serialised document
  would fail verification for a reason nobody could see.
- **Import the diary bundle** takes the file the phone wrote, opens it with the same
  passphrase, checks that it names *this* device and family, and hands the rows to
  `rpc_import_sneakernet_events_v1`. That function is a parent-authenticated wrapper over the
  same ingest core the phone's own upload calls, so consent gating, capture blocks, location
  coarsening, retention and the hourly budget all apply.

Neither control claims more than it knows: the policy is applied when the phone opens the
file, and confirmed on its next check-in; an export does not remove anything from the phone.
Refusals are sentences rather than codes — a short passphrase, a file that will not open, a
bundle for another phone, and a failed import each say what happened and what to do.

### The Danger Zone

Everything that ends or changes this phone's place in the family is in one bordered,
labelled `<section id="danger-zone">`, ordered by what it costs and kept away from
*Pause the phone*:

1. **Stop managing this phone** — Device Owner offboarding, typed `UNENROLL`, offered
   only when the phone reports that it is managed.
2. **Remove this phone from the family** — typed `REMOVE`, cancels queued commands and
   revokes the pairing; the diary on the phone survives.
3. **Start over on this phone** — typed `RESET`, clears the diary and the pairing on the
   phone.

Each is its own `<details>` with its own typed word, and *Remove* is no longer nested
inside *Start over* (it was, so opening the erase confirmation read a second action's
consequences in the middle of it). A revoked phone gets no zone at all: every control in
it would target a phone that no longer receives commands, and the summary card already
says it was removed.

### Removing a phone from the family

A phone that was replaced, or whose app was reinstalled (a reinstall is correctly a *new*
installation with a new install id), leaves a row behind — and two phones with the same
default name are indistinguishable in the list. The device page therefore offers **Remove
this phone** (`rpc_revoke_device_v1`), behind a typed `REMOVE` confirmation and a
consequence sentence:

- the device's `enrollment_state` becomes `revoked`, with `revoked_at` and `revoked_by`;
- every queued or delivered command for it is cancelled, so a handset that comes back
  online cannot pick up a policy or a pause it should no longer receive;
- the row and its events stay, so the diary still resolves history — removal is not
  deletion, because a diary a parent can quietly rewrite is not evidence;
- the list stops showing it, and the phone itself reports that its sign-in expired.

The state was filtered by the portal from the first device list, with a comment saying a
revoked phone must not sit beside a live one, but nothing ever set it: there was no way to
clear a stale handset.

### Restoring a phone, and starting over

The device page carries two disruptive-shaped controls, both deliberately parent-only.
The restore code is its own *Moving to a new phone* disclosure because it hands something
back rather than taking it away; *Start over* is the last item in the Danger Zone above,
because it is the only one with nothing to undo:

- **Generate a restore code** — shown once, valid fifteen minutes, one use. It is
  what lets a re-installed app take its diary and identity back; see §20.6. The code is
  never put in a URL: the POST parks `{code, expiresAt}` in a two-minute `HttpOnly`
  cookie (`pd_restore_code`) scoped to `Path=/f/<familyId>/devices/<deviceId>`, and that
  page expires the cookie as it reads it. A restore code in a Location header is a live
  credential in the address bar and in the history of whatever device the parent used,
  and it is enough to take a phone's diary back.
- **Clear this phone and restart setup** — queues `reset_device`. The parent types
  `RESET` to confirm, because it is the only action here with nothing to undo. The
  portal keeps everything already synced; only the phone is cleared.

### Motion, and the frames the portal is held to

The portal answers with motion in exactly one place. A notice is the reply to something a
parent just did — saved, refused, sent — so it fades in over `--motion-base` (200ms), and
the fade changes opacity only: a slide or a scale would be the part of motion a
vestibular-disordered reader has to track. Every interactive control changes colour over
`--motion-fast` (120ms). `--motion-slow` (280ms) exists for a surface that has not needed it
yet. A parent whose system asks for reduced motion gets the end state immediately: the
reduced-motion block collapses all three tokens *and* keeps its universal `!important` rule,
so a component that reads a token cannot keep its length, and
`portal/test/motion-tokens.test.mjs` holds the sheet to exactly one animation, to
opacity-only keyframes, and to durations that come from a token rather than being typed at a
rule.

Layout is held by a screenshot matrix rather than by a rule list. Four layout archetypes —
the overview, the device page, the policy editor and the diary — are rendered from the same
fixtures the accessibility layers audit, at five themes, three widths (320, 360 and 1200px),
200% type in every theme and 100% in the light one, and compared against 72 committed PNGs
with no pixel tolerance. Each capture is preceded by a measurement of the document's own
scroll width, so a page that starts scrolling sideways fails even if somebody accepted the
new image. The fixtures are served with the clock pinned and driven by Playwright's own
pinned Chromium, because a screenshot taken against whatever browser is installed is a
screenshot that changes when the browser does.

The matrix found the reflow defects this section used to have. A rem doubles with the
reader's type, and three layouts had used one where a width was meant: the card grid's 17rem
track, the facts grid's 15rem, and a phone table's fixed 6rem label column all became wider
than a 320px phone at 200%, and the table's value column was left no width at all. Each is
capped by its container now (`minmax(min(17rem, 100%), 1fr)`), a labelled table cell becomes
one column when the row is narrower than sixteen of its own type sizes (a container query in
`em`, so 100% is untouched), and unbreakable tokens — a zone name, a package id, the
signed-in address — break inside their box rather than widening the page.

## The household page

`/f/:familyId/household` is the page that shows what the family actually is: the adults and
their tiers, each child with their screens and shared budget, and — for an owner or a
parent — the controls to change them. It is drawn for all three tiers and editable only
where the matrix allows, and the controls are absent rather than disabled-and-listed: a
viewer is not sent a form that posts a role change, and the database would refuse it anyway.

- **Adults.** An owner gets a role select and an optional end date per active adult, plus a
  Remove button. The last active owner's controls are disabled with the rule written beside
  them ("a family always keeps one owner"), because a button that only ever produces an error
  teaches a parent to distrust the page.
- **Children.** Each child is a card: the shared figure (used of budget, the overshoot when
  there is one), a row per limited app with its own limit and over-by badge, the screens filed
  under that child with their last check-in, a "move a screen here" select, and the settings (name,
  timezone, offline grace). A silent screen raises the split-brain note: the figure may be
  lower than what the household spent, and the difference is counted when it reconnects.
- **Every form is a POST that redirects**, with the double-submit token, and refusals come
  back as sentences on the same page: `?error=role-last-owner`, `role-forbidden`,
  `child-invalid`, `child-failed`.

## Two parents editing one policy

The policy form used to re-read `current_revision` at publish time, which meant
`rpc_publish_policy_v1`'s optimistic lock could never fire from the portal: a co-parent who
published while a parent was editing was silently overwritten. Both editors now carry the
revision they were drawn from, and a refusal is a **409 with a merge**, not a reload:

1. `threeWayPolicyMerge(base, theirs, mine)` (`portal/src/lib/policy-merge.js`) keeps every
   field only one side touched, takes theirs where only they touched it, and reports only the
   fields both changed differently. `rules.apps` is compared by `package`, so a reordered list
   is not a conflict and a package one parent added while the other limited it is.
2. The page (`portal/src/views/pages-merge.js`) shows both values per conflicting field with
   a Yours/Theirs choice, plus a sentence saying nothing was lost and which revision it started
   from and which will be created.
3. Submitting posts the body it displayed, both revisions and one choice per conflict; the
   route recomputes the same conflicts in the same order, applies the choices, signs the merged
   document and publishes with `expected_revision = theirs`. If a third publish lands first,
   the page is redrawn against the newer revision.

A merge whose result already equals the published body redirects as "nothing changed"; a merge
with no conflicts (both edited the same fields the same way) is retried rather than shown as an
empty page.
### The school calendar

A district publishes the year as one `.ics` file, and the phone needs exactly one thing
from it: which dates are not school days. The page at
`/f/:familyId/devices/:deviceId/calendar` (linked from the phone's sub-navigation) takes
the file's text, and does the whole import server-side — no OAuth, no calendar account, no
refresh token, nothing that can later fetch on its own.

The importer is deliberately narrow. It reads `VEVENT`s, expands bounded `DAILY`/`WEEKLY`
recurrences, honours `EXDATE`, converts a UTC timestamp into the phone's own zone so a
holiday that starts at 04:00Z is still the 26th where the school is, and classifies a
summary as `no_school`, `early_release` or `summer_break` only when the words say so.
*Picture day* and *PTA meeting* are school days, and treating every entry as a holiday
would switch Focus Mode off for a year. A calendar it cannot read exactly is refused with
a sentence per problem and the pasted text kept, because an import that silently drops one
holiday is a child sitting in Focus Mode at home on Thanksgiving.

Nothing is signed until the list is shown. The page renders the date ranges the signed
policy already carries, the early-release default and where it came from, and a separate
control removes the calendar — which publishes a revision without the block rather than
leaving the phone holding dates nobody meant any more. The advanced collection editor
carries all three policy blocks it does not render (`calendar`, `location_profiles`,
`study_presets`) through a publish unchanged, so changing a limit never quietly deletes the
year.

The same page carries the one press the calendar cannot make for you: **Today is not a
school day — Snow day / Sick day**. A district does not publish a snow day, and a parent
should not have to edit a signed policy from the school car park. These two buttons do not
publish anything; they queue a `day_override` command on the ordinary command channel, and
the phone applies it to *its own* date and forgets it at midnight. The portal never decides
which day the child is having: a parent travelling, or a tab left open since yesterday,
would otherwise switch off the wrong day. The override outranks the imported calendar and
the place profile for that day and leaves both untouched.

## Split custody: two keys for the three actions one parent must not take alone

A household can require **two parents' keys** for the three actions that cannot be undone
by clicking again: publishing a policy, taking Device Owner off a phone, and deleting the
household. The registry is `/f/:familyId/custody/keys`; the co-sign step is
`/f/:familyId/custody/cosign`, reached automatically when an action needs one.

Each parent registers **two** keys, because one key is a single point of failure for the
recovery path itself:

- **a hardware key** — a WebAuthn credential the browser creates on the parent's own
  device (phone, YubiKey, laptop with a fingerprint reader). Only the public half reaches
  the server, the private half never leaves the authenticator, and every assertion has to
  verify the *person* (a fingerprint, a face, a PIN), not merely a touch.
- **a printable card** — an Ed25519 key made on an offline machine with
  `node tools/signing/cosign-offline.mjs keygen`. The custody page asks for the block
  between the `-----BEGIN PUBLIC KEY-----` markers; the private half stays on the card. It
  is the key that still works when the hardware key is in a drawer, lost, or in a house
  that is not reachable.

The page states the household's standing in one sentence — how many parents hold a key and
what that does and does not enable — and, for a household that is not yet in split custody,
what is still missing. Both registration paths are gated on a five-minute passkey step-up
once the household *is* in split custody: a mailbox that can sign a parent in must not be
enough to change which keys can authorise a deletion.

A co-sign step shows the exact bytes to be signed and their sha256, a QR of the WebAuthn
challenge, and a form. With a hardware key the button fills the form in; with a card the
parent signs the displayed text offline and pastes the signature. **The page works with
JavaScript off** — the offline path is a plain form — because a household whose recovery
depends on a script does not have a recovery.

Nothing is decided on the co-sign page. It hands the signature to `sign-policy`, which
verifies it against the key the *database* says is active for this household and then signs
with the server's own key; the database refuses to publish, queue or approve without the
result. The phone re-verifies both signatures against the key it pinned (KB-W12-02C), so a
compromised server cannot sign a permissive policy on its own.

## Pause, consented media and graduation (§12.10, Release 0.3)

`GET /f/:familyId/autonomy` is one page for three questions that are really one: how much of
this phone is still managed. It is drawn from `rpc_release03_overview_v1`, which also decides
whether the controls exist at all.

**The gate is a database answer, not a build flag.** `release_signoffs` holds two rows — the
California COPPA/CCPA review (`wp_d4_us_california_legal`) and proof the media buckets are
private (`wp_c18_private_storage_buckets`) — and `release03_gate()` answers `enabled` only when
both exist. Every mutating RPC calls `pd_require_release03()` and refuses with
`PT503 FEATURE_DISABLED`. The page renders the missing approvals by name and draws no form,
because a control the server would refuse is worse than an absent one.

**Pause every phone** is a chip row (15 minutes, half an hour, an hour, until tomorrow) and one
POST. `rpc_issue_family_pause_v1` writes one `family_pauses` row and one `pause` command per
active phone in a single transaction, skips graduated phones, and refuses a second live pause
(`FAMILY_ALREADY_PAUSED`). The pause's length *is* the command's TTL, so a phone that is offline
is still free when the time runs out. **End the pause now** writes `resume` commands, and it is
the one release control that is *not* behind the gate: starting a pause needs the sign-offs,
ending one is how a family gets its phones back, so a withdrawn approval can never strand them
in a pause they cannot shorten.

**Asking for a capture** is one select and one button per phone, and only when no ask is already
waiting. `rpc_request_media_v1` refuses a graduated phone (`DEVICE_GRADUATED`), an unknown kind,
and a second live ask (`MEDIA_REQUEST_PENDING`); the request lapses in five minutes and an
expired one is *answered* as expired rather than accepted late. A stored capture is listed with
its length and when it will be deleted, and its link goes to
`GET …/media/:artifactId/playback`, which calls `rpc_media_playback_v1` (which writes
`READ_SENSITIVE_DATA` with the `media` category) and only then mints a sixty-second signed URL
from the private bucket. When storage or its policy is not configured, the route redirects with
a sentence saying so instead of sending the parent to a URL that 404s.

**The trust ladder** is a radio list per phone; `rpc_record_trust_level_v1` appends to
`trust_level_transitions`, refuses a no-op, and refuses to move a graduated phone back
(`graduated` is terminal). Graduating expires any pending ask in the same transaction.

**Graduation** links to `GET …/graduation`, which returns the manifest and its documents as a
JSON attachment: the policy history, the consent receipts, the unenrollment report, a digest of
each and a digest of the digests. Removing Device Owner is *not* performed here — the phone does
that itself, and only after verifying the files it wrote (see `admin/GraduationArchive.kt`).
## Language and direction

The portal is written in English and shipped in Spanish, and every sentence the *shell*
renders — the frame, the navigation, the theme switcher, the sign-out page, every redirect
notice, every form refusal and every error page — comes out of a catalog rather than out of
the source file. Two modules carry it:

- `portal/src/i18n/locale.js` — which tags this build ships (`en`, `es`, plus the
  `en-XA`/`ar-XB` verification pseudo-locales), how a tag is normalised and matched, how
  `Accept-Language` is parsed, and which way a language reads. `Intl.Locale` is the
  authority; the explicit right-to-left list is only a fallback for a runtime without it.
- `portal/src/i18n/index.js` — `t(key, params)` and `tp(key, count, params)`. The request's
  locale is chosen once by `resolveLocale` and carried in an `AsyncLocalStorage`, so a
  renderer forty functions below the middleware does not have to be handed a language it
  would forget. A key that is not in the catalog renders as `⟦key⟧` rather than as English:
  a missing translation has to be visible in a screenshot, not silent.

A language is chosen in this order: `?lang=` (the switcher and the verification probes),
then the `pd_locale` cookie, then the browser's own preference. Only a shipped tag can win —
a request for `fr` falls through to the next source rather than being remembered as a
preference that does nothing, and a request for `ar` gets the English page because serving
English words inside a mirrored frame is a worse answer than the one language this build
speaks. `GET /language?set=es` stores the choice for a year and returns the reader to the
page they were on (validated by the same same-origin helper the theme links use). The
response carries `Content-Language` and `Vary: Accept-Language, Cookie`.

**Plurals are selected, not substituted.** A counted entry is an object keyed by CLDR
category and `Intl.PluralRules` picks the form, so `1 pendiente` and `3 pendientes` are two
data points rather than a branch, and a language with a dual or a paucal needs no code.
**Dates and numbers** go through `Intl.DateTimeFormat`/`Intl.NumberFormat` with an explicit
locale and the family's time zone (`portal/src/i18n/datetime.js`); a run whose direction
differs from the page's — a name, a clock time, a package id — can be isolated with the
Unicode isolate pair so bidi cannot move punctuation around it.

**Right to left** is a layout property, not a stylesheet rewrite: every margin, padding,
border side and position in `portal/src/styles/*.js` is a logical property
(`margin-inline-start`, `border-inline-start`, `inset-inline`), `layout()` writes
`lang`/`dir` on `<html>`, and the two places where a physical value is unavoidable — the
switch knob's `translateX` — carry an explicit `[dir="rtl"]` rule.
`portal/test/i18n.test.mjs` fails on a physical property in the sheet.

**The pseudo-locales are the proof, not a feature.** `?lang=en-XA` accents every sentence
and pads it to 135% of its English length, so a button that clips or a row that wraps is
caught before a translator produces a longer string than this one; `?lang=ar-XB` keeps the
words, mirrors the bracket glyphs and flips the frame, so a margin written for one direction
is visible. Neither is offered in the switcher: a parent who chose one would get accented
English with no way to understand why.

**What is translated today** includes the shell, redirects, and the page-body tranche landed in
KB-W11-01B. `portal/test/i18n-coverage.test.mjs` measures the remaining renderer prose rather
than leaving it to memory: converted files stay at zero, and every other file carries a budget
that may only fall.
