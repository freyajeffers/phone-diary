# Contributing to Phone Diary

Phone Diary is parental-control software, so the usual open-source rule is not enough:
a change that is correct and makes the product less honest is still a change we will not
merge. Read the first section before you write code; the rest is mechanics.

By contributing you agree that your contribution is licensed under
**GPL-3.0-or-later** ([LICENSE](LICENSE)), and you certify the
[Developer Certificate of Origin 1.1](https://developercertificate.org/) by signing off
your commits (`git commit -s`).

## What this project does and does not merge

The product's safety boundary is on the first screen of [README.md](README.md) and in
[docs/01-product-and-scope.md](docs/01-product-and-scope.md) §1–§3. Concretely:

- **No covert capture.** A patch that records more, hides an indicator, delays or
  suppresses a notice, removes the child's view of the policy or block list, or makes
  the Accessibility service less discoverable is refused, however well tested. The
  visibility *is* the argument for the feature; remove it and the feature is not one we
  ship.
- **No new collection category without a policy field.** Collection follows the signed
  policy's `rules.collection.required` exactly; the phone generates an event only for a
  category the policy requires — never generate and then suppress. A sensor or an
  interval belongs in `rules.capture`, and a new key needs a migration, a pgTAP
  assertion, and the portal control that sets it.
- **Consent stays enable-only.** `20261203173000_one_way_consent.sql` rejects revocation
  with `CONSENT_REVOCATION_NOT_ALLOWED`. The answer to "stop collecting" is to stop
  collecting or delete the family, not to add a revoke button.
- **No proprietary or Play-only SDKs.** Distribution is F-Droid plus direct APK, so
  Google Play Services, Firebase (Crashlytics, Analytics, Messaging, Performance), Play
  Integrity, and advertising or attribution SDKs are out. The licence audit refuses them
  by coordinate; a PR that adds one fails before review.
- **No licence we do not allow.** Distributed dependencies must be
  Apache-2.0/MIT/BSD/ISC/Zlib/0BSD/MPL-2.0/LGPL-3/GPL-3-compatible;
  EPL-1.0 and friends are accepted only for non-distributed test tooling. Add a
  dependency and you classify it in `tools/licensing/android-dependencies.json` or
  `portal-packages.json`, and name it in [NOTICE](NOTICE) when it ships.
- **Do not rewrite the v0.5.3–v0.5.8 invariants.** Consent is enable-only; the
  notification-listener secure setting is parsed directly; `AppGuardService` keeps its
  accessibility observer, unlock reconciliation, and Device Owner boundaries;
  `PolicyApplier.apply(api, PolicyStore(context), context)` stays fail-closed;
  enrollment keeps the non-destructive legacy Keystore migration; the portal keeps
  browser-label detection and the live-refresh script; `POST /sync`, `check_update`,
  the typed `UNENROLL` guard, the restore CSRF token, the passkey CSP, the opaque
  `collection_1..7` tokens and `deviceOwnerFieldsHtml` all stay. Refactors move code;
  they do not quietly change behaviour.

Security issues do not go in a pull request. See [SECURITY.md](SECURITY.md) — a bypass
reported in public has already told every child who reads the repository how to use it.

This project follows the [Contributor Covenant 2.1](CODE_OF_CONDUCT.md).

## Setting up

Prerequisites: **JDK 17** (AGP and detekt both fail on newer JDKs), Android SDK with
**platform 37.2** and **build-tools 37.0.0**, **Node 22**, Docker (for the local
Supabase stack), and `git`.

```bash
git clone git@github.com:freyajeffers/phone-diary.git
cd phone-diary
tools/bootstrap-dev.sh          # checks every prerequisite and prints the exact fix
npm ci                          # pins the Supabase CLI (3.x) from package.json
( cd portal && npm ci )         # portal runtime + test dependencies (.npmrc: no install scripts)
npx supabase start              # Postgres, GoTrue, PostgREST, storage
npx supabase db reset           # apply every migration from scratch
./tools/dev-seed.sh             # parent account, family, active signing key
```

`tools/dev-seed.sh` needs the public half of the policy signing key at
`~/.hermes/cache/scratch/pd-signing/pub.pem`; `supabase/functions/.env.local` holds the
private half (mode 600, gitignored). A fresh clone without it can still run everything
except publishing a policy — the seed says so and skips that step.

Or skip the prerequisites entirely: `.devcontainer/` builds the same environment (JDK 17,
SDK 37.2 with build-tools 37.0.0, Node 22, Docker for the local stack) and runs
`tools/bootstrap-dev.sh` on creation. It is the same checks, already satisfied — useful on
a machine you do not want to reconfigure, and for reproducing a bug report.

Run the portal locally:

```bash
cd portal && PORT=8091 ./run.sh
```

8090 belongs to the deployment unit (`phone-diary-portal.service`) and `run.sh` refuses
it. Build the Android app against the local stack — the emulator's loopback is
`10.0.2.2`, a physical phone or Waydroid needs the host's address:

```bash
cd android
./gradlew assembleDebug \
  -PpdSupabaseUrl=http://10.0.2.2:54321 -PpdAnonKey=<anon key from `npx supabase status`>
```

`tools/android-env.sh` (sourced by every Android gate) is the single place that decides
which JDK and SDK a Gradle run uses, so a developer machine and CI cannot disagree.

## The gates

Nothing merges unless it runs the gate that covers it. `tools/check-ci.sh` runs both
halves locally and is what CI runs, section for section.

| Command | What it proves | Typical use |
| --- | --- | --- |
| `./tools/check-ci.sh` | everything below, in the order CI runs it | before opening a PR, and before tagging |
| `./tools/check-offline-tools.sh` | fast offline `tools/` checks shared with CI (attestation, backup sentinel, version sync, a11y config, migration/RPC tests, signing pins, F-Droid versionCode, release audit) | fast local verification with no secrets or network |
| `./tools/check-a11y.sh` | Portal accessibility layers 1–4: offline Node, axe-core, Pa11y WCAG2AA, and the isolated Compose profile | Portal markup, styling, or template change |
| `./tools/check-android.sh` | `ktlintCheck detekt lintDebug :app:testDebugUnitTest :app:assembleDebug` across all six modules, then the compiled-manifest gate | Android change |
| `./tools/check-ux.sh` | pgTAP, portal units, portal e2e, the first-run walk and the home check, against a local portal it will start itself | portal or SQL change |
| `node --test portal/test/*.test.mjs` | the portal's own unit and contract suites (renderers, helpers, source-level contracts) | fast inner loop |
| `./tools/migrate/run.sh` | every migration and every pgTAP file in a clean `pgvector/pg17` container with no Supabase platform | SQL change, before review |
| `node tools/licensing/license-audit.mjs` | licence policy, NOTICE completeness, no proprietary coordinates | after touching any dependency |
| `node tools/governance/check-docs.mjs` | the governance documents say the things that make them usable (private channel, SLAs, DCO), the storefront is inside F-Droid's limits, and the devcontainer pins the JDK and SDK the build needs | after touching `SECURITY.md`, `PRIVACY.md`, the issue templates, `fastlane/` or `.devcontainer/` |
| `python3 tools/redteam/redteam.py` | nine attacks against the real artifacts, per-attack verdicts | security-relevant change |
| `./tools/test-functions.sh` | Edge Functions under Node, plus the no-CDN-import rule | Edge Function change |

### Portal accessibility layers

For a Portal accessibility change, run the complete four-layer web gate from the repository
root:

```bash
./tools/check-a11y.sh
```

Layer 3 reads `portal/test/a11y/pa11y.config.json` (`WCAG2AA`, axe runner, warnings visible,
errors blocking, and no ignored selectors). Layer 4 uses only the opt-in `a11y` profile in
`compose.a11y.yml`; its health-gated `portal`, deterministic `a11y-fixtures`, and `a11y`
runner are isolated from the normal development stack. The exact Compose command and cleanup
command are in [docs/portal-accessibility-gate.md](docs/portal-accessibility-gate.md).

Test-driven is not a slogan here: a security or data fix lands **with the test that
fails before it** — a pgTAP assertion, a portal unit test, a red-team attack, or a
source-contract test. If you cannot write the failing assertion, you do not yet know
what you fixed.

Some suites need things a clean checkout does not have (a signing key, a browser, the
hosted project). `tools/check-ci.sh` skips exactly those and says which; anything else
that silently skips itself is a bug worth reporting.

## Commits and changelog

- **Atomic, logically grouped commits.** One intent per commit; if you staged two, split
  them. History is read as a description of why the code looks like this.
- **Conventional commit subjects**, matching the existing log:
  `fix(guard): …`, `feat(portal): …`, `test(sync): …`, `docs(security): …`, `ci(gate): …`,
  `chore(deps): …`. The scope names the surface, not the file.
- **A CHANGELOG.md entry under `## [Unreleased]`**, in the file's two-voice style: one
  plain-language item a parent can read, then the technical detail (migrations with
  their `2026…` prefix, RPC names, modules, test counts). A change a user cannot see
  still gets an entry if it changes behaviour they depend on.
- **Version numbers** live in `android/app/build.gradle.kts` (`versionName`) and
  `portal/package.json`; both must match, and the UX gate fails when they do not.
  `versionCode` is allocated by `versioning.gradle.kts` and is never reused.
- Sign off: `git commit -s`. The DCO line is checked at review, not by a bot.

## Database changes

Migrations are a contract with phones that have not updated yet, and with the day this
deployment leaves the hosted platform. `docs/05-sql-implementation.md` (§14) is the
reference; the rules the gate enforces are in `tools/migrate/policy.py`:

- **New file, never an edit** of an applied migration; the version prefix is
  `YYYYMMDDHHMMSS` and must be unique across every open branch.
- **Expand and contract**: add columns and functions, backfill, switch readers, then
  drop in a later release. A single migration that drops what the previous release
  still reads fails `tools/migrate/policy.py --check`.
- **Portability seams**: no new dependency on a hosted-only feature without a seam
  recorded in `tools/migrate/portability.py`; `--strict` fails otherwise.
- Every table gets RLS and a tenant guard; every mutation is a `security definer` RPC
  that re-checks family membership; every sensitive read appends through
  `pd_audit_sensitive_read` **before** returning data.
- Add pgTAP coverage in `supabase/tests/` (next number in sequence) with a plan line
  that matches the assertions, including a negative control that proves the rule can
  fire.
- Re-creating an existing function? Rebuild it from its **newest** definition. A later
  migration that copies an older body silently reverts the guards added in between, and
  only a full-suite run notices.

## Dependencies

- Pin exact versions for the Android side; update
  `android/gradle/verification-metadata.xml` in the same commit (checksums are
  mandatory — `gradle/verification-metadata.xml` is what makes a build reproducible).
  AGP resolves `aapt2` with an OS/arch classifier, so a lock generated only on ARM
  lacks the x86_64 jar CI needs; add both digests.
- `portal` uses caret ranges in `package.json` and a committed lockfile; commit
  `package-lock.json` with the change.
- A new dependency is not merged until `node tools/licensing/license-audit.mjs` passes
  and, if it ships, it is named in [NOTICE](NOTICE). If the licence needs a decision,
  say which licence and why in the PR — "it was already a transitive dependency" is how
  a GPL-incompatible library gets in.

## Review

Small PRs get reviewed properly. Expect questions about what fails when your change is
wrong, not about style — ktlint, detekt and the gates settle style. If a reviewer asks
for a test you cannot write, say so; an untested change with a stated reason is better
than a test that asserts nothing.

Rebase on `master` before requesting review; the merge pipeline merges one branch at a
time and a stale branch is the usual cause of a red CI run that looks like your fault.
