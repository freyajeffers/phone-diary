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
eight RED findings sit on the path from the front door to her first limit — two of them
(#1 and #7) are the same missing door — and one of them (`20h 7m`)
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

## 6.2 Re-run after remediation (0.3.0)

Four passes were recorded while the work happened; they said the same thing in different
words, so this is the single account. Same persona, same job, walked on the local portal
(`:8091`) as a brand-new address and then as a parent of the seeded household, with a real
Waydroid handset for the phone half.

| # | Original complaint | Now | Evidence |
|---|---|---|---|
| 1 | "Create one from the app… reload this page" | **Fixed** | A new account lands on `/start`: *Start a new family* and *Join a family that already exists*, side by side. Creating one lands on a notice and *Get a pairing code*; joining works from a link that survives the sign-in wall. `portal/test/first-run.sh` walks the whole path over HTTP (27 assertions, including a double submit that still yields one family, and two parents in one household). |
| 2 | App closed itself on launch | **Fixed** (`14741c0`) | `CapturePolicy.retentionFrom` reads the value whether stored as an Int or a String, with unit tests for both, the clamp, and junk. On the handset: zero `FATAL EXCEPTION`, the setup screen renders and pairs. |
| 3 | Pairing succeeded silently | **Fixed, verified on the handset** | After pairing the phone reads *"This phone is set up · Synced just now. Recording to The Winslow household"*, and still says it after a relaunch. A forced sign-out erases the enrollment and shows the pairing screen instead of going quiet. Pairing twice leaves one device row. The name given at setup is what the portal shows, not "Android phone". |
| 4 | An invalid code showed `NOT_FOUND` | **Fixed** | *"That code isn't one we know. Check the letters, and ask for a new code if it still fails."* `ErrorTextTest` fails if any registry code lacks a sentence or leaks a `PT4xx` value. Bad invites read the same way. |
| 5 | "20h 7m today" on a phone paired a minute ago | **Fixed, with a residual now closed** | Usage carries its basis: *"2h 15m since set-up (6h 2m ago)"*, or *"1h 12m reported — this phone was set up 20 minutes ago, so some of that is use from before set-up."* Seeding from platform counters is deliberately unchanged: the label was the defect, not the seed. |
| 6 | Publishing a limit said nothing | **Fixed** | *"Saved as revision 192. The limit starts when her phone next connects — usually within 15 minutes"*, plus *"not on the phone yet … sent 2 minutes ago"* while the phone has not acknowledged. An identical body says *"Nothing changed"* rather than inventing a revision. |
| 7 | Cold-start dead end | **Fixed** | A familyless account is redirected to the chooser; the sentence "create one from the app" is gone from the templates. |
| 13 | CSP blocked every inline style | **Fixed** | Zero `style="` occurrences in the portal templates; no console violations on `/start`, the family page, or the policy page. Lighthouse accessibility is 100 on all four portal pages, and the theme controls that were four unlabelled glyphs now read *Light / Dark / Black / Auto*. |

### Found by the re-run, not by the original

**#6a — the limits editor was outside its own form.** The app rows rendered *beside* the
publish form rather than inside it, so every checkbox had `form === null`: ticking an app
and pressing "Publish these limits" submitted no limits, and the server answered "Nothing
changed". Every automated publish used the `raw_body` editor, so the form a parent actually
uses had never been exercised — the two defects hid each other. Fixed; `e2e.sh` now asserts
that the checkboxes are inside a POST form *and* that a tick reaches the signed body.

**R1 — usage looked like a measurement larger than its window.** One device read *"1h 21m
since this phone was set up an hour ago"*: the platform counter includes use from before
setup, and `relativeTime` rounded *1h 25m* down to *"an hour ago"*, so a phone that used the
whole hour it had was described as having used more than existed. Both now print at the
same precision.

**R2 — "since … ago" doubled up.** *"2h 15m since this phone was set up 6 hours ago"* was
correct and read badly. Now *"2h 15m since set-up (6h 2m ago)"* — the same thing once.

### The YELLOW items, walked cold this time

The earlier record said these were checked by the reviewer rather than by the persona. She
walked them again, and they hold:

| Item | What she saw |
|---|---|
| Device page led with engineering | Header is *"Freya phone · Pixel 7a · policy active · last check-in 58 minutes ago"*. SDK, ABI and density are behind a collapsed **Phone details**. |
| Policy page mixed limits with capture knobs | The page is titled *"Limits · Freya phone"*; the instruction is *"Tick an app and give it minutes a day. 0 closes it for the day."* Capture intervals are a separate **Advanced settings** page. |
| No way to find an app among forty | **Find an app** with a search button, above the tick list. |
| Destructive controls in the flow | **Start over on this phone** and **Moving to a new phone** are separate disclosures at the bottom of the device page, not adjacent to ordinary controls. |

Two residual YELLOWs found here, both addressed: the publish confirmation and the
unacknowledged banner used different words for one state ("Saved — revision 1" beside
"Waiting for the phone to confirm"), and both now say *saved here* / *not on the phone
yet*; and the caption explained signing to a parent ("Publishing signs the policy on the
server"), where it now says what happens to her daughter's phone, with the exception a
parent would ask about — *"Emergency calls are always allowed, whatever you set."*

### What this re-run did not cover

- **The phone was not re-paired for #5.** Re-pairing clears the device's local store and
  this host cannot take a verified backup of it first. The "since set-up" basis was
  verified with a fresh device row instead, which exercises the same rendering path.
- **#3's device half was a manual check — done on 0.3.0.** With Robolectric's native
  runtime unavailable on aarch64, the Compose screen needs a handset. Walked on the
  Waydroid phone against the local stack: after a database reset it said *"This phone is
  no longer registered with Jeffers Household. Nothing is being recorded. Pair it
  again"*; pairing with a code taken from the portal (a parent would ask the page for it)
  produced *"This phone is set up for Jeffers Household"*; force-stop and relaunch kept
  it enrolled, with no setup screen; the server row carried an install id. Repeat for any
  release that touches enrollment.

  The walk found two things the plan had not:

  1. **The device page still said "Today".** The family card gained its basis in §23.5,
     but the page a parent lands on after clicking it kept a hardcoded heading, so a
     phone paired four minutes earlier read *"Today: 14h 34m"* — complaint #5, in the one
     place it survived. It now says *"Since this phone was set up · Set up 4m ago"* with
     the reason the figure exceeds the phone's age.
  2. **The phone told the child nothing was being recorded**, while the parent's page
     showed that phone's usage totals — seeded from Android's counters at pairing. The
     transparency screen was the one lying. It now says only app usage totals have been
     reported, and that nothing else is recorded until the family chooses.
- **The deployed host was not driven by the persona.** `portal.freyajeffers.rocks` sits
  behind Cloudflare Access; the walkthrough ran against the local portal on `:8091`.

**What remains believable:** her ranking of her own complaints has not changed — *"is she
home, and how long on TikTok"* is still two levels down from the family page. The
difference is that she can now reach it at all.

Run everything:

```bash
(cd portal && PORT=8091 ./run.sh &)          # a local instance, not the deployed one
tools/check-ux.sh                            # pgTAP + portal e2e + first run
```

## 7. The child's screen — first pass (0.4.2)

Every review so far was the parent's. The promise this product makes is also the
child's — *"the child can see what is recorded"* — so the same persona method was turned
on the phone a 12-year-old holds, on a handset that had been deregistered by a `db reset`.

**What it said, on one screen:**

> **This phone needs setting up again.** This phone is no longer registered with Jeffers
> Household. **Nothing is being recorded.** Pair it again to start over.
>
> **Your limits.** Browser — 1 of 1 min left today. *Set by your parent, and applied by
> this phone.*
>
> **What this phone has recorded.** 132 apps opened · 34 time limits · 4 notifications ·
> 3 phone restarts · 3 phone screen on and off today. Your parent sees the same things.

**The finding:** "Nothing is being recorded" sat three lines above a diary of today and
a limit described as applied. A child reads that as the app lying — in the one screen
whose whole purpose is that it does not. Three different facts were being expressed with
one word: nothing is *sent*, the phone keeps *recording* locally (when the guard is on),
and rules already downloaded may still *apply* (only while the guard is on).

**Fixed, all three sentences:**

- The banner now says what stopped: *"…so nothing new is being sent to them. What it has
  already recorded stays here. Pair it again to reconnect."* It deliberately makes no
  claim about enforcement — the screen already carries *"Limits cannot stop apps yet"*
  when the accessibility service is off, and two banners disagreeing is how the original
  defect started.
- The limits caption lost *"and applied by this phone"* for the same reason; it now says
  *"Set by your parent."*
- `"34 time limits"` became `"34 times a limit was reached"`, which is what the count is.

**Checked against the device, not the string:** the guard was off and the phone
unregistered, so enforcement genuinely was not happening — which is exactly the state
that made the old banner false and the new one true. The unit test that had pinned
"Nothing is being recorded" was rewritten to assert the opposite, including that no
enforcement is claimed.
