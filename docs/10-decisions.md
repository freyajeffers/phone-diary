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
| Push | polling by default; FCM optional where Play Services exist | Android/backend | behaviour identical without Play Services |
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
- **FCM requires Google Play Services.** A de-Googled device, and many F-Droid users, will not have it. Push becomes **optional**, not load-bearing.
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

This is weaker than Play Integrity against a compromised OS, and it is the honest ceiling without Play: a rooted device can still run a modified app that signs correctly with the enrolled key. §18.10's statement stands unchanged.

### 19.4 Revised retention for a permanent 500 MB database

Raw event history cannot live on the server at this size. The server keeps **derived state plus a short diagnostic buffer**; the device keeps the full local history.

| Data | Server retention | Notes |
|---|---|---|
| `device_events` | **72 hours AND ≤ 2,000 rows per device**, whichever is smaller | diagnostic window only, not history |
| `usage_buckets` | 90 days | small, one row per package per day |
| `daily_summaries` | 400 days | one row per device per day |
| `audit_log` | 2 years | tiny; never deleted |
| `alerts` | 180 days | |
| Media | 24 hours unless exported | |

Storage arithmetic that makes 500 MB workable:

- one `daily_summaries` row ≈ 1–2 KB → ~0.5 MB per device per year;
- one `usage_buckets` row ≈ 100 B × ~40 packages × 90 days ≈ 0.36 MB per device;
- 2,000 buffered events ≈ 0.5 MB per device;
- so roughly **1.5 MB per device steady state**, or ~300 devices at 500 MB before indexes and audit.

Indexes roughly double that; plan for **100–150 active devices** on the free tier, and alarm at 70%.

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
| `minSdk` | **31** (Android 12) | `dataExtractionRules`, modern Keystore/attestation behaviour, scoped storage maturity |
| `compileSdk` | **37** | current Android generation; matches the target device |
| `targetSdk` | **37** | no Play deadline applies, but targeting current keeps behaviour explicit |
| JDK | 17 | AGP requirement |

Consequences to plan for rather than discover:

- `POST_NOTIFICATIONS` (33+) and foreground-service types (34+) need runtime guards on API 31–32, not just a manifest entry.
- `dataExtractionRules` is the only backup exclusion mechanism used; `fullBackupContent` is not relied on.
- `compileSdk 37` requires an AGP version that supports it — pin the toolchain set in Phase 2 and do not float it.
- Device matrix: the Flip6 on API 37, one API 33 device, and an API 31 emulator. A 31 device is where the conditional code is actually exercised.

### 19.8 Attestation verification placement (decided)

`POST /attest` on the portal host, verified in Node, not in SQL and not in an Edge Function. Rationale and failure behaviour are in §19.3. The endpoint is unauthenticated but rate-limited, accepts only a certificate chain and app version, returns a short-lived signed token, and stores nothing but the resulting `device_attestations` row written by the enrollment RPC.
