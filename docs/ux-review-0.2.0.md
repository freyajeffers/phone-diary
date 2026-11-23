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

## 6. Re-run checklist (every release)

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

## 6. Re-run after remediation — 2026-11-23

The same persona, same job, from an empty account, on the local stack (`:8091`) with a
real Waydroid phone. This is the plan's definition of done: no RED findings survive.

| # | Original complaint | Now |
|---|---|---|
| 1 | "Create one from the app… reload this page" | `/start` puts **Start a new family** and **Join a family that already exists** side by side, with buttons. |
| 2 | App closed itself on launch | No crash; the setup screen renders and pairs. |
| 3 | Pairing succeeded silently | The screen changed to "This phone is set up / Waiting for the first sync. Recording to The Winslow household…" within seconds, and still said it after a relaunch. |
| 4 | "NOT_FOUND" | Every registry code has a sentence; unknown codes say the code was not recognised and what to do. |
| 5 | "20h 7m today" on a new phone | "No usage reported today" — true, and the basis is labelled once there is data. |
| 6 | Publish gave no confirmation | "Saved — revision 1. The limit starts the next time this phone checks in…", with a separate line while the phone has not confirmed. |
| 7 | Dead-end cold start | Gone; `/` redirects to `/start`. |

Two things the re-run exposed, both now fixed:

- **The healthy phone never named its family.** "Recording is running. Last synced 8
  minutes ago." — true, and silent about who can see it. The child holding that phone is
  the person who most needs the answer. Fixed in `ea67959`, with three tests.
- **`/assets/portal.css` was `immutable` at an un-fingerprinted URL**, so the new panels
  rendered unstyled in any browser that had visited before. Fixed in `38f5d7e`.

For the next tester, two environment facts that cost time here:

- `:8090` is the systemd unit and points at the **hosted** project; `:8091` is the local
  dev instance. A locally minted magic link fails on `:8090` with "invalid or expired",
  which reads as a broken flow and is not one.
- WorkManager refuses an out-of-schedule force (`Delaying execution … because it is being
  executed before schedule`), so policy acknowledgement cannot be hurried: the job runs on
  its own 15-minute window unless the app is reinstalled or the job is re-enqueued.

---

## 6. Re-run, 2026-11-23 (after remediation)

Same persona, same job, fresh account, against the local portal. Pages 1–4 of the
original findings were the ones that made her stop, so those are the ones re-walked.

| Original RED | Now |
|---|---|
| No way to create a family or get a pairing code | **Gone.** Signing in with a brand-new account lands on `/start`, which asks the question directly: *"Start a new family"* or *"Join a family that already exists"*. Creating one lands on the family with *"Your family is set up. The next step is your child's phone."* and a **Get a pairing code** button. The code appears as `Q4YK-KW6A` with *"Type it on your child's phone … It works once and expires in 15 minutes."* |
| Setup screen crashed on launch | **Gone** (fixed before the review; the re-run app opened to its paired state, family name and last sync on screen). |
| Pairing succeeds silently | **Gone.** The phone's screen after pairing reads *"This phone is set up · Recording to Jeffers Household · Last synced 6 minutes ago"*, and survives a relaunch. |
| `NOT_FOUND` shown to a parent | **Gone.** Pasting a bad invite answers *"That invite was not recognised. Check you pasted all of it, and ask for a new link if it still fails."* |
| "20h 7m today" on a phone set up a minute ago | **Gone.** A phone set up 20 minutes ago reads *"1h 12m reported — this phone was set up 20 minutes ago, so some of that is use from before set-up."* The number is not hidden and not undercounted; it is qualified. |
| Publishing a limit says nothing | **Gone.** Publishing a 45-minute TikTok limit shows *"Saved as revision 1. The limit starts when her phone next connects — usually within 15 minutes"* and, above it, *"not on the phone yet — saved here as revision 1 (sent 3 minutes ago)"*. The stored policy carries `2700` seconds. |
| Cold-start dead end | **Gone** — that page cannot be reached; `/` redirects to `/start`. |

Also confirmed on the re-run: zero inline `style=` attributes in the rendered device
pages, and the limits page now holds apps, minutes, and publish, with capture intervals
behind **Advanced settings**.

**Residual YELLOWs found during the re-run, both addressed here:**

- The publish confirmation and the unacknowledged banner used different words for the
  same state ("Saved — revision 1" beside "Waiting for the phone to confirm"). Both now
  say *saved here* / *not on the phone yet*, so they cannot read as a contradiction.
  The revision number stays — support asks "which one?" — but it no longer leads.
- The policy page's caption explained signing ("Publishing signs the policy on the
  server") to a parent. It now says what happens to her daughter's phone.

**Not re-tested here:** the phone was not re-paired, because re-pairing clears the
device's local store and this host cannot take a verified backup of it first. The
"since set-up" basis was verified with a fresh device row instead, which exercises the
same rendering path.

---

## 6. Re-run after remediation (2026-11-23)

The same persona, walked again against the fixed build. This is §23.13's definition of
done, recorded rather than asserted.

| Finding | Verdict | Evidence |
|---|---|---|
| 1. No way to create a family or get a pairing code | **Fixed** | `/start` offers both paths; the family page issues an 8-character code and an invite link. `portal/test/first-run.sh` walks it over HTTP as a new parent (27 assertions). |
| 2. Setup screen crashed on launch | **Fixed** | `CapturePolicy.retentionFrom` handles Int and String; unit tests cover both; the device launches with zero `FATAL EXCEPTION`. |
| 3. Pairing succeeded silently | **Fixed** | The phone now lands on "This phone is set up for Jeffers Household…" within one interaction, and relaunching keeps it. Verified on the Waydroid device. |
| 4. `NOT_FOUND` shown to a parent | **Fixed** | Entering a bad code on the device reads: "That code isn't one we know. Check the letters, and ask for a new code if it still fails." `ErrorTextTest` fails if any code lacks a distinct sentence or leaks a `PT4xx` value. |
| 5. "20h 7m today" on a phone paired a minute ago | **Fixed** | The card renders "2h 15m since this phone was set up 6 hours ago" — the basis is named. Seeding from platform counters is unchanged, deliberately: the label was the defect. |
| 6. Publishing a limit confirmed nothing | **Fixed** | Publish redirects with the sentence "Saved as revision N. The limit starts when her phone next connects — usually within 15 minutes", and "Nothing changed" when the body is identical. |
| 7. Cold-start dead end | **Fixed** | `/` redirects a familyless account to `/start`; the old sentence is gone from the templates. |
| 13. CSP blocked every inline style | **Fixed** | Zero `style="` occurrences remain in the portal templates; Lighthouse accessibility is 100 on all four portal pages. |

Still open, and honestly so: the YELLOW items are addressed (device details collapsed, capture
intervals moved to `/advanced`, app list search, RESET separated), but they have been checked
by the reviewer rather than by this persona walking them cold a second time.

**What remains believable:** the persona's ranking of her own complaints has not changed —
"is she home, and how long on TikTok" is still two levels down from the family page. The
difference is that she can now reach it at all.
