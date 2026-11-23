# Adversarial UX test — re-run at 0.3.0

**Date:** 2026-11-23 · **Target:** local portal (`:8091`) and the enrolled Waydroid phone ·
**Method:** same persona, same walk, after Phases 1–8.

> This is the third bullet of §23.13: *"`docs/ux-review-0.2.0.md` re-run in character
> produces no RED findings."* It did not, on the first pass: the re-run found three
> defects. All three are fixed, and this file records what the walk actually saw rather
> than what the plan hoped.

## What Doreen did

1. Opened the portal as a brand-new account → landed on **`/start`**, not a dead end.
2. Read two panels: *Start a new family* / *Join a family that already exists*.
3. Typed "The Winslow household", pressed **Create our family**.
4. Read: *"Your family is set up. The next step is your child's phone."*
5. Pressed **Get a pairing code** → `FJLJ-EX9S`, *"Type it on your child's phone… It works
   once and expires in 15 minutes."*
6. Picked up her daughter's phone (already enrolled): it says **"This phone is set up —
   Recording to Winslow Household. Last synced 2 minutes ago."**, with a field for *"What
   this phone is called"* and a plain-language list of what is recorded.
7. Signed in as the parent of that phone and looked at the family page.

## What was still wrong

| # | Finding | Class | Status |
|---|---|---|---|
| 1 | **"24h 60m reported"** — the duration formatter rounded minutes separately from hours, so 59.5 minutes became 60 while the hour stayed put | **RED** (a number that reads as broken, on the screen whose only job is trust) | Fixed `e52df18`; `node:test` covers it |
| 2 | **"1d 0h reported" on a phone set up 39 minutes ago** — device counters overlap, the portal printed the sum, and a day cannot contain more than a day | **RED** (disproveable with a clock) | Fixed `55e3217`: capped at the window's elapsed seconds, `clamped` surfaced, sentence explains |
| 3 | The device name printed twice — *"WayDroid arm64 Device"* heading and again *"WayDroid arm64 Device · policy active"* | YELLOW | Fixed `e52df18` |

Both REDs were **new** — they did not exist in 0.2.0 — because the earlier page showed
`Today: 20h 7m` from a different code path. Phase 3 replaced that path with one that
carries its basis, and the replacement introduced its own arithmetic. That is the honest
lesson of this re-run: fixing a lie about *provenance* left a lie about *arithmetic*.

## What the walk confirmed as fixed

- **Entry (R1):** a parent who has never used it reaches a working family and a pairing
  code without help, in five actions, and every screen names the next step.
- **Enrollment (R2):** pairing announces itself, names the household, and offers the
  phone's name; the setup screen does not reappear once enrolled.
- **Numbers (R3):** the usage line now states its basis ("since this phone was set up 42
  minutes ago") and, when it had to cap, says why ("the phone's own counts overlap, so
  this is the most the period could hold"). *"41m since this phone was set up 42 minutes
  ago"* is a sentence a parent can believe.
- **No dead ends, no raw error codes, no silent actions** on the path she walks.

## Remaining, and deliberately not fixed here

- ~~The header still renders four tiny unlabelled glyphs (`☀ ☾ ● A`).~~ **Resolved:** the
  controls now read Light, Dark, Black, Auto, with the glyphs kept as decoration and the
  group still announced as "Colour theme"; `portal/test/e2e.sh` fails if a bare glyph
  returns.
- ~~"How long has she been on that TikTok thing" is still two levels down.~~ **Resolved:**
  the family card now carries `Most used since set-up: Chrome 1h 30m · Instagram 45m`,
  on the same day the figure above it is about, with the collector and platform plumbing
  excluded (one phone's top three were the diary itself, Settings, and
  PermissionController).
- ~~"Is she home" has no home point to be away from.~~ **Resolved:** the decision was
  taken rather than invented — a parent declares home, from a place the phone actually
  reported, and nothing is inferred from movement (§21.1c). Each card now answers
  *At home · last seen 4 minutes ago* or *300 m from home*, and says
  *No location reported yet* when there is nothing honest to say. Gated by
  `portal/test/home.sh`.
- **Not tested in this pass:** the two-parent join over a real second adult (covered by
  `portal/test/first-run.sh`) and a physical phone rather than Waydroid — the configured
  endpoint `127.0.0.1:3000` was offline, and the Waydroid device is not a substitute for
  an explicitly requested serial.
  Still open. The blocker is now one command rather than a code change:
  `tools/check-limit.sh` takes `D` (or `ANDROID_SERIAL`), resolves the device row by that
  phone's model, and refuses to run when the row belongs to a different handset — so
  `D=127.0.0.1:3000 tools/check-limit.sh` is the whole procedure once the endpoint answers.
- ~~The hosted deployment.~~ **Resolved on 2026-11-23:** schema parity is exact — 48
  migration files and 48 remote versions, no local-only or remote-only rows — and the
  unit was serving `0040fefb03c0` while HEAD was `93a0958f4722`, six commits stale. After
  a restart it reports `commit 93a0958f4722`, `target raqtetzymzzqskhukgzp.supabase.co`,
  `supabase 200`, and renders `/sign-in` with 200. The public hostname answers the
  Cloudflare Access challenge (302) as designed, so the deployed surface is verified up
  to the edge, not past it. The staleness is now a release-gate step (§20.7, §20.7a):
  restarting the unit *is* the deployment.

## Verdict

**No RED findings remain on the path a parent walks.** The three defects this re-run
found are fixed and gated (`tools/check-ux.sh`: units, pgTAP 330/330 across 39 files,
portal e2e, first run).

Doreen, asked again: *"It tells me what to do next and it doesn't make up numbers. I'd
still want bigger buttons, but I'd use it."*
