# Security policy

Phone Diary is parental-control software: it runs on a child's phone with an
Accessibility service, a Device Owner path, and a diary of what the phone did. A
vulnerability here is not only a data breach. It is a child who can quietly switch
off the thing that keeps them safe, a parent who can read another family's diary, or
a phone that reports a lock screen it does not have.

This file says what counts, how to report it privately, and what happens next. The
adversary-first view — six trust boundaries, six adversaries, four STRIDE tiers, and
a bypass table that names what this build does **not** defend — is
[docs/15-threat-model.md](docs/15-threat-model.md) (§25). Read §25.6 before deciding
that a fresh bypass is new; if it is already listed there with a `ships today: no`
or a known residual risk, say so in your report and we will still take it.

## Supported versions

| Version | Supported |
| --- | --- |
| newest published `versionName` on the F-Droid repository | yes — fixes ship as a new build |
| the release before it | yes — as an upgrade, not a backport |
| older builds | no — upgrade; the app self-updates and F-Droid republishes within hours of a tag |

There are no long-term-support branches. `versionCode` is `YYYYMMDDNN` and strictly
increasing ([§20.5](docs/08-release-engineering.md)), so a fix is always a *higher*
code than the build it replaces, never a downgrade.

## What is a vulnerability

- **Enforcement bypass.** Recording, limits, bedtime, blocking, pause, or quarantine
  stopped without the parent's signed policy — including through the Accessibility
  service, a reboot, a second user profile, a work profile, an app clone, or the
  Device Owner path.
- **Tenant isolation.** A parent, co-parent, or device reading or writing another
  family's rows: an RLS hole, a `security definer` function that forgets to re-check
  membership, a signed URL that outlives its authorisation, an RPC reachable by
  `anon`.
- **Diary disclosure.** Any path that returns diary content, screen text, location,
  media, or a backup without the `READ_SENSITIVE_DATA` audit row that is supposed to
  precede it ([§17](docs/06-security-and-integrity.md)).
- **Cryptography and attestation.** A forged or replayed policy signature, a broken
  Ed25519 envelope, a key that re-wraps without the Keystore, an attestation chain
  accepted when it should be refused, a challenge or verdict spent twice.
- **Portal authentication.** Session fixation, CSRF that survives the global guard,
  a magic link that signs in on the GET, passkey or OAuth confusion, an open redirect
  that leaks the session cookie.
- **Injection.** Stored XSS in the portal, CSV formula injection in an export,
  SQL injection, a renderer that trusts a device-supplied string.
- **Supply chain.** A dependency, action, or secret that reaches a build without a
  checksum, a licence we do not allow, or a CDN import at runtime.
- **Data loss or corruption.** A migration that deletes a family's history, a sync
  bug that drops events, a restore that overwrites a newer diary.

## What is not a vulnerability (by design)

These are documented decisions, not defects. A report about them will be answered
with a pointer, not a fix:

- **Consent is enable-only.** A parent cannot revoke a collection category in place;
  the answer is to stop collecting or to delete the family. That is
  `CONSENT_REVOCATION_NOT_ALLOWED` in `20261203173000_one_way_consent.sql`, and it is
  deliberate.
- **The app is visible.** The Accessibility service appears in Android's settings, the
  block screen says why, and the child can read the policy and the block list.
  Hiding any of that is a bug; making it *less* visible is not a patch we will take
  (see [CONTRIBUTING.md](CONTRIBUTING.md)).
- **A child with physical access and an unlocked bootloader can reflash the phone.**
  Device Owner survives until a factory reset; after it, the phone is a different
  phone and the portal shows it silent. `docs/15-threat-model.md` §25.6 names this.
- **No Play Integrity, no Firebase, no FCM.** Distribution is F-Droid plus direct
  APK, so Google Play attestation and push are not part of the product.
- **F-Droid rebuilds the APK.** Signature differences between our build and F-Droid's
  are expected; the unsigned APK is the reproducible artifact
  ([§20.3](docs/08-release-engineering.md)).
- **A rooted phone with the parent's own key** can read the app's database. The threat
  model is a child who does not control the key.
- **OEM quirks** — a vendor that kills background work differently — are compatibility
  bugs, not security reports. Use the OEM quirk issue template.

## Reporting privately

**Do not open a public issue.** Use GitHub's private vulnerability reporting:

<https://github.com/freyajeffers/phone-diary/security/advisories/new>

That channel is enabled on this repository; it creates a draft advisory only you and
the maintainer can see, and it is where the fix conversation happens. If the form is
unavailable to you, open an issue that contains **no details** — just ask for a
private channel — and wait for a reply before sending anything else.

Please include, as far as you can:

- the published `versionName` and `versionCode` (the phone's settings screen shows
  them), and whether the build came from F-Droid or a direct APK;
- the phone model, Android version, and whether the device is Device Owner;
- whether the child needs physical access, an unlocked screen, ADB, or nothing at all;
- the steps, the observed result, and what you expected — a failing test, a curl
  transcript, or a screen recording is worth more than a prose description;
- **not** real diary content. Redact names, screen text, and location. A fixture is
  enough.

No PGP key is published. Advisories are the only channel; do not email, and do not
send anything to an address you find in a commit.

## What happens next

| Severity | Examples | Acknowledge | Fix or mitigation |
| --- | --- | --- | --- |
| **P0** | a child can silently disable recording; cross-family read; forged policy signature; diary or media readable without authorisation | 24 hours | 24 hours for a mitigation, 7 days for a release |
| **P1** | a bypass that needs an unusual precondition; a session or CSRF flaw; local data readable with ADB; a crash that stops enforcement | 3 days | 7 days |
| **P2** | hardening, defence in depth, information leak with no data exposure, a missing audit row on a non-sensitive path | 7 days | next minor release |

The numbers are the same ones the threat model commits to
([§25.7](docs/15-threat-model.md)), so a severity we assign here is the severity the
release notes will use.

1. **Acknowledge** in the advisory, with the severity we believe it is and why.
2. **Reproduce** against `master` (and against the published build when the report is
   about a shipped artifact). If we cannot reproduce it, we say so and ask for what is
   missing rather than closing it.
3. **Fix** with a test that fails before the change. The repository's rule is that a
   security fix lands with the attack that proves it — `tools/redteam/redteam.py` or a
   pgTAP file — because a fix nobody can re-run is a story.
4. **Release.** The fix ships in the next tagged build; a P0 gets its own release and an
   advisory published the moment the F-Droid index carries it.
5. **Credit** you by name or handle unless you ask otherwise. There is no bug bounty;
   there is a changelog entry, an advisory, and thanks.

## Coordinated disclosure

We ask for **90 days** before public disclosure, or sooner if we agree a fix is out and
the index has republished. If we go quiet, publish — a vendor that stops answering has
forfeited the embargo. If a report affects a published artifact, we will request a CVE
through the advisory so the identifier exists beside the fixed version.

F-Droid is part of the release, not a separate conversation: the fixed tag is built,
`fdroid update` re-signs the index, and the advisory says which `versionCode` contains
the fix. Direct-APK users get the same build through the app's self-updater.

## Safe harbour

We will not pursue legal action for research that stays inside these lines:

- test against **your own** device, your own family, and your own deployment;
- do not read, alter, or retain another family's data — stop at the first row that is
  not yours and tell us where it was;
- no denial of service against the hosted portal, no spam, no social engineering of a
  maintainer or a hosting provider;
- give us the 90 days above before publishing, and do not include real diary content
  in a write-up.

Good-faith research that follows this is authorised, and we will say so in the advisory.

## What is already tested

So you can aim past it: `docs/15-threat-model.md` (§25) maps the threats;
`tools/redteam/redteam.py` runs nine attacks against the real artifacts (forged
Ed25519 policy signatures, transplanted policy bodies, stored script and CSV formula
injection, mirror tampering) and answers `BLOCKED`/`BYPASSED`/`UNKNOWN` per attack;
`supabase/tests/70_redteam_authorization_sweep.sql` calls sixteen RPCs as the other
household and proves each refuses; a clean-room migration run (`tools/migrate/run.sh`)
replays every pgTAP suite without the hosted platform. All of that runs in CI
(`.github/workflows/ci.yml`). A report that gets past it is exactly what we want.
