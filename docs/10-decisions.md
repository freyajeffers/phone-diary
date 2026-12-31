# Decisions and registers

> Part of the Phone Diary specification. Index: [README](../README.md) · §12.15, §13.21, §19

### 12.15 Decision register to complete before implementation

| Decision | Default recommendation | Owner | Evidence required |
|---|---|---|---|
| Product name/package id | new project-specific identity | product | collision/search check |
| Distribution | F-Droid + direct APK; no Google Play (decided) | product | reproducible build check |
| Minimum Android API | choose after UsageStats/permission matrix | Android | device support matrix |
| Managed-device model | personal child device; no Device Owner requirement (decided) | product | none |
| Blocking mechanism | Accessibility service with a visible block screen (decided) | Android | device test on Android 14–17 |
| Backend platform | Supabase (Postgres, Auth, Storage, Edge Functions) | backend | RLS, ingest, signing, cron, portal HTML spike |
| Supabase plan | free tier indefinitely; region chosen at project creation | operations | 500 MB budget math (§19.4), restore drill |
| Push | polling by default; UnifiedPush optional | Android/backend | behaviour identical without Play Services, and no Google account at all |
| Consent jurisdiction | US–California, children under 13 (decided) | product/legal | COPPA/CCPA review (§19.5) |
| Child age range | under 13; the parent is the account holder (decided) | product/legal | verifiable consent record |
| Raw-event retention | 72 hours and 2,000 rows per device (decided, §19.4) | product/legal | retention sign-off |
| Media | deferred until 0.3 | product/legal | consent and API review |
| Notification text | off by default | product/privacy | data inventory and redaction tests |
| Precise location | off by default | product/privacy | purpose/retention/access review |
| Analytics | no third-party analytics initially | security | dependency scan |
| Crash reporting | local diagnostics exported by the parent; no remote SDK (decided) | security | diagnostics review |

No implementation phase should silently resolve an undecided row. The decision record must state the choice, alternatives rejected, date, owner, and verification artifact.

### 13.21 Additional decision register

| Decision | Default recommendation | Evidence required |
|---|---|---|
| Backend platform | Supabase (Postgres, Auth, Storage, Edge Functions) | platform spike: RLS, ingest, signing, cron |
| Compute placement | REST/RPC first; one required Edge Function (signing), optional push; host for portal and backups | one placement test per workload |
| API style | PostgREST views for reads, RPC for all writes | no client INSERT/UPDATE/DELETE grant in the test suite |
| Device identity | anonymous Supabase user bound to one `devices` row | reinstall and stale-session behaviour verified |
| Portal hosting | `systemd` service behind reverse proxy and tunnel | TLS, cookie, and restart tests |
| Device authentication | anonymous Supabase user bound by `rpc_enroll_device_v1` | replay, revocation, reinstall tests |
| Scheduled work | `pg_cron` running SQL directly | missed-run detection test |
| Backups | nightly `supabase db dump` plus Storage sync off-site | restore drill |
| Project-pause mitigation | daily keepalive request with alerting | simulated 7-day pause |
| Portal rendering | Next standalone or Hono on Node/Bun, self-hosted | TLS, cookie, restart, and JS budget checks |
| Session storage | HttpOnly cookie + server session | CSRF and XSS review |
| Policy signing | Ed25519 with rotating key ids | verification test on device |
| Ingest transport | JSON batch with NDJSON option | load test at sustained rate |
| Report storage | precomputed summaries | query plan and p95 |
| Object storage | private bucket with lifecycle rules | expiry/deletion test |
| Export encryption | passphrase AES-256-GCM | decrypt round-trip test |
| Deletion backup lag | documented per environment | restore/deletion drill |
| Job framework | database-backed leases first | multi-worker test |
| Feature flag storage | database with audit | flag-change audit test |
| Hosting region | match family data region | legal review |

## 19. Locked decisions

Five decisions were resolved and now supersede any earlier text that contradicts them.

| # | Decision | Consequence |
|---|---|---|
| 1 | **Distribution: F-Droid + direct APK sideload.** No Google Play. | Play policy gates disappear; Play Integrity and FCM stop being dependable |
| 2 | **Blocking: Accessibility service with a visible block screen.** | Enforcement is real, not advisory; no Play review of the accessibility declaration |
| 3 | **Supabase: stay on the free tier indefinitely.** | 500 MB is a permanent budget, not a pilot ceiling; no automatic backups ever |
| 4 | **Jurisdiction: US–California, children under 13.** | COPPA + CCPA/CPRA obligations; verifiable parental consent; strict minimization |
| 5 | **Child has their own Google account and device.** | Enrollment binds to the device, not to a Google identity; the child needs no account with us |

### 19.1 What "no Play" removes

- **Play Integrity is unavailable.** It verifies that the app was installed by Play; on F-Droid and sideloaded builds the verdict is absent or fails. Attestation therefore rests on **Android Key Attestation** (§19.3), which is a platform capability and works regardless of distribution.
- **FCM requires Google Play Services**, which a de-Googled device does not have, so push is **optional** and not load-bearing. UnifiedPush removes the dependency entirely: the device registers with whichever distributor the user installed, and the server posts to that endpoint. It is now the only push path; the `gms` flavour exists for sideload builds only.
- **Play declarations, data-safety forms, and the accessibility justification are no longer gates.** The Android platform rules still apply, and the visible consent design is still required by law and by decency.
- **Crash reporting via Play vitals disappears.** Replace with nothing by default; the app writes local diagnostics the parent can export.

### 19.2 Revised compute placement

Push becomes poll-first, so the function count drops:

| Component | Status |
|---|---|
| `sign-policy` Edge Function | **required** — Postgres has no Ed25519 |
| `notify-fcm` Edge Function | **optional** — only for Play-enabled builds |
| `verify-integrity` Edge Function | **removed** — replaced by Key Attestation verified in SQL |

The device polls on its sync cadence (§16.6) and treats push as an accelerator. On a device with no Play Services the app must behave identically, one polling interval later.

Key Attestation verification runs on the **self-hosted portal host**, not in SQL and not in a Supabase function. Postgres has no X.509 parser; Node does. The device posts its certificate chain to `POST /attest` on the portal host during enrollment; the host validates the chain against the pinned Google Hardware Attestation root, extracts the attestation extension, and returns a short-lived signed token. `rpc_enroll_device_v1` accepts the token, records `security_level`, and refuses enrollment without it.

This is a deliberate dependency: enrollment already requires the host (the QR encodes its URL), it happens once per device, and failing closed is better than enrolling an unattested device. Sync never touches `/attest`.

### 19.3 Revised device attestation

Replaces §18.4–18.5's Play Integrity path.

| Layer | Mechanism |
|---|---|
| Identity key | Android Keystore EC key, non-exportable, StrongBox preferred, TEE fallback |
| Proof of hardware backing | Key Attestation certificate chain captured **once at enrollment**, verified server-side |
| Ongoing proof | Every sync envelope signed by that key (`device_signature`, `key_id`, `seq`) |
| Downgrade signal | `security_level = software` recorded and surfaced to the parent |
| Re-attestation | On app update, key change, or a parent-requested check — not every sync |

**Chain validity is mandatory; extension metadata is best-effort.** A chain that does not verify to the pinned root refuses enrollment (`PT403`). A chain that verifies but whose KeyDescription cannot be parsed is accepted with `security_level = 'unknown'` and flagged to the parent — a decoder gap must not deny service to a legitimate device. Fail-closed applies to cryptography, not to metadata parsing.

This is weaker than Play Integrity against a compromised OS, and it is the honest ceiling without Play: a rooted device can still run a modified app that signs correctly with the enrolled key. §18.10's statement stands unchanged.

### 19.4 Revised retention for a permanent 500 MB database

Raw event history cannot live on the server at this size. The server keeps **derived state plus a short diagnostic buffer**; the device keeps the full local history.

| Data | Server retention | Notes |
|---|---|---|
| `device_events` | **72 hours AND ≤ 2,000 rows per device**, whichever is smaller | diagnostic window only, not history |
| `usage_buckets` | 90 days | small, one row per package per day |
| `event_embeddings` | one vector per retained event — **the dominant cost, see below** | 768 dimensions plus an HNSW index |
| `audit_log` | 2 years | tiny; never deleted |
| `alerts` | 180 days | |
| Media | 24 hours unless exported | |

`daily_summaries` used to appear in this table with 400 rows per device. No migration had
ever created it at the time: the capacity harness loaded a table the product did not have, and the
ceiling published here counted it. It exists now (`20261209090000_daily_summaries.sql`), at
one row per device per day and under 500 bytes measured with `pg_column_size`, which is
~0.18 MB per device per year. The v7 rollups create and fill it; the capacity harness loads
400 rows per device using the sub-500-byte row shape §14.3 specifies. It is **kept**, because
a month of history is the reason to store it at all — and it is the only family-scoped table
that grows without a horizon. `context_snapshots` (7 days) and `comms_metadata` (90 days)
are swept by the retention job; resolved alerts live 180 days.

Storage sizing — **measured**, not estimated, on `pgvector/pgvector:pg17` with the schema
dumped from the running stack. `tools/capacity/run.sh` regenerates that dump on every run,
because the previous numbers drifted from the schema they claimed to describe:

| Devices loaded | Total tables | Bytes per device |
|---:|---:|---:|
| 100 | 1,023 MB | 10,728,571 |

Per-table split at 100 devices:

| Table | Size | Share | Bytes per row |
|---|---:|---:|---:|
| `event_embeddings` (2,000/device) | 676 MB | 66.0% | 3,543 |
| `device_events` (2,000/device) | 151 MB | 14.7% | 789 |
| `usage_buckets` (3,600/device) | 118 MB | 11.6% | 345 |
| `daily_summaries` (400/device) | 20 MB | 1.9% | 511 |
| `audit_log` (200/device) | 8.8 MB | 0.9% | 453 |
| `comms_metadata` (100/device) | 5.3 MB | 0.5% | 546 |

Resulting ceiling on a 500 MB database: **≈49 devices**, with the 70% alarm at **≈34**.
The previous measurement (11.2 MB/device, ≈47) predated the 2026-12-18 hardening wave;
re-running the harness after it — which had become impossible until AUD-12's stray
`COMMENT ON POLICY` was stripped — adds the device-signed inventory's `device_sync_proofs`
row per device and trims the embedding split. `halfvec` is why this is 49 and not 27: the
vector and its HNSW entry both halve, taking the dominant row from 8,098 bytes to ~3,540.
`fillfactor = 90` on the live table adds roughly a tenth of its heap back, and is included —
the published number is the cost of the table as it ships, not of a table without the free
space that keeps a re-embed in place.

That replaces ≈168 devices (wrong by a factor of six) and then ≈27 (measured before
`halfvec`). The three earlier errors were omissions rather than arithmetic: a table that
never existed was counted; `event_embeddings` did not exist when the first measurement was
taken; and `device_events` gained `search_text`, a stored `tsvector` and two GIN indexes,
nearly doubling its cost per row. Semantic search is now 66.0% of the database on its own.

In practice 49 devices is 12–49 households, which still satisfies the promise that one
family can run this on the free tier indefinitely. It does not support a small user base,
and the old figure implied it did.

Levers, projected from the measured per-row costs — **re-run `tools/capacity/run.sh` before
quoting any of them**, since the numbers that were wrong before came from estimates:

| Lever | What it removes | Projected bytes/device | Devices at 500 MB |
|---|---|---:|---:|
| Drop the HNSW index | about 55% of the 7.1 MB embedding cost — measured on a 20,000-row bench: 31 MB heap against a 39 MB index; search is scoped to one family, where an exact scan takes milliseconds | 6.8 MB | **≈77** |
| Cap embeddings at 500 per device | 75% of the 7.1 MB embedding cost (keeps the most recent fifth of the searchable window) | 5.4 MB | **≈97** |
| A 384-dimension model | half the vector and roughly half its index; not decided here, and it changes ranking enough that the benchmark in §22.14 has to be re-run, not assumed | 7.2 MB | **≈73** |

The two are additive: capping at 500 *and* dropping the index projects to ≈118 devices.

The device, not the server, is the system of record for event history. That is consistent with the product's local-first stance and it means a parent export must come from the device for anything older than 72 hours.

### 19.5 Revised compliance posture (COPPA, California, under 13)

| Obligation | Implementation |
|---|---|
| Verifiable parental consent before collection | consent record stores method, timestamp, disclosure version, and scope; no collection before it |
| No child account with us | the device uses a pseudonymous anonymous auth user; the parent is the only identified party |
| Data minimization | no name, birthdate, email, photo, or contact list collected about the child |
| Parental review and deletion | parent can export and delete family data; deletion receipt records scope and counts |
| No behavioral advertising | no ad SDKs, no third-party analytics (§6) |
| No conditioning access on unnecessary data | optional modules are independently refusable; core controls work without location, notifications, or media |
| Retention limits | §19.4, enforced by job and audited |
| Breach response | documented runbook; notification duties reviewed before launch |
| Location and audio/video | off by default; audio/video must be initiated on-device, never remote-activated |

The plan's earlier "notification text off by default, precise location off by default, media deferred" posture now reads as a compliance requirement, not a preference.

### 19.6 Statements superseded

Where this section and earlier text disagree, this section wins:

- §12.6, §13.1, §13.6, §13.21 — function counts and the `verify-integrity` / `notify-fcm` requirements.
- §18.4–18.5 — Play Integrity as the attestation mechanism.
- §12.15 — "paid Supabase plan", "Play policy review", "crash reporting via Play vitals".
- §13.20 — the "free tier is a pilot ceiling" paragraph; the free tier is now the target.
- §12.9 — the retention table's raw-event rows are replaced by §19.4.
- §7 Phase 8 and §12.11 — Play submission, staged Play rollout, and Play policy review steps become "F-Droid repository publication + direct APK distribution", with the reproducible-build check replacing Play pre-launch reports.

### 19.7 Platform floor (decided)

| Setting | Value | Why |
|---|---|---|
| `minSdk` | **33** (Android 13) | raised from 31 by KB-S0-5A1 (R12-SC-08): v3 signature schemes, the API 33 notification/permission behaviour and the per-app `localeConfig` are all 33 features, and a floor of 31 advertised support nothing was tested on. The 31-era reasons (`dataExtractionRules`, Keystore attestation, scoped storage) are satisfied a fortiori |
| `compileSdk` | **37** | current Android generation; matches the target device |
| `targetSdk` | **36** | both local projects target 36; 37 behaviour changes are unexercised (§21.1) |
| JDK | 17 | AGP requirement |

Consequences to plan for rather than discover:

- `POST_NOTIFICATIONS` is present at the floor now (`minSdk 33`), so it is a runtime request rather than a conditional; foreground-service *types* (34+) still need runtime guards on an API 33 device, not just a manifest entry.
- `dataExtractionRules` is the only backup exclusion mechanism used; `fullBackupContent` is not relied on.
- `compileSdk 37` requires an AGP version that supports it — pin the toolchain set in Phase 2 and do not float it. Minor SDK revisions are targeted with `compileSdkMinor` (AGP 9): `compileSdk = 37` plus `compileSdkMinor = 2` selects `android-37.2`, which is what Compose 1.13 requires.
- Device matrix: the Flip6 on API 37 and an API 33 device, which is the floor. An API 31 emulator is no longer a supported target (KB-S0-5A1).

### 19.8 Attestation verification placement (decided)

`POST /attest` on the portal host, verified in Node, not in SQL and not in an Edge Function. Rationale and failure behaviour are in §19.3. The endpoint is unauthenticated but rate-limited, accepts only a certificate chain and app version, returns a short-lived signed token, and stores nothing but the resulting `device_attestations` row written by the enrollment RPC.

## 21. Planning close-out

Planning is complete when every decision is either made or named as an external dependency, and every technical claim is traced to a source or a test. This section is that record.

### 21.1 Decisions closed at planning
| Decision | Value | Rationale |
|---|---|---|
| Licence | **GPL-3.0-or-later** | F-Droid compatible; copyleft matches a privacy claim that depends on verifiable source |
| Product name | **Phone Diary** | matches the source macro package; no rename churn |
| `applicationId` / `namespace` | **`com.jeffers.phonediary`** | consistent with `com.jeffers.notimindlite` and `com.jeffers.pantrycraft`; collision check clean |
| Toolchain pin | **AGP 9.5.3, Kotlin 2.4.21, Gradle 9.9.4, JDK 17, compileSdk 37.2** | the set already compiling `compileSdk 37` on this host, updated to the newest stable releases |
| `compileSdk` | **37** | `android-37.0` installed locally |
| `targetSdk` | **36** | both existing projects target 36; 37 behavior changes are unexercised, and no Play deadline applies |
| `minSdk` | **33** | the floor KB-S0-5A1 raised from 31 (R12-SC-08), see §19.7 |
| Retention | 72 h / 2,000 rows events; 90 d usage; 400 d summaries | fits 500 MB permanently (§19.4) |
| Attestation | Key Attestation, verified on host | Play Integrity unavailable without Play (§19.1) |
| Blocking | Accessibility + visible block screen | decided, §19 |

`targetSdk` is the one value revised during finalization: §19.7 said 37, but no project on this host has exercised it, so the plan now pins 36 and records 37 as a later, tested step.

### 21.1b Decisions taken during implementation

These were made after planning, mostly in response to what building and running the
thing revealed. They are recorded here so the code and this document do not drift.

| Decision | Value | Why |
|---|---|---|
| Notification text | **Collected only with explicit consent, off by default**, enforced server-side | Other people's words on a child's phone are the most invasive thing this product can hold; a device claiming consent does not decide it — `rpc_ingest_events_v1` strips `text` when the consent row is absent |
| Deletion | **Deferred to legal review** | Deletion of a child's history raises questions (whose data, which copy, what survives) that should not be answered by an engineer late at night |
| F-Droid signing | **The existing `fdroid-repo-public` keystore** | One repository, one trust anchor, already serving two other apps |
| Portal diary visibility | **Everything collected, including location** once consented | A parent allowed to see "3h of Chrome" but not "was at school" is being given a partial truth |
| Next milestone | **Nothing queued; the remaining work is verification, not features** | The location collector was built after this row was written, and portal sessions (§13.11) are built. What is left needs hardware or an account: a real-GPS fix, and the third Google test user |
| Pause scope | **Determined by the policy**, not fixed in code | The device currently pauses managed apps only; families differ, and a pause is a rule the policy should state rather than a behaviour hard-coded here |
| Versioning and flavours | **Semantic version, `foss` only** | UnifiedPush removed the reason for a `gms` flavour; one build, one behaviour |
| Portal sessions | **Built (§13.11)** — `portal_sessions`, checked on every request | Tokens still ride in an HttpOnly cookie, but the cookie now names a revocable row with a 30-minute sliding idle window and a 12-hour ceiling. Deleting a cookie stops one browser; revoking a row stops the sign-in |
| Portal hosting | **This OCI host, behind the existing cloudflared tunnel** | The portal is small and already fits the host's operational model (systemd unit, tunnel route, Access policy) |

### 21.1c Home, and what "at home" means (decided)

**A parent declares home; the server never infers it.** The portal offers one place to
take it from — a location the phone actually reported, named with its age — and the
parent chooses to make that place home, with a radius they pick. Nothing clusters past
positions, weighs where a phone usually sleeps, or reverse-geocodes an address.

Why: the diary's promise is that it holds records, not conclusions. An inferred home is
a claim about a child's family life that no one stated, and it would be indistinguishable
in the page from one they did. A parent who has not set a home gets a panel that explains
how, not a guess.

Consequences:

- `family_home` holds one row per family, written only through
  `rpc_set_home_v1` / `rpc_clear_home_v1`, readable through `rpc_home_status_v1`.
- "At home" means within `radius_m` plus the fix's own accuracy; the accuracy is used
  because a 20 m fix cannot place a phone inside a 25 m circle honestly.
- A phone that has never reported a location has **no distance**, rather than zero — the
  difference between "we do not know" and "the phone is here" is the whole point.
- Clearing home leaves nothing behind, and the page says so.

### 21.2 Verification record

| # | Claim | Evidence | Result |
|---|---|---|---|
| 1 | Free tier: 500 MB DB, 1 GB storage, 5 GB egress, 50k MAU, 2 projects, pause after 7 days | Supabase pricing page | verified |
| 2 | Free tier has no automatic backups; `db dump` is the documented path | Supabase backups doc | verified |
| 3 | Custom domains are a paid add-on and are not for hosting frontends | Supabase custom-domains doc | verified |
| 4 | Edge Functions: 150 s wall (free), 2 s CPU, 256 MB, 150 s idle, 20/5 MB bundle, 100 functions | Supabase function-limits doc | verified |
| 5 | Direct Postgres is IPv6-only on free; shared pooler is IPv4 on 5432/6543 | Supabase connecting-to-Postgres doc | verified |
| 6 | Anonymous users are `authenticated` with an `is_anonymous` claim; no auto-cleanup; 30 sign-ins/hour/IP default | Supabase anonymous-auth doc | verified |
| 7 | `pg_net` is async and **beta** | Supabase pg_net doc | verified |
| 8 | Cron guidance: ≤ 8 concurrent jobs, ≤ 10 min each | Supabase cron doc | verified |
| 9 | SQLSTATE `PTxyz` maps to HTTP `xyz` | PostgREST errors doc | verified |
| 10 | PostgREST pagination is `limit`/`offset`/`Range`, not a cursor parameter | PostgREST pagination doc | verified |
| 11 | SQLCipher: AES-256-CBC, 4096-byte pages, per-page HMAC-SHA512, PBKDF2-HMAC-SHA512 256k | Zetetic SQLCipher design doc | verified |
| 12 | Android platform 37 present on this host | `$ANDROID_HOME/platforms` → `android-37.0` | verified |
| 13 | AGP 9.5.3 + Gradle 9.9.4 + Kotlin 2.4.21 + JDK 17 builds `compileSdk 37.2` | this repo's own `:app:assembleDebug` and unit tests | **verified directly** |
| 14 | `com.jeffers.phonediary` is unused | grep across projects; F-Droid metadata holds only notimindlite and pantrycraft | verified |
| 15 | Internal cross-references resolve | scripted §-scan over all docs: 76 references, 0 dangling | verified |
| 16 | Device ceiling on a 500 MB database | PostgreSQL 17 loaded with the shipping schema, 100 devices, `pg_total_relation_size` per table (`tools/capacity/run.sh`) | **measured**: 10.73 MB/device → ~49 devices; alarm at ~34. The earlier 19.1 MB/device figure predated `halfvec`, the 11.2 MB/device after it predated the 2026-12-18 hardening (device-signed inventory, snapshot vocabulary), and the 2.97 MB/device before that counted a table that never existed and predated semantic search (§19.4) |
| 17 | Attestation verification is implementable on the host | `portal/src/lib/attest.js` decodes the real `KeyDescription` and both `AuthorizationList`s, pins Google's two anchors by SPKI digest, and is exercised by 32 tests over chains built to the Keymaster schema | **implemented and tested** against synthetic chains; a chain produced by a real handset has not been captured yet |
| 18 | Migrations 0001–0004 apply and the grant floor holds on the hosted project | applied to `raqtetzymzzqskhukgzp`; grant/RLS queries and a cross-family isolation test run against it | **verified on Supabase** (see `supabase/README.md`) |
| 19 | Supabase grants API roles full rights on new `postgres`-owned tables | `pg_default_acl` inspection of the hosted project | **confirmed**; closed by `20261122001514_default_privileges.sql`, probe table now shows `NONE` |
| 20 | Local and hosted migration histories agree | `supabase migration list --remote` pairs 4↔4; `db push --dry-run --remote` reports `upToDate`; catalog fingerprint `5ef048fc…` identical on both | **verified after linking** |
| 36 | Screen text is an ordinary collection category | `rules.collection.required` may include `screen_text`; no separate consent prompt. Bounded by code: password fields skipped, blocked apps skipped, 2 KB cap, one capture per package per 20 s | Decided 2026-11-22. Required `canRetrieveWindowContent="true"` and a corrected disclosure — the old text promised the app *could not* capture the screen |
| 37 | Retention: 7-day default, 90-day maximum | `retention_settings`, enforced by a check constraint and by `rpc_set_retention_v1` | 91 days is rejected with `PT422` |
| 38 | The child sees the capture block list | `rpc_my_capture_policy_v1` (no arguments) and a section on the device's own screen | A block is a rule about the child, not a secret held from them |
| 39 | Export is available to parent and child | Planned §22.6 | The child's data is the child's |
| 36 | Capture intervals are policy values, not client constants | `rules.capture` — `screen_text_seconds` (10 s default, 5–600), `app_open_seconds` (10, 1–3600), `usage_reseed_seconds` (600, 60–3600), `sync_minutes` (15, 15–240); clamped on both device and server | **verified**: portal form shows and publishes them; `policy_capture_v1` returns them; 8 pgTAP assertions (defaults, clamps, range rejection) and 5 unit tests on the device parser |
| 35 | A pause is scoped by the policy, not by the guard | `rules.pause.scope` (`managed` \| `all`), validated; `PauseScope` decides exemptions, and `all` degrades to `managed` if no home app resolves | **verified on a device**: with no app rules and `scope: all`, Settings was blocked while the launcher stayed reachable and the keyboard was exempt |
| 41 | The 500 MB budget is enforced, and its alarms have two audiences | `job_offload_excess_v1` (newest 2,000 live events per device, blocked apps excluded), `rpc_ingest_events_v1` (`PT429` past 2,000 events in a rolling hour), `job_storage_circuit_breaker_v1` (75/85/95%), `job_check_device_heartbeats_v1` (>4 h, ≤5% battery suppressed), `job_check_job_liveness_v1` (three cadences); `alerts` is family-facing and RLS-scoped, `ops_alerts` is service-role only | **verified**: pgTAP `55`–`57` (53 assertions) plus `54` for the run bookkeeping; the breaker takes its byte count as an argument, so each band is proven at its boundary without filling 500 MB |
| 42 | A phone that stops checking in becomes a row, not a sentence computed while a page is open | `alerts` + `job_check_device_heartbeats_v1` every 10 minutes, deduplicated on a partial unique index, resolved automatically when the phone speaks again; acknowledged through `rpc_ack_alert_v1`, which is idempotent and audited (`ALERT_ACKNOWLEDGED`) | **verified**: pgTAP `56` (20 assertions) — silent seen, low battery suppressed, one row across repeated runs, cross-family `PT404`, client insert `42501`, resolution on return |
| 33 | Device identity is captured and displayed | `DeviceInfo` reports a whitelisted set; `rpc_update_device_info_v1` stores it in `devices.info` and keeps the read columns in step; `battery_pct` joined the whitelist with `usage_guardrails` | **verified on a device**: 16 fields stored for the Waydroid phone (manufacturer, model, brand, product, hardware, SDK 33, release 13, security patch, locale, timezone, screen, density, ABI, app version) |
| 34 | Location precision follows consent, and is coarsened before upload | `LocationPrecision.coarsen` on the device and a consent check in `rpc_ingest_events_v1` | **verified**: 16_location_precision (7 assertions) — rounded to two decimals and marked coarse without consent, kept exact with it; a unit test pins the device rule to the server's |
| 40 | **Coarse location verified end to end on a real device; precise location is unreachable** | The policy now requires `location`, the device samples, and the server stores `precision: "coarse"` with coordinates rounded to two decimals | **verified 2026-11-23** on the Waydroid device: `tools/publish-location-policy.sh` published revision 3 through the signed portal path, the phone reported `PD_LOCATION: sampling providers=[fused, passive]` and "fresh fix from passive", and one `LOCATION_SAMPLE` arrived as `39.53, -119.81 · coarse · is_mocked: true` — the exact coordinates 39.5296, −119.8138 rounded, with the mock flag preserved. The portal renders it as "approximate (~1 km)" behind a mock-location warning. **Precise location cannot be reached:** the collection form offers only `location`, and `ConsentStore.locationPreciseEnabled()` reads a preference that no code path writes — the app never calls `rpc_record_consent_v1` at all. The privacy default is therefore safe, and the consent path the design promises does not exist yet. |
| 31 | Full notification metadata is captured, de-duplicated, and grouped for display | `NotificationCollector` metadata set, `EventStore.appendOrReplace` keyed on `notification_key` with a content hash, `rpc_notification_digest_v1`, and the portal diary | **verified on a device**: three posts produced two queued events (a chat update replaced the earlier copy), and the stored rows carried key, title, text, channel, actions, and hash; the diary rendered both entries with their channel |
| 32 | `/health` reports which build is running and for how long | `version` from package.json, `commit` from git (or `PORTAL_COMMIT`), `started_at`, `uptime_seconds` | **verified**: `{"status":"ok","version":"0.1.0","commit":"bf1cc3017173","uptime_seconds":1,…}` |
| 30 | The notification listener works on a device, in both consent states | `DEBUG_EVENTS`/`DEBUG_CONSENT` plus a real notification via `cmd notification post`, then a sync | **verified on a device**: without consent the stored event was `notifications` with no text; after consent it was `notification_text` carrying title and text, and the local queue drained only after the server accepted |
| 28 | Notification text is collected only with explicit consent, and the server enforces it | `rpc_record_consent_v1` (append-only, enable-only) plus a consent check inside `rpc_ingest_events_v1` that strips `text` when absent | **verified**: 13_notification_consent — text stripped without consent, stored only after enablement, and withdrawal attempts rejected |
| 29 | A policy may require collection categories, and gaps stay visible | `rules.collection.required` validated against a fixed vocabulary; `device_collection_gaps` reports what is required but not consented | **verified**: 14_policy_collection (9 assertions) and the portal shows the requirement and the gap |
| 27 | A parent can pause a managed app independently of its budget | `PauseStore` + `pause`/`resume` in `CommandApplier`, time-boxed by the command's own expiry | **verified on a device**: budget 2 h let Settings open; a pause blocked it with the pause message and no ask button; a resume opened it again with zero block attempts |
| 26 | A child can act on the block screen, and a parent's answer takes effect | `time_requests` + `rpc_request_time_v1`/`rpc_resolve_time_request_v1`; device `CommandApplier` and `BonusStore` | **verified on a device**: block at budget 0 → asked 15 → approved 120 → command `applied` → Settings opened instead of the block screen |
| 25 | The device private key is not readable off the filesystem | `DeviceKeyVault` wraps the Ed25519 key with a non-exportable Keystore AES key (StrongBox attempted, TEE fallback); legacy plaintext enrollments migrate on first read | **verified on a device**: `StrongBox unavailable; using the TEE` then `unwrap=ok sign=64B verify=true plaintext_on_disk=false` |
| 24 | Enforcement measures the whole day, not just the time the guard happened to observe | `UsageLedger.setAtLeast` seeded from `UsageStatsManager` on service connect and every 10 minutes | **verified on a device**: guard seeded `com.android.settings=438s`; a budget of 378s then blocked immediately, where an unseeded ledger (0s) would not have |
| 23 | Limits are enforced on the device, not just recorded | `AppGuardService` + `UsageLedger` + `BlockActivity`, enabled on Waydroid with a published budget of 0 | **verified on a device**: `PD_GUARD: blocking com.android.settings`, block screen top-resumed with the app name and reason, Close returns to the launcher, reopening blocks again, and `aapt2` confirms `canRetrieveWindowContent=false` |
| 22 | The device verifies policy signatures rather than trusting the server | `rpc_fetch_policy_v1` now returns the canonical bytes, the key id, and the pinned public key; `PolicyApplier` verifies on-device and acknowledges the verdict | **verified on a device**: revision 1 `applied`, a revision with a tampered hash `hash_mismatch`, a revision with a bogus signature `signature_invalid` |
| 21 | UnifiedPush replaces FCM as the push path | `sign-policy`/`notify-push` functions; RFC 8291 known-answer test against the published Appendix A values; delivery test against a local server | **decided and implemented**: no Google account or service-account secret, payload is content-free, delivery verified including 5xx, 410, and connection-refused paths |

Also verified and repaired during this pass: the backend split had dropped the `## 13.` heading and its intro paragraph from every file; the §-scan caught it, and the text was restored from git history.

### 21.3 Residual risks and external dependencies

| Item | Status | Mitigation |
|---|---|---|
| COPPA/CCPA legal review | **external, outstanding** | no public release before written review; consent record design is ready for counsel |
| Key Attestation: real Android KeyDescription decode | the decoder reads every field Android documents (attestationVersion, security levels, challenge, `RootOfTrust`, `attestationApplicationId`, OS/patch levels) and is fed the same high-tag-number encoding keymaster uses; no chain from a physical handset has been captured and checked yet | capture one from the SM-F741U (`tools/attest/verify.mjs --chain …`) and add it as a fixture; decode failure already degrades to `security_level='unknown'`, not refusal |
| `targetSdk 37` migration | deferred | ship on 36, migrate after a full device pass |
| `pg_net` beta for email and keepalive | accepted risk | keepalive is also driven from the host `ops` timer; email failure degrades to in-app alerts |
| Device ceiling | measured at ~49 per 500 MB (10.73 MB/device) with the alarm at ~34; semantic search is 66% of it | re-measure after any schema, index or retention change with `tools/capacity/run.sh`; levers in §19.4 |
| Play Integrity unavailable | accepted consequence | attestation rests on Key Attestation; §18.10 limits re-stated |

### 21.4 Exit criteria to begin implementation

Planning is done; implementation starts when these are true:

1. this specification is committed and tagged `plan-v1`;
2. the four open decisions above are either resolved or consciously accepted by the owner;
3. Phase 0 spikes are scheduled: UsageStats gaps, Key Attestation verification, Accessibility blocking on API 31–37.

Everything else — schema, RPC bodies, sync envelope, retention math, release pipeline — is specified precisely enough to build without further design work.


## 24.1 The home answer may not exceed the evidence

"At home" is the most reassuring sentence the portal can say, so it is the one it must be
slowest to say.

A coarsened position (`precision: approximate`) is a grid roughly a kilometre across. The
collector reports a correspondingly large `accuracy_m` with it, and the first version of
the card decided with `distance <= radius + accuracy` — so the slack swallowed the radius
and **every coarsened fix read "At home"**, from the least reliable datum available. A fix
whose accuracy is wider than the circle was likewise taken as evidence of being inside it.

The rule now:

| Precision | Accuracy vs radius | Answer |
|---|---|---|
| `approximate` | any | **Can't tell** — the position cannot place a phone inside a circle measured in metres |
| `exact` | accuracy > radius | **Can't tell** — the doubt is bigger than the circle |
| `exact` | accuracy ≤ radius, distance ≤ radius | **At home** |
| `exact` | accuracy ≤ radius, distance > radius | **N m from home** |

Every answer is timestamped, and a sample older than two hours adds "that is the last
position the phone got, not where it is now". Classification is a pure function
(`homeAnswer` in `portal/src/views.js`) with unit tests, because the awkward cases — coarse,
imprecise, missing — are exactly the ones that get skipped when the logic lives inside a
template string.

## Multi-form-factor support (W10-02)

Three decisions are worth recording, because each is a place where the obvious answer is
wrong.

**The window is classified from the constraint the content is laid out in, not from the
display.** `androidx.compose.material3.windowsizeclass.calculateWindowSizeClass()` needs an
Activity and reports the display's metrics; a tablet in split screen is not that width, and a
foldable changes width without changing display. `PdResponsiveFrame` already measures
`maxWidth` inside its `BoxWithConstraints`, so the bucket is computed there once and provided
down the tree as `LocalPdWindowSizeClass`. The breakpoints stay Material 3's (600/840/1200/1600)
because they are also the numbers the visual matrix renders.

**The page widens at 840dp, from 600dp to 720dp, and no further.** A single column of body
text stops being readable long before a tablet's width, which is why the 600dp cap existed. But
a wide window is two columns rather than one long line, and a column needs to be about as wide
as the phone the cards were designed for: 720dp gives 672dp of content, two ~328dp columns at
the kit's 16dp gap. A third column is a content decision, not a space one — the widest thing
this app draws is a sentence about remaining time.

**A form factor is a claim by the phone; an attestation level is a verdict by the server.**
`devices.info` now carries `form_factor`, `window_size_class`, `telephony_capabilities`,
`fold_capable`, `freeform_windows`, `multi_user_posture`, `attestation_posture`, `fold_posture`
and `fold_posture_at`, all validated against closed vocabularies in
`20261209150000_form_factor_device_info.sql`, because a dashboard must never be asked to render
a word nobody defined. `attestation_posture` says what the Keystore *appears* to be backed by —
and reports `virtual` for an emulator or Waydroid — but it never replaces
`devices.attestation_level`, which is set from a verified certificate chain and is the only
statement with evidence behind it.

The multi-user posture is reported as `primary_of_many` / `secondary_user` / `managed_profile`
and not as "affiliated" or not: affiliation is a device-owner arrangement the public
`UserManager` API does not expose, and guessing it would turn a caution into a claim. Both
cases need the same warning, which the portal now prints.
