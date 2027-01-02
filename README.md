# Phone Diary — Family Safety Specification

A privacy-first Android family-safety product: preventive parental controls comparable to Aura, plus the transparent activity diary modelled on the attached MacroDroid package. Supabase is the data plane; a small self-hosted host serves the portal, backups, and attestation.

**Status:** v0.31.1 implementation in progress. The Android client, Hono parent portal, Supabase schema/RPC layer, Edge Functions, and local CI mirror are present and tested. The hosted project remains at its verified remote migration history; later hardening is intentionally local until an explicit hosted migration push is authorized.

**Screen-layout transparency:** when the child policy and consent enable `screen_text`, Android captures bounded excerpts of visible accessibility text unredacted (including visible password fields) and may also derive a deterministic `pd.screen_snapshot.v1` monochrome structural layout from AccessibilityNodeInfo. The structural layout is not a screenshot: password/IME/system content is redacted or represented as bands, WebView/custom-rendered content can be hatched, and no colors or speaker identities are inferred. Snapshots are stored separately in Class C `screen_snapshots`, capped at 32,768 bytes, normally retained for 72 hours (never more than 7 days), and read through audited parent or device-scoped RPCs.

**Safety boundary:** transparent, permission-scoped monitoring only. The app is visible by construction: the accessibility service it uses is listed in Android's own settings, and the child's screen states what is recorded, how long it is kept, and which apps are not recorded. Photo, screenshot, audio, and video capture run only when a parent requests it and the child explicitly accepts, are capped at 30 seconds, and show Android's visible system indicators (no covert or always-on capture). Screen text and structural layout are collected only when the policy and child consent require them: visible screen text is captured unredacted (including visible password fields) while structural layout snapshots redact password nodes, and both are capped per capture and skipped entirely for apps the family has blocked. The app never reads arbitrary app databases and never defeats device security.

## Locked decisions

| # | Decision | Where |
|---|---|---|
| 1 | Distribution: F-Droid + direct APK. No Google Play. | §19, §20 |
| 2 | Blocking: Accessibility service with a visible block screen. | §19, §12.3 |
| 3 | Supabase free tier indefinitely (500 MB budget, no automatic backups). | §19.4 |
| 4 | US–California, children under 13 (COPPA + CCPA/CPRA). | §19.5 |
| 5 | Child has their own device; enrollment binds the device, not a Google identity. | §19 |
| 6 | Android: `minSdk 33`, `compileSdk 37.2`, `targetSdk 36`, JDK 17. | §19.7, §21.1 |
| 7 | Attestation verified on the portal host (`POST /attest`), not in SQL. | §19.8 |
| 8 | Licence GPL-3.0-or-later; `applicationId` `com.jeffers.phonediary`. | §21.1 |
| 9 | Toolchain: AGP 9.5.3, Kotlin 2.4.21, Gradle 9.9.4. | §21.1 |

## Document map

Section numbers (§) are global and stable across files. A reference like §19.4 resolves through this table.

| File | Sections | Contents |
|---|---|---|
| [docs/01-product-and-scope.md](docs/01-product-and-scope.md) | §1–§3, §11 | product definition, verified inputs, scope boundaries, known blockers |
| [docs/02-architecture-and-data.md](docs/02-architecture-and-data.md) | §4–§5 | target architecture, repository layout, core data model |
| [docs/03-backend-platform.md](docs/03-backend-platform.md) | §13.1, §13.15–§13.17, §13.20 | placement rule, config and secrets, deployment topology, SLOs, capacity |
| [docs/03-backend-data.md](docs/03-backend-data.md) | §13.2–§13.4 | schema DDL, tenancy and RLS, authorization matrix |
| [docs/03-backend-api.md](docs/03-backend-api.md) | §13.5–§13.9 | API conventions, RPC catalog, policy publishing, ingest, aggregation |
| [docs/03-backend-operations.md](docs/03-backend-operations.md) | §13.12–§13.14, §13.18–§13.19, §13.22 | exports, deletion, jobs, backend test plan, work packages |
| [docs/04-parent-portal.md](docs/04-parent-portal.md) | §12.7, §13.10–§13.11 | dashboard screens, route map, session security |
| [docs/05-sql-implementation.md](docs/05-sql-implementation.md) | §14 | migration order, grants, error registry, function bodies, pgTAP plan |
| [docs/06-security-and-integrity.md](docs/06-security-and-integrity.md) | §6, §12.8, §17–§18 | requirements, threat model, immutable data plane, device integrity |
| [docs/07-android-and-sync.md](docs/07-android-and-sync.md) | §12.3, §15–§16 | app modules, client integration, batch upload protocol |
| [docs/08-release-engineering.md](docs/08-release-engineering.md) | §20 | F-Droid repository, reproducible builds, signing, release gate |
| [docs/09-delivery-and-quality.md](docs/09-delivery-and-quality.md) | §7–§10, §12 | phases, work packages, test matrix, backlog, definition of done |
| [docs/10-decisions.md](docs/10-decisions.md) | §12.15, §13.21, §19 | decision registers and locked decisions |
| [docs/11-activity-search.md](docs/11-activity-search.md) | §22 | search, retention, statistics, and consented `screen_text`/`pd.screen_snapshot.v1` transparency |
| [docs/12-ux-remediation.md](docs/12-ux-remediation.md) | §23 | the UX review's six red findings, the three root causes behind them, and the phased fix |
| [docs/13-guard-hardening.md](docs/13-guard-hardening.md) | §24 | what a child can switch off, what notices it, and the Device Owner path — including what it cannot do |
| [docs/14-incident-runbooks.md](docs/14-incident-runbooks.md) | §13.17 | SLO catalogue, loopback dashboards, and the seven incident runbooks |
| [docs/15-threat-model.md](docs/15-threat-model.md) | §25 | trust boundaries, adversaries, the four-tier STRIDE model, the bypass taxonomy (including what is not defended) and the red-team gate |
| [docs/SECURITY_MODEL.md](docs/SECURITY_MODEL.md) | — | public custody model: keys, two-key actions, the six links and the Operation SAS |
| [docs/HONEST_LIMITS.md](docs/HONEST_LIMITS.md) | — | what verification proves, what it cannot prove, and what is not yet claimed |
| [docs/ops/postgres-portability-runbook.md](docs/ops/postgres-portability-runbook.md) | §13.23 | what a move off hosted Supabase replaces, in order, without re-enrolling a phone |
| [docs/18-error-surfacing.md](docs/18-error-surfacing.md) | §26 | the rule for where an error appears: dialog for a blocking failure, inline for a field mistake |
| [docs/ux-review-0.3.0.md](docs/ux-review-0.3.0.md) | §23.13 | the re-run that closes the review: three new defects, all fixed |

## Reading order

1. §1–§3 — what the product is and is not.
2. §19 — the decisions that constrain everything else.
3. §4–§5, then §13 — how the system is shaped.
4. §14, §17, §18 — how it is made correct and tamper-evident.
5. §15–§16 — how a device talks to it.
6. §7, §9, §12 — what to build, in what order.
7. §20 — how it ships.

## Status of open items

Planning is closed out in §21. No decision blocks implementation.

| Item | Status |
|---|---|
| Licence, package identity, toolchain | decided (§21.1) |
| Verification of 17 technical claims | complete; 2 by measurement/prototype (§21.2) |
| Device ceiling on 500 MB | **measured** at ~27 devices (§19.4, `tools/capacity`); semantic search is 85% of it |
| Attestation verification | **prototyped** on the host; real device chain in Phase 0 (§19.3, `tools/attest`) |
| COPPA/CCPA legal review | external dependency; blocks public release, not development (§21.3) |
| UsageStats gaps, Accessibility blocking, real KeyDescription | Phase 0 spikes (§21.4) |
| Hosted Supabase project | `raqtetzymzzqskhukgzp`, us-west-1, free; remote history verified through `20261122032217`; local hardening continues in later migrations (`supabase/README.md`) |

## Repository layout

```text
phone-diary/
├── README.md
├── CHANGELOG.md
├── docs/                    # the specification set
├── android/                 # Android client: capture, enforcement, sync, backup
├── portal/                  # Hono parent portal and HTTP E2E tests
├── supabase/
│   ├── migrations/          # schema, RPCs, RLS, jobs, and hardening
│   ├── functions/           # sign-policy, notify-push, and shared delivery code
│   ├── tests/               # pgTAP security and behavior suites
│   └── README.md            # hosted/local project record
├── deploy/systemd/          # version-controlled service definitions
└── tools/                   # seed, CI mirror, migration, signing, and test runners
```

The implementation follows the placement rules in §13: clients call RPCs, the
portal never holds a service-role key, and browser-facing Edge Function calls
use the shared origin allow-list in `supabase/functions/_shared/cors.js`.

## Local development

```bash
npx supabase start      # full stack: Postgres, Auth, REST, Studio
npx supabase db reset   # apply migrations + seed
npx supabase test db    # pgTAP: grant floor and cross-family isolation
```

Current local verification: all migrations apply cleanly, the pgTAP suite covers every migration in the chain, `tools/test-functions.sh` covers CORS/WebPush/delivery behavior, and `tools/check-ci.sh` mirrors the repository CI gates. `tools/migrate/run.sh` remains the offline fallback that runs the SQL against a throwaway container — and since it builds that container from `tools/migrate/Dockerfile` (stock PostgreSQL 17 + pgvector + pgTAP), a green run is also the proof that the schema is portable.

### Portal accessibility gate

Run all four web accessibility layers with one command from the repository root:

```bash
./tools/check-a11y.sh
```

This runs the offline Node audit, axe-core, config-driven Pa11y (`WCAG2AA`, errors fail),
and the isolated Docker Compose `a11y` profile. The Compose services wait for the real Portal
app and deterministic fixture healthchecks before running axe and Pa11y, then return their exit
code. They are not part of the normal dev stack. See
[`docs/portal-accessibility-gate.md`](docs/portal-accessibility-gate.md) for the layer
contracts and the exact Compose invocation.

Schema changes are gated by `tools/migrate/policy.py` (expand-and-contract; a removal needs a `-- pd-contract:` marker naming the migration that replaced it), and the recovery path by `tools/backup/dr-drill.sh` (restore, audit chain, RLS, vault keys, portal boot, against `RTO_SECONDS`). `docs/ops/postgres-portability-runbook.md` maps every platform seam to its self-hosted replacement, and `tools/migrate/portability.py --strict` fails when one is undocumented.

## Device Owner provisioning

The Android Enterprise setup QR below provisions the current public F-Droid APK as the
Device Owner during Android's initial setup. It is **not** an ordinary install link:
scanning it requires a factory-reset, unprovisioned phone, and deliberately makes that
phone managed by Phone Diary. Use it only on a disposable or explicitly authorized device.
The payload pins the public HTTPS APK URL to the release signing certificate; it contains
no account credentials or private keys. Choose the system-app policy before scanning:

**System packages disabled (recommended for a dedicated managed device)** — the payload sets
`PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED=false`; Android may disable nonessential system
apps during provisioning.

<img alt="Phone Diary Device Owner QR with system packages disabled" src="docs/assets/device-owner/device-owner-provisioning-system-apps-disabled.svg" width="320">

**System packages enabled** — the payload sets
`PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED=true`; Android keeps all system apps enabled.

<img alt="Phone Diary Device Owner QR with system packages enabled" src="docs/assets/device-owner/device-owner-provisioning-system-apps-enabled.svg" width="320">

The exact payloads are preserved as
[`device-owner-provisioning-system-apps-disabled.json`](docs/assets/device-owner/device-owner-provisioning-system-apps-disabled.json)
and
[`device-owner-provisioning-system-apps-enabled.json`](docs/assets/device-owner/device-owner-provisioning-system-apps-enabled.json).

The SVGs and their exact JSON payloads are generated from the APK rather than edited by
hand. After publishing a new APK, regenerate them from the local F-Droid index:

```bash
uv run --with 'qrcode>=7.4,<9' tools/generate_device_owner_qr.py \\
  --repo-dir "$HOME/Projects/fdroid-repo-public/repo" \\
  --download-base-url https://fdroid.freyajeffers.rocks/repo \\
  --output-dir docs/assets/device-owner
```

The generator is also usable with any explicitly supplied APK and HTTPS URL; see
`tools/generate_device_owner_qr.py --help`. The manual provisioning path and its
limitations are documented in [docs/13-guard-hardening.md](docs/13-guard-hardening.md).

## Conventions

- `MUST`/`MUST NOT` are requirements; tables of decisions state the choice and the reason.
- A claim is verified, assumed, or blocked — assume verified only when a section cites a source or a test.
- Destructive actions (data wipe, key rotation, deletion) name their consequence before the command.


## Licence, contributions and security

Phone Diary is free software under the **GNU General Public License, version 3 or
later** ([LICENSE](LICENSE)): you may run it, study it, change it and share it, and a
modified version you distribute must stay under the same terms. Each published APK
names the tag its corresponding source is built from, and `tools/reproducible_build.py`
rebuilds that APK from it. The project is also available from F-Droid, which builds and
re-signs from the same tag.

[NOTICE](NOTICE) carries the attribution the third-party licences require — AndroidX and
Compose, Kotlin, the UnifiedPush connector, Bouncy Castle, and SQLCipher for Android
(whose Community Edition licence asks for a user-accessible reproduction of its grant).
The app ships that file verbatim as `assets/NOTICE.txt` and shows it from a
**Licences and attribution** card on the child's home screen, so the attribution reaches
the phone rather than only the repository. [CONTRIBUTING.md](CONTRIBUTING.md) has the dependency policy that keeps it
honest: `node tools/licensing/license-audit.mjs` classifies every declared dependency,
refuses a licence the policy does not allow, and refuses Google Play Services, Firebase,
and advertising or attribution SDKs by coordinate — distribution is F-Droid plus direct
APK, so none of them may be present at all. It runs in CI on every push.

- **[SECURITY.md](SECURITY.md)** — how to report an enforcement bypass, a cross-family
  read, or a crypto flaw privately (GitHub security advisories, never a public issue),
  what counts as a vulnerability and what is a documented decision, the severity SLAs
  (P0 within 24 hours, P1 within 7 days, P2 in the next minor), and the 90-day
  coordinated-disclosure window with the F-Droid patch publication that ends it.
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — what this project will and will not merge
  (no covert capture, no new collection category without a policy field), how to get a
  working environment, the gates, commit and changelog conventions, migration
  discipline, and the sign-off the GPL does not require but this project asks for.
- **[CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)** — the Contributor Covenant 2.1, with a
  private reporting channel.
- **[PRIVACY.md](PRIVACY.md)** — what the phone records, what it never records, who the
  data controller is when the backend is self-hosted, how long each category is kept, and
  how a family deletes it. The in-app *Licences and attribution* card shows the licence
  notice; this is the privacy notice, and `docs/01` §1–§3 is the authority when the two
  disagree.
- **[docs/15-threat-model.md](docs/15-threat-model.md)** (§25) — the adversary-first
  view: trust boundaries, adversaries, a bypass table that names what this build does
  **not** defend, and the red-team suite that measures it.

## Changelog

[CHANGELOG.md](CHANGELOG.md) — what changed, plain language first, technical detail after.
