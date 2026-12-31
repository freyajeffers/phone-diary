# 12 — UX remediation plan (§23)

Remediation for `docs/ux-review-0.2.0.md`. Written from the eight RED findings outward,
because five of them are the same failure wearing different clothes: **the product does
not tell a parent what happened.**

> Nothing here is implemented. Ordering is dependency-driven, not severity-driven: the
> entry path (Phase 1) blocks every later phase from being testable by a real person.

---

## 23.1 The three root causes

Everything in the review reduces to one of these. Fixing findings without fixing these
will produce a product that passes the review and still cannot be used.

**R1 — No entry point.** A family can only be created by `tools/dev-seed.sh`, and a
pairing code only by `rpc_create_pairing_code_v1`, whose callers are one test and that
script. The portal's copy ("create one from the app") and the app's copy ("pairing code
from the parent") each point at the other. The product is unreachable by design, not by
oversight.

**R2 — Actions are silent.** Pairing changes a database row and no pixel. Publishing a
limit changes `current_revision` and no pixel. Both are the moments that matter most,
and both look like nothing happened — so a parent repeats them, producing duplicate
devices (observed: a second device row from one re-tap).

**R3 — Numbers are stated without their basis.** "20h 7m today" on a phone paired a
minute ago is technically the platform's counter and socially a lie. "never synced ·
last check-in 2 minutes ago" is two true columns and one false sentence. A diary's only
asset is that its numbers mean what they say.

**Design rule for this plan:** every phase ends with the product *saying something
true and visible* at the moment a parent acts. That is the acceptance criterion, not
the ticket being closed.

---

## 23.2 Decisions needed before Phase 1

| # | Question | Recommendation | If unanswered |
|---|---|---|---|
| D1 | Where does a parent create a family — portal, or the child app? | **Portal.** The app is installed on the child's phone; a parent creating a family there means using the child's device, which is the wrong hands. | Portal gets a `/start` route; app copy changes to point at the portal's URL. |
| D2 | Invites: email-based (Supabase auth invite) or code-based? | **Code**, reusing the pairing-code machinery. Email invites need deliverability, bounce handling, and a resend story for one parent inviting another. | Second parent joins by code typed on the portal. |
| D3 | Does the pairing code bind to a *device row* created by the parent, or is it family-wide as it is now? | **Keep family-wide** (`p_family`, `p_ttl_seconds`). It already works, and device rows are created at pairing. Renaming a device afterwards is the fix, not pre-creating rows. | No schema change; Phase 2 adds naming. |
| D4 | Is "usage since pairing" acceptable for the first day, or must it reconcile with the platform counter? | **Label it.** Show "since this phone was set up (2h)" for the first 24 hours, then "today". Reconciling with pre-install usage invents data the app cannot have. | The figure stays misleading on day one. |

---

## 23.3 Phase 1 — an entry point (R1)

Closes: review #1, #7. Unblocks: everything.

**Status: implemented.** Two of this phase's assumptions were wrong, and the code says
so rather than the plan:
`rpc_create_family_v1`, `rpc_create_invite_v1`, and `rpc_accept_invite_v1` already
existed — nobody called them, so R1 was an interface gap, not a missing capability. And
invites are 16+ character hashed **tokens** (the `family_invites` table and both RPCs
predate this work), so joining uses a copyable link rather than the short typed code
D2 assumed. A short code would have been a second, weaker secret for the same job.

**Backend**

- `rpc_create_family_v1(p_name text)` → family + owner membership + a first device
  placeholder is **not** created (per D3). Returns `{family_id, name}`.
- `rpc_join_family_v1(p_code text)` → membership with role `parent`, single-use code
  from a new `family_invites` table, reusing the pairing code's shape exactly: 8
  characters from the same ambiguity-free alphabet, `sha256(upper(code))` as the stored
  hash, 15-minute expiry, `consumed_at` for single use.
- Both validate with the existing error registry (`PT400/403/404/422`), and both are
  idempotent to a second tap (a repeated create returns the existing family rather
  than a second one).
- pgTAP: `32_family_creation.sql` — create, duplicate create, join with valid/expired/
  reused code, non-member cannot join.

**Portal**

- `GET /start` — two panels: "Start a family" (name field) and "I have an invite code".
  This is what the no-family page becomes instead of an instruction to leave.
- Entering a code issues a pairing code for the new family and shows it in the same
  place (see Phase 2), so the whole first run is one screen.
- Copy rule: no "reload", no "the app", no raw identifiers. Every sentence names the
  thing the parent is holding.

**Acceptance**

1. A signed-in account with no family lands on `/start`, not on a dead end.
2. Creating a family produces exactly one family and one owner membership, twice
   tapped.
3. The page ends by showing a pairing code and the sentence "Type this on your child's
   phone."
4. `PORTAL E2E` includes: new account → `/start` → create → code displayed.

**Size:** L · **Files:** 1 migration, 1 test file, `portal/src/index.js`,
`portal/src/views.js`, `portal/src/lib/queries.js`.

---

## 23.4 Phase 2 — enrollment that announces itself (R2)

Closes: review #2 (done), #3, #4, #10, and the pairing half of #16.

**Status: implemented and verified on the device.** On the shared Waydroid handset,
after the local reset left its device row behind, the app said *"This phone needs setting
up again … Nothing is being recorded"* rather than pretending. Tapping through, entering a
code minted from the portal, and submitting produced — in place of the unchanged setup
screen that started this review — *"This phone is set up for Jeffers Household"*, plus
*"Only app usage totals have been reported so far … has not chosen what else to record"*.
The database holds one new row, `WayDroid arm64 Device`, `active`.

Deliberately **not** done: turning on the blocking guard on that device. The same screen
carries `Browser — No time left today`, so enabling it would block the browser this host
uses for other checks; the guard's own behaviour is covered by the instrumentation.

**Status: implemented.** Three causes, all found in code rather than inferred:

1. `MainActivity.setContent` always rendered `OnboardingScreen`; nothing read
   `DeviceStore`. A paired phone therefore showed setup forever, and pairing "worked"
   with no visible effect.
2. The duplicate-device bug this plan attributed to "a second tap" is narrower: every
   tap signs in a **new anonymous account**, so the server's "already bound" guard could
   never fire. Idempotency had to be keyed on something that survives a new account —
   a per-install id.
3. The nickname was the literal string `"Android phone"` in `pairDevice`, so two
   children's phones were indistinguishable in the portal.

**Found during the manual device check (the last item Phase 8 left open), and fixed:**
the announcement was still ungrounded. `PairedScreen` rendered from the local
`device.json` alone, so a phone whose family was deleted — or after `db reset`, which
removes every enrolled client — went on saying "This phone is set up … Recording starts
on the next sync" indefinitely while the server refused every packet. Worse, the refusal
was swallowed: `FORBIDDEN`/`NOT_FOUND` mapped to `SURFACE_TO_USER` and then to
`Result.success()`, and `UNAUTHENTICATED` failed the work with nothing durable. The phone
therefore had no mechanism to learn it had been forgotten.

Now: `Enrollment.syncProblem` records what the server said (`DEVICE_UNKNOWN`,
`REAUTH_REQUIRED`), `markSynced` clears it on the next success, and `PairedScreen` states
the truth — "Waiting for the first sync", "Last synced 10 minutes ago", or "This phone is
no longer registered with <family>. Nothing is being recorded", with a *Pair this phone
again* button. The wording is a pure function with seven unit tests, including a clock
that jumped backwards.

**Also found by looking at the page rather than the HTML:** the pairing code was
displayed as one unbroken run (`7NTA9PM2`) while the app's hint read "like `ABCD-EFGH`" —
and the server hashed the code exactly as typed, so anyone who copied the example could
not pair. `normalise_pairing_code` now strips separators and case (tested in
`35_pairing_code_normalisation.sql`), the portal displays the code grouped in fours, and
the device was re-paired with a lower-case dashed code to prove the path end to end.

Verified on the Waydroid device, in order: the false promise became "Waiting for the first
sync"; after the next sync the screen read "This phone needs setting up again — no longer
registered with Jeffers Household. Nothing is being recorded"; pairing with a fresh code
produced "This phone is set up — Synced just now"; and pairing the same phone a second time
left exactly one device row for it.

**Device (app)**

- Persist enrollment before the UI transitions; if the write fails, say so instead of
  showing an unchanged screen. `PD_ENROLLED device=<id> family=<id>` log line.
- On success, replace the setup screen with a confirmation: the family name, the
  device name, and "This phone is now reporting to <family>."
- Ask for the phone's name as part of that confirmation (default: `Build.MODEL`), so
  the portal never shows "Android phone".
- Make the setup screen a single required action: short summary → "What will be
  recorded" collapsible → consent tick → code field → Pair. Move the debug/release
  and export material to a "Moving to a new phone" screen reachable from settings.
- Fix the contradictory state: if this phone is enrolled, the setup screen must not
  render at all.
- Prevent duplicate devices: pairing with an already-enrolled device re-uses its row
  (idempotency key = the app's install id), never creates a second.

**Error mapping (app + backend)**

| Backend | Currently | Should say |
|---|---|---|
| `PT404 NOT_FOUND` | `NOT_FOUND` | "That code isn't one we know — check the letters, or ask for a new one." |
| `PT410 EXPIRED` | raw `EXPIRED` | "That code has expired. Codes last 15 minutes; ask for a new one." |
| `PT409 CONFLICT_STATE` | raw | "This phone is already set up for another family." |
| `PT400 VALIDATION_FAILED` | raw | "That wasn't a pairing code — it's 8 characters, like `ABCD-EFGH`." |
| `PT413` | raw | "That was too long to be a code." |

A single `SyncAction`-style mapper, tested with a table of every code in the registry
so no backend string can reach a screen unmapped.

**Acceptance**

1. Pairing shows a different screen within one second, naming the family.
2. Killing and relaunching after pairing lands on the paired state.
3. Pairing twice with the same code creates one device, not two.
4. Every error in the registry has a human sentence; a test fails if one is missing.

**Size:** M · **Files:** `MainActivity.kt`, `data/ApiError.kt`, `data/DeviceStore.kt`,
`notifications/EventStore.kt` (no), `supabase/migrations/*_pairing_idempotency.sql`,
`supabase/tests/33_pairing_idempotency.sql`.

---

## 23.5 Phase 3 — numbers that state their basis (R3)

Closes: review #5, #10; tightens #8.

**Status: implemented.** A re-run found the replacement introduced its own arithmetic —
"24h 60m", and a total above the day itself — both now fixed and gated; see
`docs/ux-review-0.3.0.md`.

`rpc_device_usage_v1` returns the figure with `basis`
(`since_pairing` / `today`), `window_start`, `local_day`, and the device zone; the card
renders the sentence and never the bare number. When the reported time exceeds the
phone's age the page now says so — "2h 15m reported — this phone was set up 2 minutes
ago, so some of that is use from before set-up" — instead of implying the phone measured
it. The contradictory labels are gone: check-in comes from `last_seen_at` only, and the
policy label that read "never synced" beside a fresh check-in is now "no limits yet".

**Location is the same rule, applied to a position.** A cached fix replayed by the
provider is refused once it is older than two minutes, an accepted sample records
`fix_age_seconds`, and the event is stamped with the instant it was *measured* rather
than the instant it was uploaded — so the diary puts a position in the hour it belongs
to, and the page can say "measured 3h 54m before it was read". Before this, a
3.8-hour-old fix was stored as if it were current.

**Backend**

- Pairing time is `devices.created_at` (the row is created at pairing); no new column
  is needed, but the RPC exposes it as `paired_at` so the portal never has to know that.
- `usage_basis` = `since_pairing` while `now() - created_at < 24h`, else `today`.

> **Conflict to respect:** usage is seeded from the platform's counters on purpose —
> the 0.2.0 changelog records why: measuring from when the guard first saw an app let a
> child spend the morning's allowance afterwards. That fix is correct and stays. The
> defect is the *label*, not the seed: the number may include time before this app
> existed, and the page must say so. Do not "fix" this by counting only from pairing;
> that reintroduces the allowance bug.

- The usage figure is returned with its basis and window:
  `{"seconds": 75420, "basis": "since_pairing", "window_start": "...", "timezone": "..."}`.
  The portal renders the sentence; the number is never shown bare.
- Contradictory pairs become impossible by construction: "last check-in" is rendered
  from `devices.last_seen_at`, and "never synced" only when `devices.last_sync_seq = 0`
  — one column each, one label each, never both sentences at once.
- Timezone: the device's reported zone (`devices.timezone`) is the family's zone, and
  every timestamp is rendered in it with the zone named once per page.

**Portal**

- Family card: "Android phone — set up 20 minutes ago · used 1h 12m since setup".
- After 24h: "today" with the local day named ("today, 23 Nov, America/Los_Angeles").
- No percentage, no bar, until the basis is "today".

**Acceptance**

1. A phone paired a minute ago shows minutes, not hours, and says "since set up".
2. A phone that has never synced shows exactly one of the two labels, and never both.
3. pgTAP covers the boundary: 23h59m → `since_pairing`, 24h01m → `today`.

**Size:** M · **Files:** `rpc_device_stats_v1` (new version),
`portal/src/views.js`, `portal/src/lib/format.js`, `supabase/tests/34_usage_basis.sql`.

---

### 23.5b The same rule, one level down: consent is not delivery

Found by testing Phase 2 on a phone rather than reading it: the device page said
"Everything required is being collected" while `device_events` held nothing for that
device. The sentence was computed from consent flags alone, so a phone whose screen
receiver never fires was described as fully collected with an empty timeline — to a
parent, indistinguishable from a quiet evening.

`device_collection_gaps` now returns `awaiting` beside `unsatisfied`: required, agreed
to, and with no evidence in the last 24 hours (`SCREEN_*`/`UNLOCK`/`LOCK` for screen,
`LOCATION_SAMPLE` for location, `NOTIFICATION_POSTED` for notifications,
`usage_buckets` for usage). The portal prints them as different sentences, because they
have different fixes: one is a permission the family has not granted, the other is a
phone that has stopped reporting.

**Status follow-up (0.3.0).** The device walk that closed this phase's manual half found
the basis was applied on the family card and not on the device page, which still said
"Today" over totals seeded from a phone paired minutes ago — the finding this phase exists
for, surviving one click deeper. The device page now states the basis and its age. The same
walk found the app's `NO_POLICY` sentence claiming "nothing is being recorded yet" while
the parent could read that phone's usage totals; it now says what is actually flowing.

## 23.6 Phase 4 — confirmation at the moment of action (R2)

Closes: review #6; supports #11.

**Status: implemented.** The redirect already carried `?ok=published`; the page ignored
it, which is why publishing looked like nothing happening. Now:
"Saved — revision 20. The limit starts the next time this phone checks in, usually
within 15 minutes", plus a standing line of what is actually in force — "Waiting for the
phone to confirm revision 20 (sent just now)" until an acknowledgement for that revision
exists, then "In force: revision N, confirmed by the phone …". Publishing a body
identical to the latest revision returns `?ok=unchanged` and creates no revision, so an
impatient second click no longer manufactures one.

**Portal**

- Publishing returns to the device page with a `notice ok`: "Saved. The limit starts
  the next time the phone checks in — usually within 15 minutes." Plus the server time
  the revision was signed.
- The device page shows the live state in one sentence: "Limits in force since 14:32
  today · revision 3 · phone confirmed at 14:37."
- A revision that the phone has *not* acknowledged is labelled: "Waiting for the phone
  to confirm (sent 12 minutes ago)." Today that distinction exists in the data
  (`policy_acknowledgements`) and is invisible in the UI.
- Double-submit protection: Publish disables on submit and the form carries an
  idempotency token, so an impatient second click does not create revision N+1.

**Acceptance**

1. Publishing changes the page to a sentence naming the pending confirmation.
2. An unacknowledged revision is visibly different from an acknowledged one.
3. Two rapid publishes produce one revision.

**Size:** S/M · **Files:** `portal/src/index.js`, `portal/src/views.js`,
`portal/src/lib/queries.js`, `portal/test/e2e.sh`.

---

## 23.7 Phase 5 — separate the parent's screen from the engineer's (YELLOW)

Closes: review #8, #9, #11, #12.

**Status: implemented.** The policy page now holds apps, minutes, and publish; capture
intervals, collection requirements, location sources, and the raw document moved to
`/policy/advanced`. The device page leads with today's usage and the limits, and the
hardware table, the move-to-a-new-phone flow, and "Start over" are behind three
`<details>` panels — the last one visually marked and last on the page.

Two things this split made possible to get wrong, both now covered by assertions:

- **Each form edits its own half.** A `section` field tells the handler whether it may
  rewrite apps or the collection half; the other half is carried forward from the
  current revision. Without that, publishing a limit silently blanked
  `collection.required`, and an advanced publish blanked the app list. The E2E proves
  both directions on real revisions: a 20-minute sync interval survives a limits-only
  publish, and a ticked app's 45-minute budget survives an advanced-only publish.
- **A limit for an app the phone has not reported is kept.** Those rows cannot be
  ticked, so they would disappear on every publish; a parent who limited an app before
  a reinstall would have to notice its absence. They are carried forward and named on
  the page instead.

Search is a GET form rather than live filtering, because the CSP forbids inline script;
it costs one round trip and works with scripting disabled.

- **Device page** opens with: what happened today, the current limits, the last
  location. Hardware (SDK, ABI, density, security patch) moves behind "Phone details".
- **Policy page** keeps: app list with tick + minutes, publish. Moves to `/advanced`:
  capture intervals, collection requirements, pause scope.
- **App list**: search box, "system apps" collapsed by default, and — when the app a
  parent wants is absent — an explicit line: "Not on this phone. Limits only apply to
  apps the phone reports."
- **One way to set a limit.** The manual `com.example.app` rows are removed from the
  default path and kept only inside the advanced editor, because they are the only way
  to pre-limit an app installed later.
- **Destructive controls** ("Start over", "Export backup") move to a separate section
  with a consequence sentence, a typed confirmation, and no adjacency to ordinary
  controls. Export already clears the phone — that must be stated *before* the button,
  not in a paragraph below it.

**Acceptance:** a first-time parent can set one limit without scrolling past any
interval field; RESET is not reachable in one click from the device page.

**Size:** M · **Files:** `portal/src/views.js`, `portal/src/index.js`.

---

## 23.8 Phase 6 — the styling that is silently dropped (RED, latent)

Closes: review #13.

CSP blocks inline `style=` on every page (4 violations). The layout survives because
`portal.css` carries the important parts, but every new inline style is dead and
invisible.

**Status: implemented.** Eleven inline styles became classes; the "publish" bar's dynamic
width became a five-percent class ladder, because a computed inline width is precisely
what the policy drops. Two details worth keeping: the existing `.bar` class was already
the top navigation, so the bar would have inherited a 0.6rem height and 0.35 opacity —
it is `.meter` now; and `/` answers 303, so the served-page check has to follow redirects
or it inspects an empty body and passes by finding nothing. The harness now asserts both
the templates and four served pages, and `/health` reports which database it is talking
to.

**Found while shipping Phase 1, same phase:** `/assets/portal.css` was served
`max-age=31536000, immutable` from a URL with no content hash. A returning parent keeps
the stylesheet they first downloaded, so every CSS change is invisible to them — the new
first-run panels rendered as plain stacked text in a browser that had already visited.
Now `no-cache` and revalidated (a 304), which is the only correct header without
fingerprinting the filename.

- Move the remaining inline styles into `portal.css` classes.
- Add an E2E assertion: no CSP violation on any page (listen to `console` via CDP or
  assert `document.styleSheets.length` and a computed style on a known element).
- Lint guard: fail the build if `<[^>]+style="` appears in a template.

**Size:** S · **Files:** `portal/src/views.js`, `portal/public/portal.css`,
`portal/test/e2e.sh`.

---

## 23.9 Phase 7 — accessibility, the persona's actual constraint

Not in the review as a ticket because it is not one finding; it is the audience.

**Status: implemented, and measured.** Lighthouse accessibility is 100 on all four portal
pages (sign-in, family, device, policy), from 93 with three failures. What it found, and
what it took:

| Finding | Fix |
|---|---|
| Theme glyphs were **12×16 px** touch targets — the "tiny unlabelled glyphs" the persona complained about | 44×44 links in a named `role="group"`, each with an `aria-label` ("Light", "Match my device") |
| `h1 → h3` on the device cards | `h2`, with the size kept in CSS rather than in the tag |
| A console error on every page load | `/favicon.svg`, served from an inline SVG — no external request |
| No visible focus ring | `:focus-visible` outline on links, buttons, inputs, summaries |
| No meta description | one line, written for a parent rather than a crawler |

Also: inputs and buttons carry `min-height: 44px`, which doubles as the fix for iOS
zooming a form whose font is under 16px. And the app's pairing button now says *why* it
is disabled ("Tick the box above first…") instead of sitting inert; its field already had
a persistent label and a partial-code hint from Phase 2.

- Minimum 16 px body text, 18 px for the disclosure paragraphs; contrast ≥ 4.5:1
  measured, not eyeballed.
- Touch targets ≥ 48 dp; the consent checkbox gets a label that is itself tappable.
- Focus order follows the visual order on both pages; visible focus ring.
- Every input has a persistent label (the pairing field currently has only a
  placeholder, which disappears the moment they type).
- Screen-reader pass on the setup screen and the policy editor with TalkBack; the app
  is the child's phone, and a child using a screen reader must be able to read what is
  recorded.
- Disabled "Pair this phone" explains why: "Tick the box above first."

**Acceptance:** an automated check (axe-core via CDP on the portal) reports zero
serious violations, and TalkBack reads the setup screen in a sensible order.

**Screen-reader status — partially verified, and the gap is named.** This Waydroid image
carries no accessibility service at all (`pm list packages | grep -ci talkback` → 0,
`enabled_accessibility_services` → null), so a real TalkBack pass cannot be performed
here; claiming one would be dishonest. What *was* verified is the tree TalkBack reads:
dumping the setup screen with `uiautomator` showed the consent box and the code field
exposing no name — the label was a sibling `Text`, so both controls announced as an
unnamed checkbox and an unnamed edit field. They now carry content descriptions
("I understand what this phone shares.", "Pairing code from the parent") and the
instrumented test fails if either disappears. The remaining step is a TalkBack run on a
phone that has it, which is a release check, not something this host can do.

A second audit, on the screens the first one did not cover, walks every clickable node
and asks whether it or a descendant has text or a content description — which is what a
screen reader announces from:

| Screen | Result |
|---|---|
| Paired (child) | 6 of 6 clickable nodes named: "See the list", "Save name", "Save my copy of this diary", "Pair this phone again", "Moving to another build, or exporting a backup" |
| Setup (parent) | consent box and code field carry content descriptions; the pair button names why it is disabled |
| Block (child) | controls are text-bearing `Button`s ("Ask for 15 more minutes", "Close") over a sentence stating the limit and what was used |

The same pass confirmed the destructive control behaves: "Pair this phone again" opens a
confirmation naming the cost ("This forgets what is stored on this phone … Anything not
exported is lost"), with "Pair again" and "Keep this phone". It was not confirmed, because
that erases the local diary and the rule here is no wipe without an export or explicit
approval — the dialog being correct is the thing under test, not the wipe.

**Size:** M · **Files:** `portal/public/portal.css`, `portal/src/views.js`,
`android/.../MainActivity.kt`.

---

## 23.10 Phase 8 — regression suite for the persona's path

The review would pass again next week without this.

**Status: implemented.** `tools/check-ux.sh` runs pgTAP, the portal e2e, and the
first-run walk in one command, and refuses to run against a non-local target.
`docs/ux-review-0.2.0.md` §6 carries the checklist: each red finding mapped to the
assertion that fails if it returns, and the two that cannot be automated marked manual
with the reason — the enrollment screen needs a real Android runtime, so it is a release
step on the device rather than a unit test.

Two properties of the gate that took a failure to learn:

- **It serialises itself.** `check-ux.sh` and `check-limit.sh` both publish to the one
  seeded device, and each used to read `current_revision`, publish, then assert an exact
  number. Run together — a gate invoked while a limit run was still going — the second
  publisher moved the counter the first was asserting on, and the failure printed as
  though publishing were broken. Both scripts now take the same `flock`; running two
  gates concurrently queues the second one.
- **A test asserts what it controls.** Even serialised, "revision advanced by exactly
  one" claims that no other publisher exists anywhere, which is not the behaviour under
  test. The e2e now asserts that the counter moved and that the head revision carries the
  body it published; an unchanged publish is proven by the head body's hash and the
  `ok=unchanged` redirect, not by the counter standing still.

- `portal/test/ux.sh`: scripted first-run — new account → `/start` → create family →
  pairing code displayed → (mocked) device pairs → limit set → confirmation visible.
- A "persona checklist" in `docs/ux-review-0.2.0.md` marked pass/fail per release,
  with the seven verdict lines as assertions where possible.
- On the device: **done** — `app/src/androidTest/.../OnboardingRendersTest.kt` deletes
  the enrollment file, writes `retention_days` as an Int (and again as a String), launches
  the real activity and requires the setup screen to appear. A unit test on the parser
  could not have caught the original crash, because the crash was in the screen's read.

  ```
  adb -s <device> shell am instrument -w -r \
    -e class com.jeffers.phonediary.OnboardingRendersTest \
    com.jeffers.phonediary.test/androidx.test.runner.AndroidJUnitRunner
  ```

  Verified both ways: `OK (2 tests)` normally, and a deliberate wrong-string assertion
  failed with "The setup screen did not appear", so the wait is live rather than vacuous.
  Not wired into `tools/check-ux.sh`, which must run without a device.

**Device check performed 2026-11-23** on the Waydroid handset, which is the closest
thing to a child's phone this host has:

1. A fresh family ("Winslow Household") was created the way the portal now does it, and a
   pairing code issued; the code was typed into the setup screen.
2. The phone replaced its setup screen with **"This phone is set up — Recording to Winslow
   Household"**, and it survived a force-stop and relaunch. Nothing crashed.
3. Renaming reached the portal (`devices.nickname`), and re-pairing left **one** device
   row, not a ghost of the old household.

Looking at the resulting screen produced one more finding: the debug/release section
("debug and release build", "divergent device") was the bulk of a parent-facing page.
It is now collapsed behind "Moving to another build, or exporting a backup" on a paired
phone, and stays open during onboarding, where restoring is how a phone moves.

**Size:** S/M.

---

## 23.11 Not doing (and why)

| Item | Class | Why not |
|---|---|---|
| Passkey explanation rewritten for laypeople | WHITE | Two other sign-in methods work; the jargon never blocks. One sentence of help is enough, and it belongs in Phase 7's accessibility pass, not its own work. |
| "Works like a paper notebook" expectations | WHITE | Not a product defect. |
| Per-app graphs on the family page | GREEN-adjacent | The basis problem (Phase 3) must be solved first; a chart of a wrong number is worse than the number. |
| Email invites | Deferred | Code invites (D2) deliver the same outcome with far less machinery. |
| ~~Reloading a POST result re-runs it (a refresh issues a second pairing code)~~ | **Fixed** | `rpc_create_pairing_code_v1` now retires the caller's earlier unspent codes for that family, so the newest code is the only one that can work and a reload cannot leave two live. Retired by moving `expires_at` forward rather than deleting, so `attempts` and `created_at` survive as the record; another parent's code is untouched. `40_pairing_code_supersession.sql` and the first-run copy ("asking for a code again replaces this one") hold the behaviour. |
| Rewriting the disclosure text shorter | Deferred | It is long because transparency is the product's promise. Phase 7 makes it *readable* (size, contrast, spacing, collapsible sections) rather than shorter. |

---

## 23.11a Found after the plan closed (verification of enforcement)

Enforcing a limit was re-tested end to end after the phases shipped, and the chain works:
a 60-second budget applied on the phone (`applied`, acknowledged), the guard showed
"Time's up for Browser — the limit was 1 minute, and you have used 9 minutes", and
`LIMIT_REACHED` arrived on the next sync (`accepted 1 of 1 events`).

The test also exposed a silence the review had missed. Nothing enforced anything while
the accessibility service was off, and the portal said "policy active" — because the only
warning that mentioned accessibility hung off `collection.required`, which a limits-only
policy does not set. The device had reported `accessibility=denied` the entire time.
The device page now says **"These limits are not being enforced"** whenever a policy
carries app budgets and the phone reports the service as unavailable; five view tests pin
it, including the case of a phone that has reported nothing (which is not an accusation).

**The harness that verified this first reported a working limit as broken.** Its first
version slept eight seconds after reopening the browser and then read the database
absolutely: the guard had already blocked (`BlockActivity` resumed, `PD_GUARD: blocking
… used=615s budget=60s`), but the event rides the next sync and an older row satisfied the
absolute count, so a correct product was scored a failure. `tools/check-limit.sh` now
discovers the live device id instead of hard-coding one that dies with `db reset`,
baselines the event count, polls for `BlockActivity`, reads the block screen, and waits for
a *new* row. Re-run: revision 4 adopted in 21 s, blocked at 616 s against a 60 s budget,
screen text verified, `LIMIT_REACHED` rows 1 → 3 — `LIMIT ENFORCEMENT: PASS`.

**A second harness defect, same family as the first.** `check-limit.sh` said "opening
the app so it syncs in the foreground" and then called `am start` in a loop. On an
activity that is *already* foreground, `am start` is a no-op: no resume, no on-resume
sync. Twenty polls proved only that the phone had been left alone — the phone had synced
at 15:33, the policy was published at 15:35, and the revision never arrived, which read
as a broken policy path for twenty minutes. The loop now backgrounds the app before
starting it, and distinguishes the two failures a timeout can mean: exit 3 with "the
phone has not reached the server since <time>" when `last_seen_at` never moves (a sync
failure), exit 2 when it syncs but does not adopt (a policy failure).

Re-run after the fix: revision adopted, guard blocked at 2325 s against a 60 s budget,
`LIMIT_REACHED` 0 → 2, `PD_SYNC: accepted 8 of 8 events` — `LIMIT ENFORCEMENT: PASS`.
The same run also caught the environment: the accessibility service had been switched
off between runs (`enabled_accessibility_services=null`), so nothing was enforcing and
the browser was simply usable. That is the state the portal now names on the device page
instead of showing "policy active".

## 23.11b Verified after the plan closed: screen and unlock events

The changelog claimed these were fixed when the receiver was exported; they had never
been re-verified after a `db reset`, and a fresh check found none. The investigation is
worth keeping because the conclusion was the opposite of the first guess.

A policy that requires nothing collects nothing — correctly. The seeded policies carried
`collection.required = []`, so zero screen events was the gate working, not a bug. With a
policy requiring `usage` and `screen` (revision 8, published through the signing path),
and the accessibility service enabled, the sequence worked end to end:

```
PD_SCREEN: action=android.intent.action.SCREEN_OFF required=[usage, screen] gate=true
PD_SCREEN: queuing SCREEN_OFF
PD_SYNC  : accepted 3 of 3 events
```

`SCREEN_OFF 14:32:49`, `UNLOCK 14:32:53`, `SCREEN_ON 14:32:53` in `device_events`.

The dependency that matters: these broadcasts reach the **runtime** receiver registered by
the accessibility service, and the manifest receiver is refused them. So with the service
off, a diary-only policy is silent — and the device page says so, because
`capabilityWarnings` maps `screen → accessibility`. That path had no tests; it has three
now, including the case where the phone has reported nothing (which is not an accusation).


## 23.11c After the plan closed: from the number to the control

The review's one remaining sentence was that *"is the child home, and how long on TikTok"* was
still two levels down. The first half was answered on the card already (`homeLine`, and
"Most used every …"). The second half — *"then make it stop eating the evening"* — still
needed the parent to find the limits page and the right row.

Each app on a family card now links to its own row on that device's limits page
(`…/policy#app-<package>`), and the row is highlighted on arrival. Both ends derive the
anchor from one shared `fieldKey`, so a link cannot point at a name the form does not use.

**Building it exposed a real gap.** The first attempt landed on a limits page with no
Chrome row at all: usage said *"Chrome 1h 30m"*, and the page was built from the phone's
reported app list, which package visibility on Android hides most of. A link to a row that
does not exist is worse than no link. The page now also offers apps the phone has recorded
time in but never listed, marked *"not in the phone's app list"* — if something spent an
hour on the phone, a parent must be able to put a limit on it. Verified by deep-linking to
Chrome and reading the row, its inputs, and the highlight in the live page.

**Found while checking the same path:** the publish handler (the 400 error path) built its
page from a variable that only existed in the GET handler — a `ReferenceError` waiting for
the first failed publish. Both call sites now fetch it.

## 23.11d After the plan closed: the hour, and the toggle

Two more findings came out of re-running enforcement, and both are the same defect the
review opened with — a promise made without a way to keep it, and nary a word when it is
broken.

**The diary stopped an hour after pairing.** Supabase access tokens last an hour. Pairing
stored a refresh token and nothing ever used it, so every device call turned 401; the
worker classified that as "re-authentication required", which is the honest sentence for
a revoked device and the wrong one for an expired token. The phone still looked paired and
the portal still said "policy active". Found by asking the enforcement harness why the
phone had not adopted a revision and reading Kong's access log: every request 401. The
client now refreshes on a 401, retries once, and writes the new token back. Proven against
the failure, not a fresh pairing: the stuck device went from `last_seen 16:17` (revision 5
unadopted, queue stalled) to `last_seen 16:33`, revision adopted, `accepted 4 of 4 events`.

**Nobody had been told the toggle existed.** The portal had gained "These limits are not
being enforced", but the *phone* — the screen the parent sets up — still claimed "This
phone is set up" with the accessibility service off, where a published budget does
literally nothing. The paired screen now carries the same fact ("Limits cannot stop apps
yet"), one sentence of why, and a button that opens the setting; it clears itself on
resume. Verified both ways on the device: card present with the service off, absent with
it on.

**And the harness had been testing with the guard off.** With the service disabled, "no
block screen after 90 s" was the harness describing its own gap — and the next assertion
("the block screen explains itself") accepted any text, so it read Google's homepage and
passed. One broken precondition, a failure and a pass from the same screen. The service is
now a checked precondition (exit 4, with the adb command in the message) and the block
screen must contain its own sentence. Re-run with the precondition met: revision 7 adopted,
`PD_GUARD: blocking org.lineageos.jelly (used=2549s budget=60s)`, `BlockActivity` resumed,
the screen reading "The limit for today was 1 minute, and you have used 42 minutes", and
`LIMIT_REACHED` 2 → 4 — `LIMIT ENFORCEMENT: PASS`.

### 23.11b Two defects found by a failing gate, not by the review

`todayInLocalZone()` returned `toISOString().slice(0, 10)` — the **UTC** date — whatever
its name said. At 16:02 Pacific that is already tomorrow, so the device page asked for a
day the phone had not reported and printed "No usage reported for today yet" over a day
that had 2h 15m in it. The family card and the device page then disagreed about the same
phone, which is the exact species of contradiction §23.5 exists to remove.

Fixed by taking the date in the **phone's** zone (`devices.timezone`), and by falling back
to the most recent day that has data — labelled ("has not reported since Mon 23 Nov, so
these are that day's numbers") rather than silently presented as today. A phone that has
not synced since its midnight has no "today" to show; an empty table reads as "nothing
happened", which is a stronger and falser claim than yesterday's numbers with a date on
them.

The second: the device page computed `usageOnlyApps` in the view and the route never
passed it, so an app seen only in usage — the app the family card links to, with a "Set a
limit" anchor — had no row and no anchor on the page it linked to. The policy page had
this wired; the device page did not.

## 23.12 Dependencies and order

```
Phase 1 (entry)  ──► Phase 2 (enrollment) ──► Phase 3 (numbers)
        │                    │                      │
        └──────────► Phase 4 (confirmations) ◄──────┘
                             │
                  Phase 5 (screen split) ──► Phase 7 (accessibility)
                             │
                  Phase 6 (CSP)  ──► Phase 8 (regression)
```

Phases 1–4 are the review's RED findings and must land before any feature work: a
product nobody can start is not improved by search filters.

## 23.13 Definition of done for this plan

- A new parent, with only a phone number from another family member and their child's handset in
  front of them, can go from `/start` to a live limit without leaving the product, and
  at every step the screen tells them something true about what just happened.
- The eight RED findings each have a test that fails if the behaviour returns.
- `docs/ux-review-0.2.0.md` re-run in character produces no RED findings.

## 23.13a A gap the duplicates exposed: removing a phone

Testing the re-pairing path on the device showed two rows called "WayDroid arm64 Device"
in one family. Both were legitimate — a reinstall is a new installation and correctly gets
a new install id — but a parent had no way to clear the stale one. The portal had filtered
`enrollment_state = 'revoked'` since the first device list, with a comment explaining that
a revoked phone must not sit beside a live one; nothing ever set that state.

Now `rpc_revoke_device_v1` does: revoked state with who and when, queued and delivered
commands cancelled so a returning handset picks up nothing, row and history retained, and
a typed `REMOVE` confirmation on the device page. Gated by `43_device_revocation.sql`
(twelve assertions, including that a removed phone can no longer ingest events, because
`current_device_id()` only resolves `active` devices) and by four portal e2e assertions,
one of which proves a wrong confirmation changes nothing.

## 23.14 What Phase 1 changed (record)

| Decision | What shipped |
|---|---|
| D1 — family creation lives in the portal | `/start`, reached from `/` whenever the account has no family. The app is untouched. |
| D2 — code invites | **Changed:** token links. The table, the hashing, and both RPCs already existed; a link is also the thing a parent can actually send. |
| D3 — codes stay family-wide | Unchanged, as recommended. |
| D4 — label the usage basis | Phase 3, untouched here. |

The create form is idempotent at the database (`rpc_create_family_v1` returns the
existing family with `created: false` under a per-user advisory lock), so an impatient
double tap cannot make two households. The portal shows a sentence for each outcome,
because "nothing happened" was the original complaint.

**Environment note (cost an hour, worth recording):** `phone-diary-portal.service` is a
systemd user unit on `PORT=8090` with the deployed environment, and `Restart=always` means
it reclaims that port whenever a dev instance exits. Local runs therefore go on `:8091`
and the harnesses take `BASE`:

```bash
PORT=8091 PORTAL_PUBLIC_URL=http://127.0.0.1:8091 ./portal/run.sh
BASE=http://127.0.0.1:8091 bash portal/test/e2e.sh
```

A dev instance that appears to serve old code is usually this: the new process lost the
port to the unit and died with `EADDRINUSE`, while the unit keeps answering.

A second defect surfaced while testing this phase, unrelated to UX: a `SUPABASE_URL`
exported in the shell made `portal/run.sh` serve pages from the local code against the
**hosted** project. Everything rendered; only sign-in failed, with "Email link is
invalid or has expired" — the token was minted locally and verified remotely. `run.sh`
now reads only `PORTAL_SUPABASE_URL`, so an inherited variable cannot point it anywhere.

## 23.15 Re-run against the built product (verification, not narrative)

Walked live on the dev portal (`127.0.0.1:8091`, target `127.0.0.1`) with a brand-new
parent account whose only asset was the URL:

| Original RED finding | Result |
|---|---|
| A parent cannot create a family or get a code | `/start` offered both paths; creating produced family `2ebcc99d…` with the sentence "Your family is set up. The next step is your child's phone." |
| No way to obtain a pairing code | "Get a pairing code" issued `VBEN-7KMN`, told the parent where to type it, and noted that asking again replaces it |
| Setup screen crashed on launch | Fixed earlier (`14741c0`); the enrolled screen renders instead |
| Enrollment was silent | The phone shows "This phone is set up · Recording to <family>" and a child-facing list of what is recorded |
| "20h 7m today" on a new phone | Usage is labelled with its basis (Phase 3) |
| Publish gave no confirmation | The page states what is in force versus what was published, and when the phone last accepted a revision |

Gate at this commit: `tools/check-ux.sh` → **PASS** — 357 pgTAP assertions across 43
files, portal units, portal e2e, first run, home check.

**One thing not exercised, deliberately:** entering a *fresh* code on a phone that is
already enrolled. (It was later approached from the safe side instead: the phone was
returned to setup with the product's own `reset_device` command and then enrolled with a
fresh code — §23.23 — so enrollment is verified end to end without destroying unexported
data.) "Pair this phone again" warns "This forgets what is stored on this
phone… Anything not exported is lost", and that is a data-wiping action on the test
device. It needs the owner's approval, not a test-writer's convenience. Everything on
either side of that single transition was verified: the code is issued by the portal, the
enrolled state renders correctly afterwards, and `InstallId` makes a repeated pairing
adopt the existing device row rather than add a second phone.

## 23.16 What Phase 2 changed (record)

| Review finding | What shipped |
|---|---|
| #2 setup screen crashed | Fixed earlier (`14741c0`); the gate below is what made the crash *reachable*. |
| #3 pairing succeeds silently | The screen is chosen from stored state, and pairing switches to it before the next launch: "This phone is set up. It reports to Jeffers Household." |
| #4 `NOT_FOUND` | `data/ErrorText.kt`: one sentence per `ApiError`, with a test that fails if any output contains a `PT…` code or a screaming-snake constant, or if two errors share a sentence. |
| #10 "already set up" beside a code field | Unreachable: the setup screen is only rendered when no enrollment is stored. |
| #16 naming the phone | Default is `Build.MODEL` ("WayDroid arm64 Device"), not "Android phone"; the confirmation screen renames it through `rpc_rename_device_v1`, and the portal sees the new name. |

Also added, because testing surfaced it: a phone whose family was deleted or reset held a
session that failed every call, and the only way out the app offered was uninstalling —
which erases a diary that may not have been exported. The paired screen now offers
**"Pair this phone again"**, with a confirmation that says what is forgotten.

Idempotency is keyed on `devices.install_id` (partial unique per family, nullable so an
older client still pairs). A second enrollment for the same installation adopts the row,
re-binds it to the new account, and returns `reused: true`.

## 23.17 Operating note found in Phase 3 (not a UX defect)

The portal on this host is also run by a **systemd user unit**
(`phone-diary-portal.service`) from `EnvironmentFile=~/.config/phone-diary/hosted.env`,
with `Restart=always`. It reclaims port 8090 within three seconds of any dev instance
exiting, so a local run against `:8090` intermittently served the *hosted* project and
produced "email link is invalid or has expired" — the local token verified against a
remote stack. Local verification now runs on `:8091` (`PORT=8091 ./run.sh`), and
`run.sh` explains the collision instead of silently losing the port.

## 23.18 Defect found while verifying Phase 2 on the phone

Not a UX finding, and not in any test: **one phone, two households, both enrollments
active.** Seen in the database on this host after re-pairing the Waydroid device:

| device | family | state | fingerprint |
|---|---|---|---|
| 58728351 | Jeffers Household | active | d2:5d:4b:fa… |
| 699c4d64 | The Winslow household | active | 4d:48:54:55… |

Two causes, both in `rpc_enroll_device_v1`:

1. **Adoption was scoped to the enrolling family** (`where d.family_id = v_session.family_id`),
   so the same installation pairing with a new household never found its own row.
2. **`devices.user_id` is globally unique**, so the same account could not create a
   second row either — it failed with a unique violation, which reads to a parent as
   "pairing is broken" rather than "this phone is still somewhere else".

The fix is that a phone belongs to one household at a time: adoption is now global by
`install_id` and **moves** the row (`family_id` updated), so there is no second row to
leave behind and no stale key in a family that no longer has the phone. History does not
move: the events stay recorded against the family that collected them.

Two mistakes made while fixing it, both worth recording:

- The first draft rebuilt the function from `20261123040000`, silently dropping the
  pairing-code normalisation added in `20261123051000`; `35_pairing_code_normalisation`
  caught it immediately. Rebuild a function from its **latest** definition, and let the
  suite prove which one you got.
- An intermediate version revoked the old row instead of moving it, then hit the unique
  `user_id` constraint — checking the constraints before choosing the model would have
  saved a round trip.

Covered by `36_repair_revokes_previous.sql` (9 assertions). The portal also hides
revoked rows from the device list, because a device the family no longer has must not sit
beside a live one.

## 23.19 The silence a parent cannot diagnose (found while verifying location)

Verifying location on the device found no defect in the collector and one in the product.

The chain that produced nothing: the parent set `location` in the policy; the phone had
consent recorded; **the operating system permission was off**. The collector returned
null, correctly and quietly, and no screen anywhere said why. `device_collection_gaps`
already explains the *consent* half ("the family has not agreed to this"), but consent
granted + permission refused is a different silence, and it is the one a real phone hits
after an update, a reset, or a user toggling location off in Settings.

`device_capabilities` has existed since the first migration and had never held a row.
It now does:

- `rpc_report_capabilities_v1` accepts a closed vocabulary
  (`location`, `location_precise`, `usage_access`, `notification_access`,
  `accessibility`) and a closed set of states, upserting one row per capability. An
  invented name is refused rather than stored, because a row nothing can render is the
  same silence in a new place.
- The phone reports on every sync (`CapabilityReporter`), best-effort: a phone that
  cannot report capabilities must still deliver its events.
- The device page turns a denial into a sentence about the setting to change:
  *"This phone cannot collect everything your policy asks for: location — the location
  permission is switched off for this app."* It clears when the phone reports `granted`.

Also found, in the harness rather than the product: the usage assertion summed **every**
`usage_buckets` row and compared that total with the phone's age, while the page it
checked only ever shows today. As seed rows accumulated the comparison drifted and the
check failed intermittently, for a page that was correct. It is scoped to today now.

## 23.20 Configuration defect found while re-running the review — **resolved**

The systemd user unit `phone-diary-portal.service` carries **two** `PORT=` lines
(`8090`, then `8091`) and loads `~/.config/phone-diary/hosted.env`, whose `SUPABASE_URL`
is the hosted project. Running it therefore serves a *local* port against *remote* auth:
pages render, `/health` answers 200, and only sign-in fails — with "Email link is invalid
or has expired", because a token minted by the local stack is verified elsewhere. That is
the same trap `run.sh` was fixed against, in systemd form, and it cost time twice in one
session.

**Fixed, and it was worse than the note said.** The duplicate `PORT=8091` came from a
drop-in (`10-port.conf`), not the unit file, so the *unit* listened on 8091 where nothing
routed — while the Cloudflare tunnel points at **8090**, which a stray dev process held.
`portal.freyajeffers.rocks` was therefore being served from the **local development
database** by a hand-started process, on a commit two revisions behind, and the real
deployment was unreachable. Nothing alerted, because both report `/health` 200.

What the fix settles:

| | Port | Backend | Started by |
|---|---|---|---|
| Deployment | 8090 | hosted (`hosted.env`) | `phone-diary-portal.service` |
| Local testing | 8091 | local stack | `PORT=8091 ./portal/run.sh` |

- The drop-in is gone and the unit carries one `[Service]` with `PORT=8090` and a header
  comment stating which of the two it is.
- `run.sh` **refuses** `PORT=8090` (overridable only with `PORTAL_ALLOW_DEPLOY_PORT=1`),
  will not kill a PID that is the unit's `MainPID`, and drops an inherited
  `PORTAL_PUBLIC_URL` that does not name its own port — the third member of the family
  that produced "email link is invalid or has expired".
- The harnesses (`e2e.sh`, `first-run.sh`, `check-ux.sh`) default to **8091**, so the
  safe target is the default one and a test cannot write to production by omission.

Verified after the change: the unit is active on 8090 against
`raqtetzymzzqskhukgzp.supabase.co` at the current commit, renders `/sign-in` (200, CSRF
present), survives a restart, and the public hostname returns the Cloudflare Access
challenge at the edge. Hosted migration parity holds — 40 local files, 40 matching remote
versions through `20261123062000`. The UX gate passes on 8091: 37 files / 315 pgTAP
assertions, portal e2e, first run.

## 23.21 A limit that fires, and the sentence it fires with

Verifying §23.13's first bullet on the phone — "…to a live limit" — took the last link
that no test had ever exercised: **publish → sync → block**. It works, and verifying it
found two defects that only exist at the moment of enforcement.

**What is now proven on the device.** Revision published for `org.lineageos.jelly` with a
60-second budget; the phone synced and picked it up (`last_policy_revision` matched);
110 seconds of real browser use later the guard logged

    PD_GUARD: blocking org.lineageos.jelly (used=110s budget=60s)

and `BlockActivity` became the resumed screen. Before that, the accessibility service
reported `denied`, so every limit in the product was decorative on this phone: the portal
said "limits in force", the phone could not enforce anything, and nothing said so. The
device page now shows that denial as a sentence about the setting to change (§23.19), and
the capability report is what makes the difference visible.

**Defect 1 — the block screen said "1 minutes", and "you have used 1".** The sentence was
`"The limit for today was $budgetMinutes minutes, and you have used $usedMinutes."` A
child reads that back to a parent verbatim, and a bare "1" after "used" is not a
quantity. `minutesText` and `wholeMinutes` are pure and tested; a partial minute shows as
one, because "you have used 0 minutes" while the app is blocked is a contradiction the
child can see.

**Defect 2 — the parent never learned the limit fired.** The child got a screen and the
diary got nothing: no event was written on a block, so the family page showed a gap and
could not distinguish a working limit from a phone that stopped syncing. `LIMIT_REACHED`
is now part of the closed event vocabulary, written once per minute per package (the guard
sees the same app repeatedly while the block screen is up), carrying the package, the app
label the parent recognises, the budget and the usage. `rpc_activity_v1` includes it in
the timeline and the portal renders it as "Browser · hit today's limit". Both functions
were rebuilt from their live definitions, not retyped — a hand-copied body had already
dropped a normalisation once (§23.18).

Covered by `38_limit_event.sql` (5 assertions: vocabulary, ingest, refusal at the
boundary, timeline inclusion, app label).

**Verified on the phone, 23 Nov, end to end.** Pairing after a `db reset` showed the
recovery screen ("This phone needs setting up again … Nothing is being recorded"), the
pair confirmed with "This phone is set up · Recording to Jeffers Household", a published
60-second limit reached the phone on its next sync, 138 seconds of real browser use
produced `blocking org.lineageos.jelly (used=138s budget=60s)`, the block screen read
"The limit for today was 1 minute, and you have used 2 minutes", and the next sync carried
`LIMIT_REACHED` to the portal, where the diary shows **"Browser hit today's limit"**.

Two traps met while doing it, both already covered by rules elsewhere in this plan:
a **stale portal process** rendered the raw `LIMIT_REACHED` because the label shipped
after it started (the `/health` 200 trap), and the reinstall described above removed the
accessibility grant, which the capability report is the only thing to reveal.

**Operational trap, recorded because it looks like a product bug.** Reinstalling the app
clears the accessibility grant (`enabled_accessibility_services` becomes null) while the
portal keeps saying "limits in force". On the phone, every limit silently stops
enforcing; on the portal, nothing changes. This is exactly the state §23.19's capability
sentence exists to expose — the phone reports `accessibility: denied` on its next sync and
the device page names the setting to change — but until that report lands, the parent's
only clue is that a limit stopped working. Any future "the limit doesn't work" report
should start by checking that capability row, not the policy.

## 23.22 Two pairing defects found while closing this plan — **resolved**

Both were found by probing the deployed form rather than by reading it, which is the
recurring lesson of this document.

**A reloaded code form issued a second live code.** The POST renders its result instead
of redirecting (that is what keeps the code out of the URL and the history), so pressing
refresh re-submitted it. Both codes worked, so the page could show one while the parent
had written down the other, and the one in their notes would "expire" for no visible
reason. `rpc_create_pairing_code_v1` now retires the caller's earlier unspent codes for
that family, by moving `expires_at` forward rather than deleting — `attempts` and
`created_at` survive as the record of what was issued — and only the caller's own codes:
another parent's code is theirs. The panel says so in a sentence.

**A family that already had a phone could never add a second.** The pairing panel was
rendered only when `devices.length === 0`, so the moment a household enrolled one child,
the second child (or a replacement for a phone that was not handed on through restore)
had no path at all. The panel now sits under "Add another phone" on any family, and the
POST shows the code whether or not devices already exist.

| Check | Where |
|---|---|
| one live code per parent after two requests; a spent/retired code refuses with `PT410` | `supabase/tests/40_pairing_code_supersession.sql` (6 assertions) |
| two requests return different codes; exactly one remains live; the page says it replaces | `portal/test/first-run.sh` |
| a family with a device offers "Add another phone" and renders the code | verified by hand over HTTP, 2026-11-23 |

## 23.23 End-to-end acceptance on a real phone

After all eight phases, the parent's whole journey was walked once, by hand, against the
local stack and the Waydroid device (`192.168.240.112:5555`) — not against page copy:

| Step | Observed |
|---|---|
| New account, no family | `/start` with both paths; a family named "Acceptance Household" created |
| Pairing code | rendered grouped, `7-HMG8QPP`, single use |
| Phone, before pairing | reset through the product's own `reset_device` command (typed `RESET`), applied on the next check-in in **4 s**, phone returned to setup |
| Phone, after the code | *"This phone is set up — Waiting for the first sync. Recording to Acceptance Household starts on the next one"* — the family is named on the phone, immediately, which is the whole of `R2` |
| Portal | one device, `WayDroid arm64 Device`, *"0m since this phone was set up just now"* and *"Most used since set-up: Browser 7m"* (`R3`'s basis label), **no duplicate row** |
| Publish a 45-minute limit | *"Saved here as revision 1 … the phone picks it up when it next connects"* with a **not on the phone yet** pill |
| Phone checks in | acknowledgement `applied|1` within 4 s |
| Portal again | *"in force — The phone confirmed these limits just now."* |

Two operating notes this run produced:

- **8080 is not the dev portal.** `phone-diary-portal.service` (systemd, active) serves the
  **hosted** project on 8090; the local dev portal runs on 8091 and `tools/check-ux.sh`
  defaults to it. A test pointed at 8090 signs in against hosted and reports "email link
  is invalid or has expired" — the token was minted locally. This is the same shape of
  failure as the inherited-`SUPABASE_URL` defect in §23.14, reached from the other side.
- **Pairing code display is grouped** (`ABCD-EFGH`) since the accessibility pass, so any
  script that scrapes the code must strip the hyphen; the server normalises it.

## 23.23a Debt taken on to make detekt honest

`performSync` in `sync/SyncWorker.kt` is 216 lines and detekt reports both `LongMethod`
and `CyclomaticComplexMethod` against it. Both findings are correct. It carries a
`@Suppress` with that sentence in the code, because the alternative — extracting steps
blind — would change *when* each side effect happens (inventory upload, capability
report, policy fetch, sync, limit enforcement), and the device tests assert that order.

The refactor is one change on its own: split the pass into named steps that share the
same `api`/`store`/`context`, keep each early return with the refusal it expresses, then
re-run the enforcement walk on the handset that found the "hour after pairing" silence.

**Status: done.** `performSync` is now an orchestrator over
`reportCapabilities` / `uploadInventory` / `rememberCapturePolicy` /
`uploadDeviceInfo` / `appendLocationSample` / `uploadAndApply`, with the refusal
classification (`classifyFailure`) separate from the pass. Each step's body was moved
verbatim; the order — capabilities, inventory, policy, device info, collection, upload,
then apply — is written down where the order now lives, because it is enforced by device
tests rather than by the compiler.

Two suppressions went away (`LongMethod`, `CyclomaticComplexMethod`) and one stayed,
narrowed to the single function that needs it: `TooGenericExceptionCaught` on
`uploadAndApply`, because an unrecognised failure must be logged and retried, and a
narrower catch would let a decode error kill the worker with no evidence. The reason is
in the function's KDoc instead of a bare `@Suppress`.

Verified: detekt 0 weighted issues, ktlint clean, unit tests pass; on the handset a sync
ran the full order (inventory collected and skipped as unchanged, `last_seen` advanced,
policy revision unchanged at 7), and the enforcement walk was re-run.

## 23.24 Residuals from the 0.3.0 re-run

Two YELLOW items survived the review's re-run. Both are copy around the Phase 3 number,
not regressions in it:

| # | Item | Fix |
|---|---|---|
| R1 | Usage can exceed the elapsed window ("1h 21m since this phone was set up an hour ago") | While the basis is `since_pairing`, render a ceiling ("up to …") when measured usage exceeds the window, rather than a figure that reads as a measurement of it. The platform counter and the seeding fix stay exactly as they are. |
| R2 | "since this phone was set up 6 hours ago" doubles up | "2h 15m since set-up (6 hours ago)". |

**Both closed.** The renderer now computes the device's age in minutes and states it at
the same precision as the usage, which removes the doubling and the contradiction at
once: `2h 15m since set-up (6h 2m ago)`. The e2e assertion moved with the copy — it
matches `set[- ]up` rather than one spelling, so the next edit to that sentence does not
break the gate for the wrong reason.

The review's own §6 records the evidence for each closed finding. #3 (silent
enrollment) is closed in code and by `40_pairing_code_supersession.sql`, and the handset
walk that was outstanding has now been done on the Waydroid device at `0.3.0`:

- A wrong code reads *"That code isn't one we know. Check the letters, and ask for a new
  code if it still fails."* — the sentence, not `NOT_FOUND`.
- A correct code replaces the setup screen with *"This phone is set up · Synced just
  now. Recording to Jeffers Household"*, plus the child-facing summary (*"5 time limits ·
  4 notifications today … Your parent sees the same things"*) and the current limits
  (*"Browser — 1 of 1 min left today · Set by your parent, and applied by this phone"*).
- The state survives a force-stop and relaunch.
- Naming the phone on the handset changes what the portal shows: *"Maya phone"* appears
  on the family page and "Android phone" does not.
- The superseded pairing revoked the previous row (`Throwaway phone`, `revoked`) rather
  than leaving two active devices.

One harness note: `adb shell input text` escapes a space as `%s`, not `%20`; an earlier
attempt wrote the literal `s%20` into the name, which is a test artefact, not a product
fault.

## 23.25 A yes that changed nothing, and a screen quoting the wrong day

The child's "ask for more time" path had only ever been tested by inserting a request row
with SQL and approving it in the portal. Pressing the actual button on the handset found
two defects that no amount of page-level testing reaches.

**Defect 1 — the grant was inert precisely when it mattered.** The block screen sent
"Ask for 15 more minutes", the parent approved, the phone applied the command — and the
next launch of the app was blocked again. The guard's arithmetic was
`budget = limit + bonusMinutes * 60`: fifteen minutes added to a day already forty minutes
over leaves `used < budget` false, so the screen returned immediately. A child can only
press that button when they have been blocked, which is to say when they are over, so the
feature could not work in its own use case.

    PD_GUARD: blocking org.lineageos.jelly (used=2641s budget=960s)   ← before the fix

A granted request is a promise of *N minutes from now*, not a top-up to an allowance
already spent. `Allowance` holds both halves of the arithmetic as pure functions, and
`BonusStore` records a floor — usage at the moment of the grant plus the granted minutes —
so the effective budget is `max(limit + bonus, floor)`. A child inside their allowance
still simply gets the extra minutes on top; a child over it gets the minutes they were
promised. Four unit cases pin the distinction, including the one that failed on the phone.

**Verified on the same handset, same policy, same usage:** blocked before the change
(`used=2642s budget=960s`), and after approving a fresh request the browser opened with no
block. That before/after is the proof, because the flat bonus still computes 960s.

**Defect 2 — the block screen quoted the first block's numbers forever.** `BlockActivity`
is `singleInstance` with `CLEAR_TOP`, so a second block arrives through `onNewIntent`,
which reset the ask button and nothing else: the figures were `onCreate` locals. The guard
logged `used=2641s` while the child read *"you have used 1 minute"* — the numbers of the
very first block, re-delivered from the original intent. On a screen whose entire purpose
is telling a child the truth about their own time, that is the worst possible place for a
stale value. The numbers are now activity state, refreshed on every new intent, and
`BlockNumbersRefreshTest` launches the real activity, delivers a second block, and requires
the sentence to change from "1 minute" to "44 minutes" — waiting for it naturally would
mean spending a second allowance in real time.

**Copy, third time in this document:** the ask confirmation said *"A parent will see it on
their phone."* Parents use the portal; the sentence now says the family page.

**Reconfirmed while testing:** reinstalling the app clears the accessibility grant, so every
limit silently stops enforcing until the capability report (or a person) notices. This is
§23.21's trap, met again — evidence that the check belongs at the start of any "the limit
didn't work" investigation.


## 23.11e Verification, 2026-11-23 evening: two runs, one question

The enforcement proof (`tools/check-limit.sh`) was run twice, because the first run
answered a different question than it asked.

**Run 1 — 60 s budget for the browser: blocked, but not at 60 s.** The guard stopped the
app at **3580 s**, and the harness failed on purpose:

```
FAIL  an earlier 'more time' grant raised the budget past the published limit
      this run proved blocking works, not that 60s is honoured
```

That is correct product behaviour, not a defect. `BonusStore` is scoped to the calendar
day, and two `time_requests` were approved today at 20:33 — a parent's yes is still in
force until midnight. A harness that reported PASS here would have been claiming the
limit was honoured while the phone was honouring an exception the parent granted.

**Run 2 — 30 s budget for Calculator, on an app with no grant: exact.** Blocked after
60 s of use against a 30 s budget, with `PD_GUARD: blocking com.android.calculator2
(used=60s budget=30s)`, `BlockActivity` resumed, the block screen reading *"Time's up for
Calculator · This app is not available today · A parent can change this in the family
portal. Emergency calls always work."*, and `LIMIT_REACHED` reaching the diary on the next
sync.

To run that second test at all, the harness had to stop assuming `.MainActivity`: only the
browser happens to use that name, which quietly meant the script could only ever test the
one app that already carried a grant. It now asks the phone
(`cmd package resolve-activity --brief`) for the launch activity, so the limit can be
proved on any installed app.

**Also reconfirmed:** the accessibility grant is cleared by a reinstall. The first run
refused to publish at all — *"the guard's accessibility service is not enabled"* — rather
than testing a limit that could not fire. That refusal is the useful behaviour.
