# Generalizing environment-specific configuration

Status: investigation only, 2026-12-18. No code changed by this document.

Goal: keep all configuration public on GitHub, and generalized rather than
targeting this family's Supabase hosted environment (production, staging or
development). The repository is public (`freyajeffers/phone-diary`), so every
literal committed here is published: project references, API hosts, portal and
repository domains, and personal addresses.

The architectural direction is already right in most places: the backend URL
and anon key are build-time inputs (`-PpdSupabaseUrl`, `-PpdAnonKey`,
`-PpdPortalUrl` in Gradle; `PD_SUPABASE_URL`, `PD_SUPABASE_ANON_KEY`,
`PD_PORTAL_URL` in the release script and workflow), the hosted portal reads
`~/.config/phone-diary/hosted.env` (0600), and `deploy/systemd/README.md`
documents `<project>.supabase.co` placeholders. What remains is a finite list,
below, grouped by what it actually is.

---

## 1. Supabase hosted targeting

These files point at, or name, the hosted project `raqtetzymzzqskhukgzp`
(organization `dmmvrnkzfqbdjsrjyudl`, region us-west-1).

### 1a. `deploy/supabase-hosted/supabase/config.toml`

- What it is: a hosted Auth/Storage config overlay pushed with
  `npx supabase config push --remote <ref> --workdir deploy/supabase-hosted`.
  Only keys it declares are pushed; everything else is left unchanged.
- Why it is not general: its header names the project reference and the
  organization's plan state, its commands name the project, and `site_url` /
  `additional_redirect_urls` are this family's portal origin.
- Was it ever applied? `supabase config diff` against the hosted project
  reports `0 update` changes for the keys it declares (site URL and redirects
  already match production), so it is a record of the live settings, not a
  driving input. The `auth.sessions` block is commented because GoTrue refuses
  it on the Free plan (`402 entitlement_required`, `auth.user_sessions`).
- Done in this change: copied to `config.toml.example` with
  `https://portal.example.invalid` and `<project-ref>`; the original is now
  untracked and gitignored.
- Follow-up if desired: none. The example carries the explanation, and the
  real overlay stays local.

### 1b. `supabase/config.toml` (local stack)

- What it is: the config `supabase start` and CI read. Site URL and redirects
  are loopback (`127.0.0.1:8090`), WebAuthn `rp_id = "127.0.0.1"`, OAuth
  callback `127.0.0.1:54321`.
- Personal references: none found (no names, addresses or project refs).
- Why it is still environment-specific: it describes a developer's machine and
  the local ports, not a hosted project, so it does not target the hosted
  environment. It is, however, local-machine configuration committed to git.
- Done in this change: copied to `config.toml.example`, which is identical
  (there was nothing personal to strip). The original is untracked and
  gitignored.
- Risk introduced by untracking: a fresh checkout and CI have no
  `supabase/config.toml`. CI (`.github/workflows/ci.yml`) runs
  `npx supabase start` and `npx supabase test db`, and the image cache key hashes
  the config. With the file absent, `supabase start` uses the CLI's defaults
  (which still starts the stack, but with different ports and absent
  project-specific settings such as `auto_expose_new_tables = false` and the
  pgTAP setup), and the cache key changes. Handled: the CI workflow now copies
  `supabase/config.toml.example` to `supabase/config.toml` before hashing and
  starting, and the cache key hashes the example. A developer checkout needs the
  same copy once (`cp supabase/config.toml.example supabase/config.toml`).

## 2. Personal domains and hosts in shipped code and fixtures

Not Supabase-specific, but the same problem: the code names this family's
infrastructure.

### 2a. Production defaults baked into Android

- `android/app/src/main/java/com/jeffers/phonediary/update/SelfUpdatePolicy.kt:7`
  - `DEFAULT_REPOSITORY_BASE_URL = "https://fdroid.freyajeffers.rocks/repo/"`.
- `android/app/src/main/java/com/jeffers/phonediary/update/FdroidIndexVerifier.kt:20`
  - `REPOSITORY_BASE_URL` is the same URL; it is the base the index signature is
    fetched and checked against.
- `android/app/src/main/java/com/jeffers/phonediary/media/QrPairingAndCheckInCamera.kt:25`
  - `ALLOWED_HTTPS_HOSTS = setOf("portal.freyajeffers.rocks", "phonediary.org")`.
- Why: these are constants for where this deployment lives. Generalizing means
  making them build-time values (`BuildConfig` fields, like `PORTAL_URL` and
  `SUPABASE_URL` already are) with no hard-coded default in release builds; a
  build that has no value must refuse rather than silently point at another
  server. That is a behavior change and needs its own tests.

### 2b. Portal and edge defaults

- `portal/src/lib/updates.js:34` - `REPOSITORY_URL = "https://fdroid.freyajeffers.rocks/repo/"`.
- `portal/src/views/policy-forms.js:174` - the update repository input default.
- `supabase/functions/_shared/cors.js:15` - allowed origin `https://portal.freyajeffers.rocks`.
- `tools/build-release.sh:237` - `QR_BASE_URL` default.
- `.github/workflows/signed-release.yml:81` - `PD_FDROID_REPO_URL` fallback.

### 2c. Fixtures and tests that hard-code the hosts

- `contracts/zerotouch-bundle.json` - 22 occurrences of
  `https://uwkvafirzncltapkbnjx.supabase.co` plus `portal.freyajeffers.rocks`.
  This file is the shared contract read by both `portal/test/provision-qr.test.mjs`
  and `android/.../ZeroTouchBundleTest.kt`. Its `compiled` block is deliberately
  "what the phone was compiled for", so the value is semantic: a QR is accepted
  only when it names the backend the build was compiled against
  (R12-A1-03). Generalizing means parameterizing the fixture (or giving the
  test its own compiled-in value), not just string replacement.
- `tools/gen-qr-reference.py` - the provisioning bundle writes
  `uwkvafirzncltapkbnjx.supabase.co` and the F-Droid APK URL. Rerunning it
  regenerates `portal/test/qr-reference.json` (9 reference symbols); the long
  variant already substitutes `portal.example-long-domain-name.test` and
  `averylongprojectreferenceidentifier.supabase.co`.
- `portal/test/qr-reference.json` - generated from the above.
- `android/.../ZeroTouchBundleTest.kt:157,199` - `portal.freyajeffers.rocks`.
- `android/.../DeviceOwnerPolicyTest.kt:136,147` - F-Droid repo URL.
- `android/.../DeviceOwnerAutoUpdateTest.kt:75,79` - F-Droid repo URL.
- `android/.../ParentCosignVerifierTest.kt:69,80,94,113,124,135,178` - portal
  host as WebAuthn RP ID and origin.
- `tools/verify-chain-fixtures.mjs:226` - `rpId = "portal.freyajeffers.rocks"`.
- `deploy/mirrors.example.toml:42` - `base_url = "https://repo.freyajeffers.rocks"`.

Regeneration order for the QR pair: edit `tools/gen-qr-reference.py`, then
`uv run --with 'qrcode>=7.4,<9' tools/gen-qr-reference.py`, then run the portal
and Kotlin tests.

## 3. Documentation that records environment evidence

Lower priority: these are records, not config, but they are public.

- `supabase/README.md` - the hosted project table (ref, API URL, org id,
  pooler region) and the linking instructions that name the ref.
- `README.md:76` - names the hosted project, region and plan.
- `docs/04-parent-portal.md:600` - the hosted auth callback URL; lines 608-609
  also name `fboniface@unr.edu` and `bonifacefreya@gmail.com` as the Google
  OAuth test users.
- `docs/10-decisions.md:303` - names the hosted project as where the grant
  floor was verified.
- `docs/ux-review-0.3.0.md:77` - records the portal's health output naming the
  project.
- `docs/12-ux-remediation.md:918` - records a probe of the hosted host.
- `tools/link-project.sh:20` - `PROJECT_REF="${PROJECT_REF:-raqtetzymzzqskhukgzp}"`,
  a code default, not prose: remove the default and require the variable.

## 4. What cannot be generalized

- The Google OAuth client ID and its callback URL are tied to one hosted
  project. Documentation can show placeholders; the real values must stay in
  `~/.config/phone-diary/` (0600).
- Secrets (`SUPABASE_ANON_KEY`, service role key, keystore, signing keys) are
  already outside git and stay there.
- Test data that names the deployed portal (WebAuthn RP ID tests) needs *some*
  host; it should use a documented example domain rather than this family's.

## 5. Suggested order if you proceed

1. Restore a CI path to the local config: copy `config.toml.example` to
   `config.toml` before `supabase start` in CI (otherwise CI silently runs
   defaults).
2. Remove the hosted default from `tools/link-project.sh`.
3. Convert the Android/portal/edge host constants to build-time values with
   refusal when unset (needs Kotlin and portal tests).
4. Parameterize the fixture pair and regenerate `qr-reference.json`.
5. Scrub docs last, keeping historical provenance where it matters.
