<!--
Thank you for contributing. Two things make review fast:

  1. the gates that cover your change were run, with the command and the result;
  2. the "what fails if this is wrong" answer is filled in.

Delete a section only when it genuinely does not apply.
-->

## What changed

<!-- One paragraph. Then the bullet list of the parts, if the change spans more than one. -->

## Why

<!-- The problem, the incident, or the plan item (e.g. KB-W13-01 / W13-01). -->

## Surface

- [ ] Android app (`android/`)
- [ ] Portal (`portal/`)
- [ ] Database / migrations (`supabase/`)
- [ ] Release, CI, or tooling (`tools/`, `deploy/`, `.github/`)
- [ ] Documentation only

## Gates

Paste the command and the result, not "tests pass":

| Gate | Command | Result |
| --- | --- | --- |
| Android | `./tools/check-android.sh` | |
| Portal + DB | `./tools/check-ux.sh` | |
| Clean-room migrations | `./tools/migrate/run.sh` | |
| Licence audit | `node tools/licensing/license-audit.mjs` | |
| Governance documents | `node tools/governance/check-docs.mjs` | |
| Red team (if security-relevant) | `python3 tools/redteam/redteam.py` | |
| Edge Functions (if touched) | `./tools/test-functions.sh` | |

## If this is wrong

<!-- What breaks, who notices, and which test would catch it? A new behaviour with no
     failing assertion is the one thing review will send back. -->

## Data, privacy and licence impact

- [ ] No new collection category, sensor, or policy field.
- [ ] No new dependency; or every new one is classified in `tools/licensing/` and named in `NOTICE` when it ships.
- [ ] No new network endpoint; or requests are documented in `docs/03-backend-api.md` and audited where they read sensitive data.
- [ ] Visual goldens updated deliberately (`portal/test/visual/__screenshots__`, `android/app/src/test/screenshots`) and the changed images are part of this PR.

## CHANGELOG

- [ ] `CHANGELOG.md` has an entry under `## [Unreleased]`, plain language first, technical detail second.

## Sign-off

- [ ] Commits are signed off (`git commit -s`) under the
      [Developer Certificate of Origin 1.1](https://developercertificate.org/), and I
      license this contribution under GPL-3.0-or-later.
- [ ] If this could have been a security report, it went to
      [SECURITY.md](https://github.com/freyajeffers/phone-diary/blob/master/SECURITY.md)
      instead of becoming a public PR.
