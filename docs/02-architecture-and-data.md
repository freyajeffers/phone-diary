# Architecture and data model

> Part of the Phone Diary specification. Index: [README](../README.md) · §4, §5

## 4. Target architecture

### Repository layout

Create a new Git repository under `/home/freya/Projects/phone-diary` with:

```text
phone-diary/
├── android-app/                 # Kotlin, Compose, local enforcement and diary
├── portal/                      # server-rendered parent dashboard (self-hosted)
├── server/                      # shared policy, auth, and signing code + ops CLI
├── supabase/
│   ├── migrations/              # versioned SQL, forward-only
│   ├── functions/               # sign-policy required; notify-push optional
│   ├── tests/                   # pgTAP RLS and policy suites
│   └── config.toml              # auth and storage settings
├── contracts/                   # JSON Schemas, event taxonomy, policy schema
├── docs/                        # threat model, privacy, permissions, runbooks
├── scripts/                     # local development and verification entry points
├── CHANGELOG.md
├── AGENTS.md
└── README.md
```

### Android application

- Kotlin, Jetpack Compose, Material 3, Kotlin serialization.
- Room with SQLCipher or an equivalent encrypted local database; Android Keystore protects the database key.
- `WorkManager` for bounded sync, cleanup, summaries, and retryable uploads.
- `UsageStatsManager` for usage observation.
- `AccessibilityService` as the decided blocking mechanism (§19), behind a visible, explained consent flow; never for content scraping.
- `VpnService` only for the domain-filtering release, with a clear persistent disclosure and no traffic payload retention.
- `DevicePolicyManager`/managed-device APIs only for explicitly supported managed-device enrollment, not as a hidden bypass.
- `NotificationListenerService` only for the opt-in notification metadata module.
- `FusedLocationProvider`/sensor APIs only for independently consented context snapshots.
- Foreground services only where Android requires them, with correct types, notifications, start restrictions, and lifecycle cancellation.
- Constructor injection or a small explicit dependency graph; avoid adding a framework solely for convenience.
- Direct Boot support only for components proven to need pre-unlock operation; pre-unlock components use device-protected storage exclusively.

### Backend platform

**Supabase is the data and compute plane; only the portal, backups, and oversized exports are self-hosted.** Supabase provides Postgres, Auth, Storage, RLS, PostgREST, `pg_cron`, and Edge Functions on the free tier.

- **API surface:** PostgREST views for RLS-enforced reads and RPC functions for every mutation. One Edge Function is required for Ed25519 signing; push is optional. The portal is a self-hosted server-rendered app.
- **Database:** Postgres with RLS on every tenant table, family membership derived from `auth.uid()`. Policy revisions, consent records, events, and audit rows are written only by functions or security-definer RPCs.
- **Object storage:** private Storage buckets with `storage.objects` policies; short-lived signed URLs for exports and media.
- **Push delivery:** UnifiedPush called from an Edge Function as a wake-up only. The device registers with whichever distributor it installed; the payload is content-free (`{"v":1,"t":"sync"}`) and the device fetches and verifies signed commands itself. No child data reaches the distributor.
- **Scheduled work:** `pg_cron` invoking Edge Functions through `pg_net` for fanout, aggregation, retention, alert dedupe, and retry; the host handles only backups.
- **Observability:** Supabase logs, Postgres statistics, redacted structured function logs; no raw diary or event payloads in logs.
- **Environments:** local Supabase stack, staging project, production project; forward-only migrations; encrypted backups with restore drills.

Mechanisms, limits, and the full mapping are specified in §13.1.

### Parent dashboard

- Family/device overview.
- Policy editor with effective-time preview and conflict warnings.
- Usage and diary summaries with source/provenance labels.
- Pending requests and approvals.
- Permission/health diagnostics.
- Data export, retention, revoke-device, and delete-family controls.
- No default display of raw notification text, precise location, or media; these require a deliberate module enablement and access log.

## 5. Core data model

Every record has a stable ID, `family_id`, `device_id` where applicable, `created_at`, `observed_at` when different, `schema_version`, and provenance/status.

### Identity and authorization

- `users`
- `families`
- `family_memberships` (`owner`, `parent`, `child_view`, `support` with no default production support access)
- `devices` (platform, app version, key fingerprint, enrollment status, last check-in)
- `device_capabilities` and `device_permissions`
- `permission_consents` (capability, app-consent version, native permission/special-access state, requested/granted/denied timestamps, revocation state)
- `enrollment_sessions` and `revoked_credentials`

### Policy and enforcement

- `policies` (immutable revisions, effective interval, signer, status)
- `policy_app_rules` (package, mode, daily budget, category, exceptions)
- `policy_schedule_rules` (timezone-aware windows)
- `policy_domain_rules`
- `pause_commands` and `bonus_time_grants`
- `policy_acknowledgements`
- `enforcement_decisions` (allowed/blocked/degraded, rule ID, reason)

### Events and reports

- `device_events` with an enum taxonomy and a JSON payload validated against contracts.
- `usage_buckets` aggregated on-device; raw high-frequency events are bounded and separately retained.
- `diary_sessions`, `context_snapshots`, and `media_artifacts` only for enabled modules.
- `daily_summaries` derived from local events; every metric references its source window and completeness.
- `alerts` with severity, evidence references, status, and deduplication key.
- `audit_log` for authentication, policy changes, exports, approvals, access, revocation, and deletion.

### Event status vocabulary

Use explicit values: `observed`, `inferred`, `requested`, `accepted`, `started`, `completed`, `failed`, `cancelled`, `expired`, `unavailable`, `permission_denied`, `redacted`, and `not_collected`. Never interpret a request/action return as proof that a recording or upload succeeded.
