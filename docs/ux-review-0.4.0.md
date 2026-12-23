# Adversarial UX test 0.4.1 — both sides of the phone

**Date:** 2026-11-24 · **Target:** portal at `127.0.0.1:8091` (local stack) and the app on
the Waydroid handset · **Method:** two personas, one session, then the pragmatism filter.

> The instruction was to test "from the parent and child perspective". The skill says one
> persona per session; that rule exists so a report has a single voice, so this document
> keeps two clearly separated rants and one shared filter. Both personas are the same
> household — the Winslow house — because the product's real failure modes are the places
> where the two sides disagree about what is true.

## The personas

**Doreen Winslow, 61** — parent. Facebook and WhatsApp. Reads with +2.00 drugstore
glasses. Her job: *"Is she home, and how long has she been on that thing — then make it
stop eating the evening."*

**Maddie Winslow, 12** — the child. TikTok, group chats, and a strong sense that being
watched is unfair. Her job: *"Talk to my friends, and know what Mum can actually see —
without her reading everything I say."*

---

## 1. Doreen's review

**Overall: better than last time. I got in, I set a limit, and it told me it worked. Then
it told me three different things about the same phone and I stopped believing it.**

**THE GOOD**
- I clicked the link in my email and it just worked. No password to lose.
- "Start a new family / Join a family that already exists" — finally a page that asks the
  question instead of telling me to go and find an app. I typed a name and had a code in
  ten seconds.
- The code told me what to do with it: *"Type it on your child's phone… It works once and
  expires in 15 minutes."* I did not have to guess.
- After I set thirty minutes, the page said *"Saved as revision 1. The limit starts when
  her phone next connects — usually within 15 minutes."* That is the sentence I wanted
  last time. And when it did not start, the phone page told me why: the accessibility
  service was off, with the exact settings path.

**THE BAD**
- The usage table is a list of robots: `com.jeffers.phonediary`, `com.android.launcher3`,
  `org.lineageos.jelly`. I do not know what any of that is. The child's own phone shows
  "Browser" and "Trebuchet" — why can she read it and I cannot?
- There is a "Category" column with a dash in every row. It has never had anything in it.
- The limit page says three of those apps are *"not in the phone's app list"* — but the
  page before it just showed me their usage. Which is it?
- I reloaded the code page to copy it again and it gave me a **new** code, silently
  cancelling the one I had just read out to my daughter.
- The diary said **"Nothing recorded yet"** directly under two things it had just
  recorded. I thought the page had broken.

**THE UGLY**
- **Maddie asked me for fifteen more minutes.** Her phone told her *"A parent will see it
  on the family page."* I went to the page called **Requests** and it said **"Nothing
  waiting."** I only found her question by accident, further down a different page, under
  a heading about bonus time. If I had not been looking, my daughter would have sat on a
  block screen all evening thinking I had ignored her.
- The phone's own card said *"no limits yet"* while the same page said *"Revision 1 ·
  published a minute ago"*. "No limits" and "I published a limit" cannot both be true.

**VERDICT:** *"It's like a shop where the till says thank you and the receipt is in
Russian. I got what I came for, but I don't trust a word of the paperwork."*

---

## 2. Maddie's review

**Overall: it tells me more than I expected, which is fair. But the one screen that
matters — how much time I have left — is wrong, and being wrong in your own favour still
means you stop believing it.**

**THE GOOD**
- It says what it records, in a list, on the first screen, before I agree. App usage,
  screen on and off, unlocks, installs, notifications — and location or screen text only
  if my mum asks. It also says it cannot record audio or video, read passwords or take
  screenshots.
- After pairing it named the family: *"This phone is set up for The Winslow household."*
  Not "success". It told me who sees it.
- I can see my own list: `05:47 NotiMind Lite`, `23:57 Trebuchet`, `23:55 Browser`. Same
  things my mum sees, in words I understand.
- The block screen explains itself: *"The limit for today was 30 minutes, and you have
  used 118 minutes."* It gives me one button to ask, and one to close.

**THE BAD**
- The setup screen is a wall — about 190 words before the first thing I can touch, with
  words like "foreground", "policy" and "excerpt". I am twelve, not stupid, but I skimmed.
- The box says *"I understand what this phone shares"* — it does not say I am agreeing to
  it being recorded and sent. The bit that explains that is *under* the greyed-out button.
- **"Your limits: NotiMind Lite — 30 of 30 min left today."** Then I opened it and was
  blocked instantly: *"you have used 118 minutes."* So I did not have thirty minutes left,
  I had none. Two screens, same app, opposite stories.
- After Mum gave me fifteen minutes, the card said **"No time left today"** while the app
  was open and working. Also wrong, in the other direction.
- **"1 times a limit was reached."**
- "Turn it on in Settings" and "the guard" — I do not know what a guard is. And the app
  asked *me* to switch on the thing that blocks me; I did, because I want to be treated
  honestly, but that seems like my mum's job.
- It says I can name the phone that "your family will see". So I could call it "old phone"
  and my mum would not know which one. That feels like the app trusting me with something
  it should not.
- I asked for more time, and nothing happened on my screen. I sat there. I closed it and
  opened it again and *then* the time arrived. Nobody told me that was the trick.

**VERDICT:** *"It's honest about spying on me, which I respect. But it cannot count, and
it left me sitting on a wall waiting for someone who had already said yes."*

---

## 3. The pragmatism filter

| # | Complaint | Side | Class | Why |
|---|---|---|---|---|
| 1 | Child's ask invisible on the page called "Requests" | both | **RED** | A positive claim ("Nothing waiting") that is false, on the surface the child's screen names. Any parent would fail here. **Fixed.** |
| 2 | "30 of 30 min left" while blocked at 118 minutes; "No time left" while a granted app is open | child | **RED** | Two screens disagree about the only number the child cares about. **Fixed.** |
| 3 | Diary says "Nothing recorded yet" under recorded entries | parent | **RED** | Reads as a broken page on the product's core screen. **Fixed.** |
| 4 | Parent's usage table is package names | parent | **RED** | The child's list already resolves labels; a 35-year-old has the same complaint. Deferred (see tickets). |
| 5 | Grant does not arrive while the child is on the block screen | child | **RED** | She asked, was told a parent would answer, and the answer sat queued because the block screen never syncs. **Fixed.** |
| 6 | "1 times a limit was reached" / "1 apps opened" | child | **RED** | Copy defect on the receipt the child reads about herself. **Fixed.** |
| 7 | "no limits yet" beside "Revision 1 · published a minute ago" | parent | **RED** | A state contradiction in the header; the label described the device's applied state, not the published one. **Fixed.** |
| 8 | "not in the phone's app list" on apps whose usage is shown one page earlier | parent | YELLOW | True but unexplained; now says "used, not listed" with the reason. **Fixed.** |
| 9 | ~190 words before the first control; "foreground", "policy", "excerpt" | child | YELLOW | Real but the disclosure is the product's promise; shortening it belongs with the a11y pass. |
| 10 | Consent label says "I understand" rather than "I agree to record and share"; explanation sits under a disabled button | child | YELLOW | Would matter more if the child could refuse. |
| 11 | Reloading the code page issues a new code, silently invalidating the old | parent | YELLOW | A GET/POST-result page serving a side effect. |
| 12 | Child can rename the device the parent sees | child | YELLOW | Integrity question for the household, not a defect in the parent's flow. |
| 13 | "switching builds", "the guard", duplicate "Pair this phone again" | child | YELLOW | Developer words on the child's screen. |
| 14 | Empty "Category" column; duplicated publish banner | parent | YELLOW | Noise, no harm. |
| 15 | Child's list rows carry no verb ("Trebuchet 23:57") | child | YELLOW | Ambiguous between "opened" and "still open". |
| 16 | Wants it to work like a paper diary | parent | WHITE | Not a product defect. |
| 17 | Wants her mother to see nothing | child | WHITE | The product's premise; the child's alternative is not a feature. |
| 18 | Show a "waiting for your parent" state on the block screen; explain where the code comes from | child | GREEN | Both are small and turn the worst minutes into a guided flow. |

---

## 4. Tickets

Not filed — that is the owner's call. Order is by damage.

| # | Title | Side | Class | Fix |
|---|---|---|---|---|
| 1 | ~~Usage table shows package ids, not app names~~ **fixed in this pass** | parent | RED | The portal resolves the label the phone already reports and falls back to a readable form of the package ("Jelly"), always printing the full id underneath. |
| 2 | Block screen has no "waiting for a parent" state | child | RED | After a successful ask, say "Asked. This screen closes by itself when your parent answers." — now true, because the screen checks in on resume. |
| 3 | Pairing code is reissued by a page reload | parent | YELLOW | Move code issuance behind an explicit POST and redirect, so a refresh cannot invalidate a code that was just read out. |
| 4 | Consent label should state the agreement, not comprehension | child | YELLOW | "I agree that this phone records what is listed above and shares it with my family." |
| 5 | Child can rename the device its parent sees | child | YELLOW | Keep naming on the parent side, or show "renamed by the child" in the portal. |
| 6 | Setup screen jargon: "guard", "switching builds" | child | YELLOW | "Turn on time limits", "Moving to a new phone". |
| 7 | Empty Category column and duplicated publish confirmation | parent | YELLOW | Remove the column; keep one confirmation. |
| 8 | Diary rows carry no verb | child | YELLOW | "Opened Browser", "Browser closed". |
| 9 | ~~Errors land in three different places: red text under a button, a banner, a silent log~~ **fixed** | both | YELLOW | One rule, written in [docs/18-error-surfacing.md](18-error-surfacing.md) and applied by one shared `PdErrorDialog`: a blocking failure (pairing, recovery or re-pair refused, check-in refused, rename failed) is a dialog with one `ErrorText` sentence and one action; a field mistake stays inline beside the field. |

---

## 5. What was fixed in this pass

| Finding | Change | Verified by |
|---|---|---|
| Ask invisible on Requests | `requestsPage` now renders "Asks waiting for an answer" with Give/No, above the commands | pending ask appears; portal gate |
| Limits card showed allowance, not remaining | `LimitsSection` uses `Allowance.effectiveBudgetSeconds` (bonus + floor) and the same seeded usage source as the guard; `LimitsSummary.rows` takes an explicit budget | 2 new unit tests; card recomputed from the guard's 7134 s |
| "Nothing recorded yet" over entries | empty state only when the timeline is empty; notification note reworded | page text |
| Raw `BOOT` and other enums in the parent diary | `activityLabels` gained `SCREEN_ON/OFF`, `UNLOCK`, `LOCK`, `BOOT`, `APP_FOREGROUND_ENDED` | source + page |
| "no limits yet" vs "Revision 1" | label is now "not applied yet", which is what the column means | source |
| "not in the phone's app list" | "used, not listed" with a title explaining package visibility | source |
| Consent label asked for comprehension, not permission | "I agree that this phone records what is above and shares it with my family" | **verified rendering** on the setup screen of the installed build (`10-child-consent.png`), after checking the API-level string and being caught by a stale APK that still carried the comma |
| "1 times a limit was reached" | explicit singular forms in `CaptureLog.phrase` | 3 new unit tests |
| Grant never reaches a blocked child | `BlockActivity` syncs on resume (throttled 60 s) and re-checks every 20 s while visible, closing itself when the grant lands | **verified end to end** on the handset: blocked at a 0-minute budget, child asked, parent granted 15 min at 05:32:38, command `applied` at 05:33:34 — and the block screen closed itself in that same second with nobody touching the phone, revealing the browser |
| Package ids in the usage and asks tables | Portal resolves the phone's label; falls back to a readable package tail with the id kept visible | Requests page renders "Jelly" for `org.lineageos.jelly` |
| The gate itself ran on the wrong JDK | `check-android.sh` verifies the Java version instead of trusting an inherited `JAVA_HOME` (the profile exports 25, which detekt cannot parse) | "note: … is not 17; using …" then `jdk: …/java-17` |
| Errors were three habits for one event (ticket 9) | `PdErrorDialog` is the one blocking-failure dialog on the pairing/recovery/re-pair screen, the device-settings card and the check-in section; the failure line under the pairing button is gone; Retry is offered only when the `ErrorText` sentence says to try again | `PdErrorDialogTest`: the rule as pure Kotlin (`pairFailure`, `isRetryable`), the dialog rendered for real (sentence on screen, assertive live region, the action clicked), and the four screens' source contracts (a failure is the dialog, a field mistake is the field's supporting text, one declaration) |

**Not a bug, verified and left alone:** the guard card ("Limits cannot stop apps yet"). It
looked stuck because the service was enabled by `adb` while the activity was already
resumed; it re-reads on resume and cleared as soon as the screen was re-entered. Filing it
would have meant "fixing" correct code.

**Not reproducible:** three tabs titled "Error · Phone Diary" from earlier sessions. The
same URL answers 200 on the current build, so they are stale tabs, not a live 500.

---

## 6. Limits of this pass

- The **deployed** host was tested after Access was passed: it runs `ab2c87c` (this
  branch's HEAD), `0.4.1`, against the hosted project — and that is where the worst defect
  of the whole exercise appeared. Sign-in there emailed links to
  `http://127.0.0.1:8090/auth/callback`, because the unit's `PORTAL_PUBLIC_URL` was
  loopback; no parent could have signed in on the public host. Nothing local could show it.
  Fixed in both places (setting and code); see the changelog.
- **Signing in on the deployed host, verified:** Google OAuth completes end to end as
  `freyamaejeffers@gmail.com` (Cloudflare Access → Supabase provider → `/start`). The
  magic-link path does not: the hosted project's built-in SMTP answers
  `email rate limit exceeded`, which the portal used to pass through as a 502 — "Bad
  gateway" at the edge, on a site that was perfectly healthy. It now answers 429 with a
  sentence naming Google as the path that needs no email. Making magic links work there
  needs custom SMTP credentials on the Supabase project, which is an owner action.
- The handset is Waydroid: no GPS, and its `Build.MODEL` is "WayDroid arm64 Device". The
  location and "is she home" flows were therefore not exercised.
- The device clock reads a day ahead of the portal in places; timestamps in this report
  are the phone's.
- One child, one evening, one household. The "asks" flow was exercised once, end to end.
