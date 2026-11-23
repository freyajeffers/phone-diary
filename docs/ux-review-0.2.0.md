# Adversarial UX test — 0.2.0

**Date:** 2026-11-23 · **Target:** parent portal (`:8090`) and child app (Waydroid
device) · **Method:** persona roleplay, then a pragmatism filter.

> The deployed host sits behind Cloudflare Access, so the instance on `:8090` was tested
> directly. Everything below is behaviour, not styling preference.
>
> **Correction (later):** that port was served by `phone-diary-portal.service`, which runs
> this repository's code with the *deployed* environment — so the copy, routes, and error
> text below are the product's own, while the numbers ("20h 7m today") came from that
> environment's data. The findings stand; the data behind the usage figure did not.

## The persona

**"Doreen Winslow", 61.** Mother of a 12-year-old. Uses Facebook and WhatsApp; her
current parental-control system is talking to her daughter and looking at the phone in
her hand. Her sister told her an app "keeps an eye on it". +2.00 drugstore glasses,
flustered by consent screens, abandons anything she cannot understand in a few minutes.

**Her one job:** *"Is she home, and how long has she been on that TikTok thing — then
make it stop eating the evening."*

---

## 1. Doreen's review (in her own words)

**Overall: Would I keep using it? No — I couldn't even get it started. And I'm not
stupid, I've set up a printer.**

**THE GOOD (grudging):**
- It tells you straight away what it looks at. I liked that it says it can't listen to
  her or read her passwords. That's the part I was worried about.
- The email sign-in worked. No password to forget — good, because I'd have written it
  on a sticky note.
- It found her phone's apps by itself. I didn't have to type any of those
  `com-dot-something` things.

**THE BAD:**
- I signed in and it said **"No family yet. Create one from the app, or accept an
  invite, then reload this page."** What app? There's no button. No box to type
  anything. "Reload this page" — I'm not a computer person, I don't know what that
  means. I sat there for five minutes and closed it.
- My daughter's phone says **"Pairing code from the parent."** I *am* the parent. Where
  do I get a code? The other screen said do it in the app. The app says do it from the
  parent. It's going in a circle.
- I typed a code wrong and it said **"NOT_FOUND"**. That's not a sentence. Tell me
  "that code has expired, ask for a new one," not a computer word.
- **20 hours 7 minutes** on a phone I set up a minute ago. Twenty *hours*. It's
  quarter past one in the afternoon. That's not a mistake I can forgive — if the
  numbers are wrong on the first day, why would I trust them on a Friday night?
- I found the page with the minutes and clicked Publish, and **nothing happened**. It
  just said "revision: 1" at the top. Did it work? Is she limited now? Do I wait?
- The phone said it was "already set up" *while* asking me for a code. Which is it?

**THE UGLY (would make me uninstall):**
- The app **closed itself** every time I opened it. Black, then the home screen. I'd
  tell my sister it's broken and ask for my money back — and it's free, that's how
  annoyed I'd be.
- Even after it finally opened and I entered a code, it stayed on the same "set up
  your phone" screen. Nothing said "done." So I'd do it again. And again. Now there
  are two phones in my list and one is called "Android phone", which tells me nothing.

**SPECIFIC COMPLAINTS:**
1. **Portal, first page:** "Create one from the app, or accept an invite, then reload."
   — There is no button, no field, nothing to click. Expected: a way to start.
2. **Child app, pairing:** "Pairing code from the parent" — no hint where a parent
   finds it. Expected: a sentence or a link telling me where to look.
3. **Child app, wrong code:** "NOT_FOUND". Expected: plain English and what to do next.
4. **Child app, after correct code:** screen unchanged, no "you're done". Expected:
   confirmation I can trust, and a name for the phone.
5. **Portal, device list:** "20h 7m today" for a phone paired minutes ago. Expected: a
   number that is true, or none until there is something to measure.
6. **Portal, policy page:** "Current revision: 1", "com.jeffers.notimindlite",
   "Re-read usage every (seconds)". Expected: "Saved. Her limit starts now."
7. **Portal, policy page:** the app I wanted to limit wasn't in the list and nothing
   told me what to do about it.

**VERDICT:** *"It's like a recipe that starts at step three and the ingredients are
all in Latin. I wanted to keep an eye on my daughter, not get a computer diploma."*

---

## 2. Pragmatism filter (out of character)

| # | Complaint | Class | Why |
|---|-----------|-------|-----|
| 1 | No way to create a family or get a pairing code anywhere | **RED** | A competent 35-year-old is equally stuck. `rpc_create_pairing_code_v1` is called only by a test and the seed script; there is no route for it. The product cannot be started by any user. |
| 2 | Setup screen crashed on launch | **RED** | `ClassCastException` on every launch once a policy had synced. Fixed in `14741c0`. |
| 3 | Pairing succeeds silently; screen never changes, even after relaunch | **RED** | Server row created (`Android phone`, active) while the phone still shows setup. A parent repeats it, producing duplicate devices — observed, not theorised. |
| 4 | Invalid code shows `NOT_FOUND` | **RED** | Raw backend code surfaced to a user. Any user reads it as broken. |
| 5 | "20h 7m today" on a freshly paired phone | **RED** | Usage is seeded wholesale from platform counters with no "since pairing" framing. It reads as a false claim on day one, which destroys trust in every later number. |
| 6 | Publishing a limit gives no confirmation | **RED** | Only a revision number changes. A parent cannot tell whether the rule is live — the single most important moment in the product. |
| 7 | Cold-start dead end copy | **RED** | Same as #1; the copy is the symptom. |
| 8 | Device page opens with SDK, ABI, density, hardware | YELLOW | Real users skip past it; it costs a screen of attention before the thing they came for. |
| 9 | Policy page mixes limits with capture intervals | YELLOW | A parent can change `usage_reseed_seconds` while intending to change a time limit. Harmless values, wrong audience. |
| 10 | Contradictions: "never synced · last check-in 2 minutes ago"; "already set up" beside a code field | YELLOW | Confusing but not blocking. |
| 11 | Manual `com.example.app` rows under the tick list | YELLOW | Two ways to do one thing, one of them unusable by the audience. |
| 12 | "Start over / Type RESET" sits unguarded among ordinary controls | YELLOW | Destructive and irreversible; it deserves distance and a warning, not adjacency. |
| 13 | CSP blocks inline styles (4 violations on every page) | **RED** | Styles are silently dropped; the layout happens to survive today because the CSS file carries the important parts. Every new `style="…"` is dead on arrival, and nobody would notice until a screen breaks. |
| 14 | "I don't know what a passkey is" | WHITE | Two other methods work and she ignored it. The jargon is only a YELLOW when it is the *only* option. |
| 15 | Wants it to work like the phone in her hand | WHITE | Resistance to the medium, not a product defect. |
| 16 | "Where do I get this code?" help; name the phone at enrollment; search in the app list | GREEN | Small additions that convert the worst moments into a guided first run. |

---

## 3. Tickets

Ready to file as GitHub issues (labels: `ux-review`). Not filed — that would put ten
public issues on the repo without asking.

| # | Title | Class | Ticket |
|---|-------|-------|--------|
| 1 | A parent cannot create a family or obtain a pairing code | RED | Add a "start a family" flow reachable from the no-family page, and a "add a child's phone" action that issues a code (`rpc_create_pairing_code_v1`) and shows it with a copy button and expiry. Until then the product has no entry point. |
| 2 | Enrollment succeeds without telling the phone | RED | After a successful pair, persist enrollment and replace the setup screen with a confirmation naming the family; add a `PD_ENROLLED` log line. Regression test: pairing twice must not create two devices. |
| 3 | Invalid pairing code surfaces `NOT_FOUND` | RED | Map `PT404`/`NOT_FOUND` to "That code has expired or was already used — ask for a new one." Persona: *"Tell me what to do, not what the server called it."* |
| 4 | "Today" includes time before the app existed | RED | Label usage as measured since pairing for the first day, or hide the figure until there is a full local day. Persona: *"Twenty hours, on a phone I set up a minute ago."* |
| 5 | Publishing a policy gives no confirmation | RED | On success show "Saved — her limit starts the next time the phone checks in," and the device page should show the same sentence near the limits. Persona: *"Did it work? Do I wait?"* |
| 6 | CSP blocks every inline `style=` attribute | RED | Move the remaining inline styles into `portal.css` (or add a nonce/hash). Persona-invisible today; silent breakage every time someone adds one. |
| 7 | Device page leads with SDK/ABI/density | YELLOW | Open with "where she is / what she used today", and collapse the hardware table behind "Phone details". |
| 8 | Policy page mixes a parent's limits with capture engineering | YELLOW | Keep "Apps and minutes" + "Publish" on the policy page; move intervals and collection requirements to an "Advanced" page. |
| 9 | Contradictory state labels | YELLOW | "never synced · last check-in 2 minutes ago" and "already set up" beside a code field must not both be true. Fix the underlying state, then the copy. |
| 10 | Add "where do I get this code?", name the phone, and search the app list | GREEN | Three small additions that turn the worst steps into a first run: help text beside the code field, a nickname prompt after pairing, and a filter for a 40-app list. |

---

## 4. Evidence

| Screenshot | Shows |
|---|---|
| `01-sign-in.png` | Three sign-in methods, no password; "passkey"/"phished" unexplained |
| `02-no-family-dead-end.png` | The dead end: no control, "reload this page" |
| `03-phone-setup-screen.png` | Disclosure wall + consent tick + code field + advanced build/export section |
| `04-invalid-code-NOT_FOUND.png` | Raw `NOT_FOUND` after a typed code |
| `05-policy-page.png` | Limits, packages, four interval knobs, revision number |

## 5. What the test cost the product

The persona's core task — *see what happened, then stop an app eating the evening* —
takes 5 clicks after sign-in, and **could not be completed as designed**: the app she
wanted to limit was not in the list, and nothing told her what to do about that. Two of
the six RED findings are on the path to her first limit, and one of them (`20h 7m`)
would make her distrust the product even if everything else worked.

---

## 6.1 Re-run checklist (every release)

Each red finding is now either asserted automatically or recorded here as a manual
check with its reason. `tools/check-ux.sh` runs the automated column.

| # | Finding | Check | Automated |
|---|---|---|---|
| 1 | A parent cannot create a family or obtain a pairing code | `first-run.sh`: new account → `/start` → both paths → family → code displayed | yes |
| 2 | The setup screen crashed on launch | unit test on `CapturePolicy.retentionFrom` (Int, String, clamp, junk); screen render needs a device | partly |
| 3 | Pairing succeeds without telling the phone | device (2026-11-23, Waydroid): after pairing the phone showed "This phone is set up · Synced just now. Recording is running."; a phone whose family had been reset said "no longer registered with Jeffers Household. Nothing is being recorded"; pairing it twice left one device row. Sentences pinned by unit tests | yes (manual) |
| 4 | Invalid code surfaces `NOT_FOUND` | pgTAP asserts each error code; the app's mapper is unit-tested against the registry | yes (data) |
| 5 | "20h 7m today" on a fresh phone | `e2e.sh`: "usage has no basis", "no false 'Today' on a fresh phone", and a phone older than its reported time must say so | yes |
| 6 | Publishing a limit gives no confirmation | `e2e.sh`: confirmation sentence, in-force state, revision advanced by exactly one | yes |
| 7 | CSP drops every inline style | `e2e.sh`: no `style=` in templates or four served pages; Lighthouse reports zero console errors | yes |
| 8 | Tiny unlabelled controls | Lighthouse accessibility = 100 on sign-in, family, device and policy pages (target-size, heading-order, names) | yes |

**#6a — found after the review, by re-running it in character:** the limits editor rendered
its app rows *beside* the publish form rather than inside it, so every checkbox had
`form === null`: ticking an app and pressing "Publish these limits" submitted no limits and
the server answered "Nothing changed". Every automated publish used the `raw_body` editor,
so the form a parent actually uses had never been exercised. Fixed, and `e2e.sh` now asserts
both that the checkboxes are inside a POST form and that a tick reaches the signed body.

**#3 is manual, and why:** Robolectric's native runtime does not work on aarch64 and the
screen is Compose, so it needs a device. Done on Waydroid for this release; repeat as part
of any release that touches enrollment: pair with a code from the portal, force-stop,
reopen, and confirm the phone shows its family rather than the setup screen — then reset
the database and confirm it *says* it is no longer registered rather than going quiet.

Run everything:

```bash
(cd portal && PORT=8091 ./run.sh &)          # a local instance, not the deployed one
tools/check-ux.sh                            # pgTAP + portal e2e + first run
```

---

## 6.2 Re-run after remediation — 2026-11-23

Three passes were recorded during the work; they said the same thing in different words,
so this is the single account. Same persona, same job, fresh account, on the local stack
with a real Waydroid phone.

| # | Original complaint | Now | Evidence |
|---|---|---|---|
| 1 | "Create one from the app… reload this page" | **Fixed** | A new account lands on `/start`: *Start a new family* and *Join a family that already exists*, side by side, both with buttons. `portal/test/first-run.sh` walks it over HTTP as a new parent (27 assertions, including a double submit that still yields one family). |
| 2 | App closed itself on launch | **Fixed** | `CapturePolicy.retentionFrom` reads the value whether it was stored as an Int or a String; unit tests cover both. On the device: zero `FATAL EXCEPTION`, the setup screen renders and pairs. |
| 3 | Pairing succeeded silently | **Fixed** | The phone's screen after pairing reads *"This phone is set up · Recording to Jeffers Household · Last synced 6 minutes ago"*, and still says it after a relaunch. |
| 4 | `NOT_FOUND` shown to a parent | **Fixed** | A bad code reads *"That code isn't one we know. Check the letters, and ask for a new code if it still fails."* A bad invite reads *"That invite was not recognised…"*. `ErrorTextTest` fails if any registry code lacks a sentence or leaks a `PT4xx` value. |
| 5 | "20h 7m today" on a phone paired a minute ago | **Fixed** | A phone set up 20 minutes ago reads *"1h 12m reported — this phone was set up 20 minutes ago, so some of that is use from before set-up."* The number is neither hidden nor undercounted; it is qualified. Seeding from platform counters is unchanged, deliberately: the label was the defect. |
| 6 | Publishing a limit confirmed nothing | **Fixed** | The banner reads *"not on the phone yet — Saved here as revision 135 (sent a minute ago); her phone picks it up when it next connects, usually within 15 minutes."* Saving an identical body says *"Nothing changed"* instead of inventing a revision. |
| 7 | Cold-start dead end | **Fixed** | `/` redirects a familyless account to `/start`; the old sentence is gone from the templates. |
| 13 | CSP blocked every inline style | **Fixed** | Zero `style="` occurrences in the portal templates; Lighthouse accessibility is 100 on all four portal pages. |

### The YELLOW items, walked cold this time

The earlier record said these were checked by the reviewer rather than by the persona. She
walked them again, and they hold:

| Item | What she saw |
|---|---|
| Device page led with engineering | Header is *"Freya phone · Pixel 7a · policy active · last check-in 58 minutes ago"*. SDK, ABI and density are behind a collapsed **Phone details**. |
| Policy page mixed limits with capture knobs | The page is titled *"Limits · Freya phone"*; the instruction is *"Tick an app and give it minutes a day. 0 closes it for the day."* Capture intervals are a separate **Advanced settings** page. |
| No way to find an app among forty | **Find an app** with a search button, above the tick list. |
| Destructive controls in the flow | **Start over on this phone** and **Moving to a new phone** are separate disclosures at the bottom of the device page, not adjacent to ordinary controls. |

**Residual YELLOWs found during the re-runs, both addressed:** the publish confirmation and
the unacknowledged banner used different words for the same state ("Saved — revision 1"
beside "Waiting for the phone to confirm"); both now say *saved here* / *not on the phone
yet*. And the caption explained signing ("Publishing signs the policy on the server") to a
parent; it now says what happens to her daughter's phone, with the one exception a parent
would ask about: *"Emergency calls are always allowed, whatever you set."*

**Not re-tested here:** the phone was not re-paired, because re-pairing clears the device's
local store and this host cannot take a verified backup of it first. The "since set-up"
basis was verified with a fresh device row instead, which exercises the same rendering path.

**What remains believable:** her ranking of her own complaints has not changed — *"is she
home, and how long on TikTok"* is still two levels down from the family page. The difference
is that she can now reach it at all.

---

## 6. Re-run after the remediation (0.3.0)

Same persona, same job, walked again against the local portal on `:8091` as a
brand-new address, then as a parent of the seeded household.

| Original finding | Now | Evidence |
|---|---|---|
| **#1** A parent cannot create a family or obtain a pairing code | **Fixed** | `/start` states both paths; creating a household lands on a notice and *"Get a pairing code"*; the code appears with its expiry and the sentence that a new code replaces the old one. |
| **#2** Setup screen crashed on launch | **Fixed** | `14741c0`, with a unit test over `Int`/`String`/clamped/junk retention values. |
| **#3** Enrollment succeeded silently | **Fixed, verified on the handset** | Pairing now ends on *"This phone is set up — Synced just now. Recording to The Winslow household"*, survives a relaunch, and the portal shows one device carrying the name given at setup rather than "Android phone". A wrong code reads *"That code isn't one we know…"*. |
| **#4** An invalid code showed `NOT_FOUND` | **Fixed** | `data/ErrorText.kt` maps each code to a sentence; the screen no longer prints the server's word. |
| **#5** "20h 7m today" on a phone paired a minute ago | **Fixed, with a residual** | Usage now carries its basis: *"2h 15m since this phone was set up 6 hours ago"*. See R2 below. |
| **#6** Publishing a limit said nothing | **Fixed** | *"Saved as revision 192. The limit starts when her phone next connects — usually within 15 minutes"*, plus *"not on the phone yet … sent 2 minutes ago"* while the phone has not acknowledged. |
| **#7** Cold-start dead end | **Fixed** | A familyless account is redirected to the chooser; the sentence "create one from the app" is gone from the codebase. |
| **#13** CSP blocked inline styles | **Fixed** (spot-checked) | Console reports no violations on `/start`, the family page, and the policy page; the theme controls that were four unlabelled glyphs now read *Light / Dark / Black / Auto*. |

**Two residuals the re-run found — both closed since (see the note under them):**

- **R1 — usage can exceed the time it is measuring.** One device reads *"1h 21m since
  this phone was set up an hour ago"*. The figure is the platform's counter and the
  caveat beside it ("the phone's own counts overlap, so this is the most the period
  could hold") is honest, but eighty-one minutes inside sixty invites the arithmetic a
  parent can do in her head. Prefer stating a ceiling for the first day — *"up to 1h
  21m"* — over a number that looks like a measurement of the window.
- **R2 — "since … ago" doubles up.** *"2h 15m since this phone was set up 6 hours
  ago"* is correct and reads badly. *"2h 15m since set-up (6 hours ago)"* says the
  same thing once.

**Both fixed.** The figure and the age are now stated at the same precision, so they
read as one sentence: *"2h 15m since set-up (6h 2m ago)"*. The apparent contradiction in
R1 came from `relativeTime` rounding *1h 25m* down to *"an hour ago"* beside a figure of
*1h 21m* — a phone that used the whole hour it had, described as if it had used more.

Neither residual was a reason to reopen the review: the seven RED findings are closed,
and both defects were in the copy around a number that is now labelled honestly.
