# Backend: Supabase platform, schema, API, policy, ingest

> Part of the Phone Diary specification. Index: [README](../README.md) · §13, §13.1, §13.2, §13.3, §13.4, §13.5, §13.6, §13.7, §13.8, §13.9, §13.12, §13.13, §13.14, §13.15, §13.16, §13.17, §13.18, §13.19, §13.20, §13.22

## 13. Backend and parent portal — implementation specification

Section 12 defines what the backend must do. This section defines how it is built, what its tables and routes are, how a policy travels from an editor form to an offline Android device, what the parent sees on each screen, and what evidence proves each of those things works.

### 13.1 Platform architecture

#### Platform split for the free tier

Supabase free tier is the **data plane**. It provides Postgres (500 MB), Auth (50k MAU), Storage (1 GB), RLS, and PostgREST. It does not provide automatic backups, custom domains, read replicas, or long-running compute, and a free project pauses after one week of inactivity.

**Rule: REST and RPC first; a function only when SQL cannot do the job.** PostgREST is the API. Reads are views, every mutation is a `security definer` RPC, and scheduled work is SQL run by `pg_cron`.

| Workload | Where | Why |
|---|---|---|
| Reads | PostgREST views + RLS | no compute required |
| Enrollment, heartbeat, ingest, policy fetch/ack, commands | RPC functions | one transaction, RLS-consistent, no extra hop |
| Aggregation, retention, alerting, keepalive | SQL functions run by `pg_cron` | no HTTP, no compute tier |
| Policy signing | Edge Function (`sign-policy`) | Postgres has no Ed25519 primitive |
| Push delivery | optional Edge Function (`notify-fcm`) | only where Play Services exist; polling is the default (§19.1) |
| Device attestation | Key Attestation verified in SQL | no Google servers; captured once at enrollment (§19.3) |
| Email alerts | `pg_net` from cron | static API key, no signing |
| Portal HTML | self-hosted | no custom domain on the free tier |
| `pg_dump` backups and restore drills | self-hosted | cannot run from SQL |

One Edge Function is required (policy signing); push is an optional accelerator. Everything else is REST, RPC, or cron.

| Concern | Mechanism | Notes |
|---|---|---|
| Relational store | Supabase Postgres | 500 MB budget, RLS on every table |
| Human auth | Supabase Auth | portal and Android both use it; the portal keeps its own session cookie |
| Device auth | anonymous Supabase user bound to a `devices` row | JWT carries `is_anonymous`; RLS keys on `auth.uid()` |
| Portal reads/writes | self-hosted portal → Postgres through the session pooler | RLS applies with the user's JWT |
| Device ingest | `rpc_ingest_events` / `rpc_ingest_usage` | batches of ≤500 in one transaction |
| Policy signing | `sign-policy` returns a signature; `rpc_publish_policy` stores it | key never touches SQL |
| Object storage | Supabase Storage, 1 GB | exports expire in 24 h; portal assets served by the host |
| Scheduled work | `pg_cron` running SQL functions directly | ≤8 concurrent jobs, ≤10 min each |
| Push | `notify-fcm` Edge Function | FCM v1 OAuth; tokens in `device_push_tokens` |
| Backups | host runs `supabase db dump` nightly plus Storage sync | mandatory on the free tier |

#### Non-negotiable platform rules

1. `service_role` never ships in the Android app or the portal bundle. It exists only inside Edge Functions and CI.
2. `anon` receives no grants on tenant tables. `authenticated` receives only the operations its policies allow.
3. Every table in an exposed schema has RLS enabled **and** its default grants revoked. A policy without a revoke is not a control.
4. Multi-statement privileged work runs inside one Postgres function or one Edge Function invocation, not as a client-side sequence.
5. Anything the client must not forge — policy revisions, enrollment, signing, deletion — is written by a security-definer function or an Edge Function, never by a direct table insert.
6. Business rules live in SQL functions and function code that are version-controlled, reviewed, and tested; they are not expressed as dashboard-only configuration.

#### Repository layout

```text
phone-diary/
├── android-app/                 # Kotlin, Compose
├── portal/                      # server-rendered parent dashboard (self-hosted)
│   ├── src/routes/
│   ├── src/views/
│   ├── src/lib/                 # db, auth, queries, formatting
│   └── public/                  # CSS and the small enhancement bundle
├── server/
│   ├── api/                     # device endpoints
│   ├── worker/                  # jobs, exports, notifications, backups
│   └── shared/                  # auth guard, tenant guard, signing, redaction
├── supabase/
│   ├── migrations/              # reviewed timestamped SQL
│   ├── seed.sql                 # synthetic local data only
│   ├── tests/                   # pgTAP RLS and policy suites
│   └── config.toml
├── ops/                         # systemd units, reverse proxy, backup scripts
├── contracts/                   # schemas, event taxonomy, policy schema
└── docs/
```

#### Service inventory

| Component | Type | Exposure | Responsibilities |
|---|---|---|---|
| `v_*` views | SQL views | `/rest/v1/<view>` | read models, RLS-filtered |
| `rpc_*` functions (~20) | SQL functions | `/rest/v1/rpc/<name>` | every mutation |
| `job_*` functions | SQL functions | not exposed | aggregation, retention, alerts, keepalive |
| `sign-policy` | Edge Function | `functions/v1/sign-policy` | Ed25519 signature over canonical bytes |
| `notify-fcm` | optional Edge Function | `functions/v1/notify-fcm` | push wake-ups where Play Services exist |
| Key Attestation check | SQL, inside `rpc_enroll_device_v1` | none | verifies the device certificate chain once (§19.3) |
| `portal` | Node 22 (Next standalone) or Bun | `portal.<domain>` | SSR pages, forms, session cookie |
| `ops` | Node/Python CLI on a timer | none | `db dump`, restore drill, large exports |

The RPC catalog is specified in §13.6.

#### Free-tier limits that shape the design

| Limit | Free-tier value | Consequence |
|---|---|---|
| Database size | 500 MB | raw events 7–14 days, aggregate early, alarm at 70% |
| File storage | 1 GB | exports expire in 24 h, media off by default |
| Egress | 5 GB per month | cache portal assets, no large media downloads |
| Active projects | 2 | staging and production only; local stack for development |
| Project pausing | after 1 week of inactivity | daily keepalive request, alert on failure, documented unpause |
| Backups | none automatic | nightly `supabase db dump` off-site, weekly restore drill |
| Custom domain | paid add-on | portal and API keep their own domain; Supabase URL stays internal |
| Edge Function wall clock | 150 s | only signing and push use a function |
| Edge Function CPU | 2 s | pushes SQL work into RPC instead |
| Cron guidance | docs recommend ≤ 8 concurrent jobs, ≤ 10 min each | chunk work so no run approaches 10 min |
| Direct Postgres | IPv6 only | use the session pooler from the host |

#### Connection strategy

- PostgREST and RPC calls use the managed pooler; a call inherits one connection for its transaction.
- Edge Functions use the **transaction pooler** on 6543 with prepared statements disabled.
- The portal and ops process use the **session pooler** on 5432 because direct connections are IPv6-only on the free tier.
- Migrations and `db dump` run from the host through the session pooler or the Supabase CLI.
- A function opens one client per invocation and closes it; the portal keeps one bounded pool for its lifetime.
- Batch jobs commit in chunks and never hold a transaction open across a network call.

### 13.2 Database schema

Postgres 16+. All tables carry `created_at timestamptz not null default now()`. Every family-scoped table carries `family_id uuid not null` even when it is reachable through a parent row, because it makes row-level security and index design uniform. Primary keys are UUIDv7 where ordering matters, UUIDv4 elsewhere.

#### Identity and tenancy

```sql
create table users (
  id uuid primary key,
  email_verified boolean not null default false,
  display_name text not null,
  locale text not null default 'en-US',
  timezone text not null default 'UTC',
  created_at timestamptz not null default now(),
  disabled_at timestamptz
);

create table families (
  id uuid primary key,
  name text not null check (length(name) between 1 and 80),
  created_by uuid not null references users(id),
  plan text not null default 'free',
  data_region text not null default 'us',
  deletion_state text not null default 'active'
    check (deletion_state in ('active','pending_deletion','deleted')),
  created_at timestamptz not null default now()
);

create table family_memberships (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  user_id uuid not null references users(id),
  role text not null check (role in ('owner','parent','viewer')),
  status text not null default 'active'
    check (status in ('invited','active','suspended','removed')),
  invited_by uuid references users(id),
  accepted_at timestamptz,
  unique (family_id, user_id)
);

create table family_invites (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  email text not null,
  role text not null check (role in ('parent','viewer')),
  token_hash bytea not null,
  expires_at timestamptz not null,
  accepted_at timestamptz,
  revoked_at timestamptz,
  created_by uuid not null references users(id)
);
```

#### Devices and enrollment

```sql
create table devices (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  user_id uuid references auth.users(id),   -- anonymous or linked auth user
  nickname text not null,
  platform text not null default 'android',
  app_version text,
  os_version text,
  model text,
  public_key_pem text not null,
  key_fingerprint text not null,
  enrollment_state text not null default 'pending'
    check (enrollment_state in ('pending','active','revoked','wiped')),
  last_seen_at timestamptz,
  last_policy_revision integer,
  last_sync_seq bigint not null default 0,
  policy_state text not null default 'none'
    check (policy_state in ('none','active','stale','rejected')),
  revoked_at timestamptz,
  revoked_by uuid references users(id),
  created_at timestamptz not null default now(),
  unique (family_id, key_fingerprint)
);

create unique index devices_user_id_key on devices (user_id) where user_id is not null;

create table enrollment_sessions (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  code_hash bytea not null,
  created_by uuid not null references users(id),
  expires_at timestamptz not null,
  consumed_at timestamptz,
  device_id uuid references devices(id),
  attempts integer not null default 0
);

create table device_capabilities (
  device_id uuid not null references devices(id) on delete cascade,
  capability text not null,
  state text not null
    check (state in ('granted','denied','limited','unavailable','not_requested','policy_restricted')),
  checked_at timestamptz not null,
  primary key (device_id, capability)
);

create table permission_consents (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  category text not null,
  disclosure_version integer not null,
  enabled boolean not null,
  source text not null check (source in ('onboarding','settings','server_policy')),
  native_state text,
  granted_at timestamptz,
  revoked_at timestamptz,
  created_at timestamptz not null default now()
);
create index on permission_consents (device_id, category, created_at desc);
```

Consent rows are append-only. The current effective consent is the latest row per `(device_id, category)`; a partial unique index or a view provides that projection.

#### Policy

```sql
create table policies (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  current_revision integer not null default 0,
  status text not null default 'draft'
    check (status in ('draft','validated','published','superseded','retired')),
  created_by uuid not null references users(id),
  updated_at timestamptz not null default now()
);

create table policy_revisions (
  id uuid primary key,
  policy_id uuid not null references policies(id) on delete cascade,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  revision integer not null,
  body jsonb not null,                 -- validated rule tree
  envelope jsonb not null,             -- signed canonical document
  body_sha256 text not null,
  signature text not null,
  signing_key_id text not null,
  effective_from timestamptz not null,
  expires_at timestamptz,
  published_by uuid not null references users(id),
  published_at timestamptz not null default now(),
  superseded_at timestamptz,
  unique (policy_id, revision)
);
create index on policy_revisions (device_id, revision desc);

create table policy_acknowledgements (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  revision integer not null,
  result text not null check (result in ('applied','rejected','superseded')),
  reason_code text,
  acknowledged_at timestamptz not null default now()
);
```

Rule storage inside `body` is documented by `POLICY_SCHEMA.md`; the columns exist so policy listing, fanout, and conflict checks do not require parsing every envelope.

#### Commands

```sql
create table commands (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  kind text not null check (kind in ('pause','resume','bonus_time','data_request','deletion','policy_refresh')),
  payload jsonb not null,
  nonce uuid not null,
  issued_by uuid references users(id),
  issued_at timestamptz not null default now(),
  expires_at timestamptz not null,
  state text not null default 'queued'
    check (state in ('queued','delivered','applied','rejected','expired','cancelled')),
  applied_at timestamptz,
  rejection_code text,
  unique (device_id, nonce)
);

create table command_deliveries (
  id uuid primary key,
  command_id uuid not null references commands(id) on delete cascade,
  transport text not null check (transport in ('fcm','poll','email')),
  attempt integer not null,
  result text not null,
  detail_code text,
  attempted_at timestamptz not null default now()
);
```

#### Ingested data

```sql
create table device_events (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  event_id uuid not null,
  event_type text not null,
  schema_version integer not null,
  observed_at timestamptz not null,
  recorded_at timestamptz not null,
  received_at timestamptz not null default now(),
  timezone text,
  status text not null,
  source text not null,
  consent_category text,
  consent_version integer,
  policy_revision integer,
  payload jsonb not null,
  prev_hash text not null,
  entry_hash text not null,
  retention_expires_at timestamptz not null,
  unique (device_id, event_id)
);
create index on device_events (family_id, observed_at desc);
create index on device_events (retention_expires_at);

create table event_rejections (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  event_id uuid,
  reason_code text not null,
  detail text,
  rejected_at timestamptz not null default now()
);

create table usage_buckets (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  local_date date not null,
  timezone text not null,
  package_name text not null,
  category text,
  foreground_seconds integer not null check (foreground_seconds >= 0),
  source text not null check (source in ('usage_stats','device_report','estimated')),
  completeness text not null check (completeness in ('complete','partial','estimated')),
  last_sync_at timestamptz,
  unique (device_id, local_date, package_name, source)
);

create table daily_summaries (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  local_date date not null,
  timezone text not null,
  total_foreground_seconds integer not null,
  top_apps jsonb not null,           -- [{package, seconds, category}]
  completeness text not null,
  aggregation_version integer not null,
  computed_at timestamptz not null default now(),
  unique (device_id, local_date, aggregation_version)
);
```

#### Portal operations

```sql
create table audit_log (
  id uuid primary key,
  family_id uuid references families(id) on delete set null,
  actor_type text not null check (actor_type in ('user','device','system','operator')),
  actor_id uuid,
  action text not null,
  target_type text,
  target_id uuid,
  request_id text,
  ip_hash bytea,
  detail jsonb not null default '{}'::jsonb,  -- redacted, never content
  prev_hash text not null,
  entry_hash text not null,
  created_at timestamptz not null default now()
);
create index on audit_log (family_id, created_at desc);

create table exports (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  requested_by uuid not null references users(id),
  scope jsonb not null,
  format text not null check (format in ('jsonl_zip','csv_zip')),
  state text not null default 'queued'
    check (state in ('queued','running','ready','expired','failed','cancelled')),
  object_key text,
  size_bytes bigint,
  sha256 text,
  expires_at timestamptz,
  completed_at timestamptz,
  error_code text
);

create table deletion_jobs (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  requested_by uuid not null references users(id),
  scope text not null check (scope in ('events','media','device','family')),
  target_id uuid,
  state text not null default 'queued'
    check (state in ('queued','running','awaiting_device','completed','partially_completed','failed')),
  counts jsonb not null default '{}'::jsonb,
  requested_at timestamptz not null default now(),
  completed_at timestamptz
);

create table idempotency_keys (
  key text primary key,
  family_id uuid not null,
  route text not null,
  request_fingerprint text not null,
  response_status integer not null,
  response_body jsonb not null,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null
);

create table server_signing_keys (
  key_id text primary key,
  algorithm text not null default 'Ed25519',
  public_key_pem text not null,
  private_key_ref text not null,      -- secret-manager reference, never the key
  state text not null check (state in ('active','rotating','retired')),
  created_at timestamptz not null default now(),
  retired_at timestamptz
);
```

#### Storage and push

```sql
create table device_push_tokens (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  token text not null,
  platform text not null default 'android',
  created_at timestamptz not null default now(),
  last_used_at timestamptz,
  revoked_at timestamptz,
  unique (device_id, token)
);

create table alerts (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid references devices(id) on delete cascade,
  kind text not null,
  severity text not null check (severity in ('info','warning','critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open','acknowledged','resolved')),
  evidence jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  resolved_at timestamptz,
  unique (family_id, dedupe_key, created_at)
);
```

Buckets are created by migration, never by the dashboard:

| Bucket | Public | Contents | Policy |
|---|---|---|---|
| `exports` | no | encrypted export archives | requester reads own export; functions write |
| `media` | no | request-scoped captures, if enabled | family member with active consent; expiry enforced |
| `assets` | yes | hashed portal CSS/JS | read-only |

Storage policies reuse the same helpers, for example `(storage.foldername(name))[1] = family_id::text and public.is_family_member(family_id)`.

### 13.3 Multi-tenancy and row-level security

Supabase exposes Postgres directly, so authorization is enforced in the database, not only in application code. Four layers, all required:

1. **Grants.** Revoke the default `anon` and `authenticated` grants on every tenant table. A policy does not remove a grant; both must be set.
2. **Policies.** Every tenant table filters on family membership derived from `auth.uid()`, never from a client-supplied `family_id`.
3. **Helper functions.** Membership checks live in one `stable` SQL function so policy logic is reviewed once and indexed once.
4. **Function boundary.** Edge Functions and security-definer RPCs re-check the same rules; `service_role` bypasses RLS and is therefore restricted to named privileged operations.

```sql
-- helper: one definition, used by every policy
create or replace function public.is_family_member(target_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
  );
$$;

-- helper: role check for privileged writes
create or replace function public.has_family_role(target_family uuid, allowed text[])
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
      and m.role = any(allowed)
  );
$$;

alter table public.devices enable row level security;

-- read-only for API roles: every write goes through an RPC (§17)
revoke all on public.devices from anon, authenticated;
grant select on public.devices to authenticated;

create policy devices_read on public.devices
  for select to authenticated
  using (public.is_family_member(family_id));

-- deliberately no insert/update/delete policy
```

Rules:

- Policies call `(select auth.uid())` or a wrapped helper, not bare `auth.uid()` in a hot predicate, so the planner evaluates it once per statement.
- Security-definer functions pin `search_path` and live in `public`; they never accept a caller-supplied user id.
- Recursive policies are avoided by routing membership checks through the helper rather than a self-referencing subquery on `family_memberships`.
- `service_role` is used only by Edge Functions performing a specific privileged action, and that action is named in the audit log.
- Cross-family reads return no rows or `404`; the API never confirms that another family's identifier exists.
- Every table has indexes supporting its policy predicate (`family_memberships(user_id, family_id)`, `devices(family_id)`, and the same for each tenant table).
- `supabase test db` runs pgTAP suites that attempt every table operation as: a member of family A, a member of family B, an `anon` caller, and a revoked device.

### 13.4 Authorization matrix

| Action | owner | parent | viewer | device | operator | worker |
|---|---|---|---|---|---|---|
| Create/rename family | yes | no | no | no | no | no |
| Invite adult | yes | yes | no | no | no | no |
| Remove adult | yes | self only | no | no | no | no |
| Transfer ownership | yes | no | no | no | no | no |
| Create enrollment session | yes | yes | no | no | no | no |
| Revoke device | yes | yes | no | self | no | no |
| Read device health | yes | yes | yes | self | redacted | internal |
| Read usage summaries | yes | yes | yes | self | no | internal |
| Read raw events | yes | yes | no | self | no | internal |
| Read notification metadata | yes | yes | no | self | no | internal |
| Read media | yes | yes | no | self | no | no |
| Publish policy | yes | yes | no | no | no | no |
| Issue pause/bonus | yes | yes | no | no | no | no |
| Approve data request | yes | yes | no | no | no | no |
| Start export | yes | yes | no | no | no | no |
| Delete family data | yes | no | no | no | no | no |
| Read audit log | yes | own actions | own actions | own actions | break-glass | internal |
| Rotate signing key | no | no | no | no | platform | internal |

Step-up re-authentication (fresh MFA within five minutes) is required for: invite acceptance as owner, ownership transfer, device revoke-all, export containing Class C/D data, family deletion, signing-key rotation, and adding a new adult.

### 13.5 API conventions

- Base path is `/rest/v1`. RPC names carry a version suffix (`rpc_ingest_events_v1`); a breaking change ships a new name, never a mutated one.
- All timestamps are RFC 3339 UTC with `Z`; local dates are separate `date` fields with an explicit `timezone`.
- Requests and responses are JSON except ingest batches, which accept `application/x-ndjson` for streaming.
- Mutations take `p_idempotency_key`; replaying a key with a different body raises `PT409`.
- Pagination is keyset: `?order=observed_at.desc&observed_at=lt.<timestamp>&limit=50`. PostgREST reports the range in `Content-Range`; `offset` is not used on large tables.
- Filtering is bounded by what a view exposes; an unknown column is rejected by PostgREST rather than silently ignored.
- Concurrency is explicit: mutating RPCs take `p_expected_revision`; a mismatch raises `PT412 STALE_REVISION`.
- Rate limits are enforced in SQL (`rate_limits` plus `consume()`), because PostgREST has no per-route limiter. The function raises SQLSTATE `PT429`, which PostgREST maps to HTTP 429.
- Errors use the PostgREST shape `{code, message, details, hint}`; `code` is the stable contract and `message` is never surfaced raw to a user.
- The portal and host services set `X-Request-Id`; PostgREST does not, so RPCs accept `p_request_id` where correlation matters.
- Batch responses are per-item: `{"accepted": [...], "rejected": [{"index": 7, "code": "SCHEMA_INVALID"}]}`. A partial success is never reported as a total failure.

Error codes are a closed set: `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `VALIDATION_FAILED`, `POLICY_CONFLICT`, `STALE_REVISION`, `IDEMPOTENCY_MISMATCH`, `RATE_LIMITED`, `QUOTA_EXCEEDED`, `CONSENT_REQUIRED`, `DEVICE_REVOKED`, `SCHEMA_UNSUPPORTED`, `CONFLICT_STATE`, `INTERNAL`.

### 13.6 Endpoint contracts

The tables below describe the logical API surface. Mechanism mapping:

| Surface | Mechanism | Endpoint |
|---|---|---|
| Read models (lists, detail, reports) | PostgREST views | `GET /rest/v1/<view>` |
| Every mutation (enroll, ingest, policy, commands, export, delete) | RPC | `POST /rest/v1/rpc/<name>` |
| Signed policy bytes | Edge Function | `POST /functions/v1/sign-policy` |
| Push wake-ups | Edge Function | `POST /functions/v1/notify-fcm` |
| Device attestation | SQL, inside `rpc_enroll_device_v1` | Key Attestation chain, verified once (§19.3) |
| Media and exports | Storage signed URL | short-lived URL |

Clients hold **no** INSERT/UPDATE/DELETE grant on tenant tables. Reads go through views, writes go through RPC, and the grant surface is the function list.

#### RPC catalog

Every function is `security definer`, pins `search_path`, is revoked from `public`/`anon`, and is granted only to the intended role.

| Function | Caller | Purpose |
|---|---|---|
| `rpc_create_family_v1(name)` | parent | create family + owner membership + audit |
| `rpc_invite_member_v1(family_id, email, role)` | owner/parent | create invite token hash, send email |
| `rpc_accept_invite_v1(token)` | invitee | verify email match, join family |
| `rpc_remove_member_v1(family_id, user_id)` | owner / self | end membership |
| `rpc_rename_device_v1(device_id, nickname)` | owner/parent | rename device |
| `rpc_create_enrollment_v1(family_id, ttl_seconds)` | owner/parent | one-time code + QR payload |
| `rpc_revoke_device_v1(device_id)` | owner/parent | revoke, invalidate commands |
| `rpc_save_policy_draft_v1(device_id, body)` | owner/parent | store draft, return revision |
| `rpc_validate_policy_v1(device_id, body)` | owner/parent | structural and semantic issues |
| `rpc_policy_canonical_v1(device_id, body)` | owner/parent | canonical JSON + SHA-256 for signing |
| `rpc_publish_policy_v1(device_id, expected_revision, body, signature, key_id)` | owner/parent | atomic publish + fanout enqueue |
| `rpc_issue_command_v1(device_id, kind, payload, ttl_seconds)` | owner/parent | pause, bonus, data request |
| `rpc_cancel_command_v1(command_id)` | issuer | cancel while queued |
| `rpc_request_export_v1(scope, format)` | owner/parent | queue export job |
| `rpc_request_deletion_v1(scope, target_id)` | owner | queue deletion job |
| `rpc_ack_alert_v1(alert_id)` | owner/parent | acknowledge alert |
| `rpc_enroll_device_v1(code, public_key, model, os_version, app_version)` | anonymous device | bind `auth.uid()` to a device row |
| `rpc_heartbeat_v1(state)` | device | last-seen, capabilities, policy state |
| `rpc_sync_v1(envelope, idempotency_key)` | device | batched events, usage, acks, and media manifest in one call; returns policy and commands (§16) |
| `rpc_ingest_events_v1(batch)` | device | validate + idempotent insert ≤500 |
| `rpc_ingest_usage_v1(batch)` | device | upsert ≤200 buckets |
| `rpc_fetch_policy_v1()` | device | signed envelope at current revision |
| `rpc_ack_policy_v1(revision, result, reason_code)` | device | record apply/reject |
| `rpc_fetch_commands_v1()` | device | pending, non-expired commands |
| `rpc_ack_command_v1(command_id, state, rejection_code)` | device | command state transition |
| `job_aggregate_day(device_id, local_date)`, `job_retention()`, `job_alerts()`, `job_keepalive()`, `job_email_digest()` | `pg_cron` | scheduled work, never exposed |

Function rules:

1. First statement resolves the caller: `auth.uid()` must map to an active membership or an active device; otherwise raise `PT403`.
2. Mutations take `p_idempotency_key text` and check `idempotency_keys` inside the same transaction.
3. Success returns `jsonb` with explicit fields; failure raises a SQLSTATE from the closed set in §13.5.
4. A function never trusts a `family_id` or `device_id` argument without re-deriving the caller's scope.
5. Device functions additionally require `auth.jwt()->>'is_anonymous' = 'true'` and an active `devices` row for `auth.uid()`.

#### Auth and session

| Method | Path | Notes |
|---|---|---|
| `POST` | `/v1/auth/session` | exchanges OIDC code, sets session cookie, returns principal |
| `POST` | `/v1/auth/refresh` | rotates refresh token; reuse detection revokes the family of tokens |
| `POST` | `/v1/auth/logout` | revokes current session |
| `GET` | `/v1/auth/sessions` | lists active sessions with device/last-seen |
| `DELETE` | `/v1/auth/sessions/{id}` | revokes one session |
| `POST` | `/v1/auth/step-up` | fresh MFA, returns short-lived step-up claim |

```json
// GET /v1/me
{
  "user": {"id": "...", "display_name": "Freya", "timezone": "America/Los_Angeles"},
  "families": [
    {"id": "...", "name": "Jeffers", "role": "owner", "device_count": 2}
  ],
  "step_up_valid_until": "2026-11-21T23:05:00Z"
}
```

#### Families and members

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/families` | `{name}`; creator becomes owner |
| `GET` | `/v1/families/{id}` | summary with device and member counts |
| `PATCH` | `/v1/families/{id}` | `{name}`; owner only |
| `GET` | `/v1/families/{id}/members` | members with roles and status |
| `POST` | `/v1/families/{id}/invites` | `{email, role}`; sends email, returns invite id and expiry |
| `POST` | `/v1/invites/{token}/accept` | accepts; requires matching verified email |
| `DELETE` | `/v1/families/{id}/members/{userId}` | owner, or self-removal |
| `POST` | `/v1/families/{id}/transfer-ownership` | `{target_user_id}`; step-up required |

#### Devices and enrollment

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/enrollment-sessions` | `{expires_in_seconds}`; returns code, QR payload, expiry |
| `POST` | `/v1/enrollment-sessions/{id}/complete` | device public key, model, os, app version |
| `GET` | `/v1/devices` | family-scoped list with health |
| `GET` | `/v1/devices/{id}` | detail incl. capabilities and policy state |
| `PATCH` | `/v1/devices/{id}` | `{nickname}` |
| `POST` | `/v1/devices/{id}/revoke` | step-up for revoke-all scope |
| `GET` | `/v1/devices/{id}/capabilities` | last reported permission/consent state |

```json
// POST /v1/enrollment-sessions  -> 201
{
  "id": "es_...",
  "code": "K7QP-2M4X",
  "qr_payload": "phonediary://enroll?session=es_...&code=K7QP-2M4X",
  "expires_at": "2026-11-21T23:15:00Z",
  "created_by": "user_..."
}
```

#### Policy

| Method | Path | Body / notes |
|---|---|---|
| `GET` | `/v1/devices/{id}/policy` | current draft and published revision metadata |
| `PUT` | `/v1/devices/{id}/policy/draft` | full rule tree; validates without publishing |
| `POST` | `/v1/devices/{id}/policy/validate` | returns errors, warnings, and conflicts |
| `POST` | `/v1/devices/{id}/policy/preview` | returns computed schedule/budget effects for a date range |
| `POST` | `/v1/devices/{id}/policy/publish` | requires `If-Match: revision`; signs and fans out |
| `GET` | `/v1/devices/{id}/policy/revisions` | revision history with ack state |
| `GET` | `/v1/devices/{id}/policy` (device auth) | returns the signed envelope for the device |
| `POST` | `/v1/devices/{id}/policy/ack` | `{revision, result, reason_code}` |

Validation errors are structured so the editor can point at a field:

```json
{
  "error": {
    "code": "VALIDATION_FAILED",
    "request_id": "req_...",
    "retryable": false,
    "details": {
      "issues": [
        {"path": "rules.schedules[1].end_local", "code": "OVERLAP", "message": "Overlaps schedule[0] on Mon-Fri", "severity": "error"},
        {"path": "rules.apps[3].daily_budget_seconds", "code": "SUSPICIOUSLY_LOW", "message": "Under 5 minutes", "severity": "warning"}
      ],
      "conflicts": [{"rule_ids": ["sch_1", "sch_2"], "resolution": "priority:sch_1"}]
    }
  }
}
```

#### Commands

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/commands` | `{kind, payload, ttl_seconds}`; returns command id and expiry |
| `GET` | `/v1/devices/{id}/commands?state=queued` | device auth; pending, non-expired commands |
| `POST` | `/v1/commands/{id}/ack` | `{state, rejection_code}` |
| `POST` | `/v1/commands/{id}/cancel` | issuer, only while queued/delivered |

#### Ingest

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/events:batch` | NDJSON or JSON array; ≤500 events or 1 MB |
| `POST` | `/v1/devices/{id}/usage:batch` | ≤200 buckets |
| `POST` | `/v1/devices/{id}/heartbeat` | minimal health payload, cheap and frequent |

#### Reports, exports, deletion, audit

| Method | Path | Notes |
|---|---|---|
| `GET` | `/v1/families/{id}/reports/daily?from=&to=&device_id=` | ≤92-day range |
| `GET` | `/v1/devices/{id}/usage?from=&to=&granularity=day\|hour` | completeness included |
| `GET` | `/v1/families/{id}/audit?from=&to=&action=` | family-visible actions |
| `POST` | `/v1/families/{id}/exports` | `{scope, format}`; async |
| `GET` | `/v1/exports/{id}` | state, size, checksum, expiry |
| `GET` | `/v1/exports/{id}/download` | short-lived signed URL, step-up for Class C/D |
| `POST` | `/v1/families/{id}/deletion` | `{scope, target_id}`; step-up |
| `GET` | `/v1/deletion/{id}` | job state and non-content counts |

### 13.7 Policy publishing workflow

```text
draft (editable)
  -> validate (structural + semantic)
  -> preview (computed effects, conflicts)
  -> publish (If-Match revision)
      -> canonicalize + hash
      -> sign with active server key
      -> insert revision N (immutable)
      -> update policy.current_revision
      -> enqueue fanout job
      -> audit PUBLISH_POLICY
  -> fanout (push wake-up + poll fallback)
  -> device fetch / apply / ack
  -> ack recorded; policy_state updated
```

#### Validation invariants

- revision must be `current_revision + 1`;
- effective window must be non-empty and start in the future or now, not the past beyond a tolerance;
- budgets are `0 <= seconds <= 86400`;
- schedules use valid local times and known IANA timezones;
- cross-midnight windows are explicit intervals, not implicit;
- no duplicate package rule; category and package rules may coexist with documented precedence;
- domain patterns are validated and reject malformed wildcards;
- exception lists must always include emergency calling;
- payload must reference only known rule schema versions;
- total rule count and serialized size are bounded.

#### Canonicalization and signing

Sign a deterministic serialization: sorted keys, normalized whitespace, explicit null handling, and no float ambiguity. Store `body_sha256` over the canonical body and sign the envelope containing `policy_id`, `revision`, `device_id`, `issued_at`, `effective_from`, `expires_at`, and the body hash. The device verifies signature, audience, revision monotonicity, and clock window before applying.

#### Rollback

There is no "unpublish." Rolling back means publishing a new revision that restores previous rules, with an audit note and optional expiry. Retired revisions stay queryable for audit but are never served.

#### Schema evolution

Policy and event schemas carry an integer version. The server accepts a documented N-2 window of client schema versions, and the client rejects unknown major versions with a visible diagnostic. Removing or renaming a field requires a new major version and a migration plan; adding optional fields is a minor change.

### 13.8 Ingest pipeline

Ingest is `rpc_ingest_events_v1(batch jsonb)` and `rpc_ingest_usage_v1(batch jsonb)`. Each takes a JSON array, validates and inserts inside one transaction, and returns per-item results.

`rpc_sync_v1` (§16) is the batched entry point: it calls the same per-collection logic in a fixed order and returns one combined result. The single-collection functions remain for retry, diagnostics, and tests.

#### Limits

| Limit | Value | Enforcement |
|---|---|---|
| Events per batch | 500 | reject `413` |
| Bytes per batch | 1 MB | reject `413` |
| Buckets per batch | 200 | reject `413` |
| Accepted schema versions | current and previous two | reject `SCHEMA_UNSUPPORTED` |
| Events per device per day | configured quota, default 100k | `429 QUOTA_EXCEEDED` with `Retry-After` |
| Heartbeats per device per hour | 12 | coalesced or `429` |
| Event age | ≤ 30 days | reject `EVENT_TOO_OLD` |

#### Processing order

1. authenticate device and resolve `family_id` server-side;
2. verify batch envelope: count, size, schema version, monotonic batch sequence;
3. begin transaction, `set local app.family_id`;
4. insert events with `on conflict (device_id, event_id) do nothing`;
5. classify conflicts: duplicate (silent success) versus payload mismatch (reject with code);
6. validate each event's consent category against the current consent projection; drop or reject disallowed categories and record the reason;
7. update device `last_seen_at` and health fields;
8. write rejection rows for failed items;
9. commit;
10. emit `ingest.completed` metrics and, if daily thresholds crossed, enqueue aggregation.

Partial failure is normal. The response lists accepted and rejected indices; the client keeps rejected items in a dead-letter table with a bounded retry count and surfaces a health diagnostic after repeated permanent failures.

#### Clock and ordering

Server time is authoritative for `received_at`. Client `observed_at` is preserved and sanity-checked: a future timestamp beyond five minutes, or an out-of-order sequence beyond the accepted window, produces a warning record rather than silent reordering. Reports sort by `observed_at` and use `received_at` for freshness, so a device with a wrong clock produces visibly odd but explainable data rather than corrupting aggregates.

#### Aggregation trigger

Aggregation runs on a schedule and on demand. Insert-time triggers are avoided because a large backfill would amplify them. The worker recomputes idempotently for `(device_id, local_date)` using the current `aggregation_version`, so late events change the result rather than appending duplicates.

### 13.9 Aggregation and reporting

#### Definitions

- `foreground_seconds` counts only intervals with a confident start and end. Gaps are not extrapolated.
- `completeness` is `complete` when coverage ≥ 95% of the reported device-awake window, `partial` when 50–95%, and `estimated` below 50% or when the only source is device-reported totals.
- Timezone is the policy timezone stored on the device record, falling back to family timezone; a timezone change is recorded as an event and creates a new bucket boundary rather than rewriting history.
- Late events within the retention window may recompute closed days; recomputation is logged with the previous and new totals.

#### Report queries

| Report | Source | Notes |
|---|---|---|
| Daily total usage | `daily_summaries` | one row per device per local date |
| Top apps | `usage_buckets` | ordered by seconds, limited to 10 |
| Category split | `usage_buckets` + category map | unknown category shown as `uncategorized` |
| Schedule adherence | `device_events` `POLICY_APPLIED`/block events | counts, not moral judgments |
| Device uptime | heartbeats | gaps shown as gaps |
| Policy history | `policy_revisions` + acks | revision, publisher, apply result |
| Permission changes | `device_events` | granted/revoked with timestamps |

Every report row includes `source`, `window_start`, `window_end`, `timezone`, `completeness`, and `last_sync_at`. The API never returns a bare number without those fields.

#### Query performance

Materialized views are acceptable for daily summaries but must be refreshable per device to avoid a family-wide stall. Indexes are designed from real query plans: `(device_id, local_date)` on buckets and summaries, `(family_id, observed_at desc)` on events, and partial indexes on `state` columns used by workers. Any query returning more than a bounded page must paginate.

### 13.12 Exports

An export is an asynchronous job that produces a manifest plus data files:

```text
export-<id>/
├── manifest.json        # scope, schema versions, row counts, timestamps, checksums
├── events.jsonl
├── usage.csv
├── devices.json
├── policies.json
└── audit.jsonl
```

Rules:

- scope is explicit; the API rejects an empty or unbounded scope;
- exports are built by an Edge Function while they stay under one invocation's limits, and handed to the host `ops` process when they exceed memory or wall clock;
- Class C/D data requires step-up and is off by default in the export form;
- the archive is encrypted with a user-supplied passphrase (AES-256-GCM) or an age recipient key; the passphrase is never stored;
- the download URL is short-lived (default 15 minutes), single-use where possible, and not logged;
- the job records row counts and a SHA-256 of each file;
- expired exports are deleted from object storage by the retention worker, with the deletion audited;
- large exports stream to object storage rather than buffering in memory;
- a failed export never leaves a partially downloadable archive.

### 13.13 Deletion workflow

```text
requested -> authorized -> ingestion_paused -> device_notified
  -> local_deletion_pending (if device offline)
  -> server_rows_deleted -> objects_deleted -> backups_pending
  -> completed | partially_completed
```

Implementation requirements:

- stop new ingest for the scope before deleting, so the job does not chase a moving target;
- delete in bounded batches with progress recorded, never one unbounded transaction;
- delete derived rows (summaries, indexes, materialized views) in the same job;
- object storage deletion covers all versions and in-progress multipart uploads;
- backups have a documented maximum lag and the receipt states it;
- the receipt contains counts and timestamps only, never deleted content;
- a device that is offline at request time keeps a signed pending deletion command and executes it on next contact;
- partial completion is reported honestly with the outstanding scope.

### 13.14 Background jobs

| Job | Trigger | Interval | Idempotency |
|---|---|---|---|
| Policy fanout | publish | event-driven | `(policy_id, revision, device_id)` |
| Command delivery retry | command queued | 1 min backoff ladder | `(command_id, attempt)` |
| Aggregation | schedule + ingest threshold | 15 min | `(device_id, local_date, version)` |
| Stale device detector | schedule | 10 min | `(device_id, bucket)` |
| Alert generation | aggregation | 15 min | `(family_id, alert_key, cooldown)` |
| Retention sweep | schedule | hourly | row deadline |
| Export processor | export queued | continuous | `export_id` |
| Deletion processor | deletion queued | continuous | `deletion_id` |
| Backup verification | schedule | daily | `(backup_id, date)` |
| Key rotation check | schedule | daily | `(key_id, date)` |

Execution mapping:

- `pg_cron` runs `job_*` functions directly as SQL: no HTTP, no cron secret, no cold start.
- Each invocation claims a bounded batch from `jobs` with `select ... for update skip locked`, processes it, and returns counts.
- A chunk that cannot finish writes a cursor and returns; the next tick resumes it.
- `jobs` rows provide leases, attempt counts, and visibility; `pg_cron` provides only the tick.
- Missed runs are detected by comparing `last_success_at` against the expected cadence and alerting.
- Backups and oversized exports run on the host, because neither fits a function.
- `pg_net` is used only for outbound email and keepalive checks, never to call our own functions.

Job infrastructure requirements:

- a `jobs` table with `state`, `attempts`, `run_after`, `locked_by`, `locked_until`, and `last_error_code`;
- `select ... for update skip locked` for claiming work, so multiple workers are safe;
- exponential backoff with jitter and a maximum attempt count;
- a dead-letter state with an operator-visible count and an alert threshold;
- every job logs a stable correlation id and never logs payload content;
- workers expose a heartbeat so a stalled worker is visible rather than silently idle.

### 13.15 Configuration, secrets, and environments

- **Config:** `supabase/config.toml` for the local stack; host services read a `0600` environment file through `systemd`'s `EnvironmentFile=`.
- **Secrets:** `supabase secrets set` holds function secrets (signing key, FCM service account); the portal and ops read a root-owned `0600` env file loaded at start and never logged.
- **Client keys:** the Android app and portal use only the `anon` key plus a user session. `service_role` exists only inside Edge Functions and CI.
- **Required secrets (names only):** `DATABASE_URL`, `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`, `SIGNING_KEY_ID`, `SIGNING_PRIVATE_KEY`, `FCM_SERVICE_ACCOUNT_JSON`, `EMAIL_API_KEY`, `SESSION_SECRET`, `PORTAL_BASE_URL`, `BACKUP_TARGET`.
- **Environments:** local (`supabase start`), staging project, production project. Staging holds synthetic families only; production data is never copied down.
- **Migrations:** forward-only, reviewed SQL; `supabase db diff` drafts, a human reviews, `supabase db push` applies from CI, never at process start.
- **Feature flags:** rows in a `feature_flags` table read at request time, defaulting off, gated to staging first, and audited on change.
- **Drift control:** dashboard changes to auth, storage, or policies are not a source of truth; anything that matters is captured in a migration or `config.toml`.

### 13.16 Deployment topology

Local development:

```text
docker compose: postgres, api, worker, mailhog, minio (object storage), portal dev server
```

Production baseline:

```text
internet -> portal.<domain> -> reverse proxy -> portal (SSR, systemd)
Android  -> <project>.supabase.co/functions/v1/* -> Edge Functions
pg_cron  -> pg_net -> Edge Functions (aggregation, retention, alerts)
Edge Functions -> transaction pooler :6543 -> Postgres (free, 500 MB)
Edge Functions -> Storage (1 GB), FCM, email API
portal -> session pooler :5432 -> Postgres
ops    -> pg_dump -> off-site encrypted backups
```

Requirements:

- portal, api, and worker deploy from the same revision and share `server/shared/`, so an authorization change cannot diverge;
- migrations run as an explicit deploy step via `supabase db push`, never on function cold start;
- zero-downtime migrations follow expand/contract: add nullable column → backfill → dual-write → switch reads → drop old;
- health checks distinguish liveness from readiness;
- connection pooling is sized to the database, not to the replica count times a default;
- the portal reads Postgres through a pooled connection instead of calling its own HTTP API, removing a hop and a second authorization surface;
- backups are encrypted, tested by restore, and their restore time is recorded.

### 13.17 Observability and SLOs

| Signal | Target | Alert |
|---|---|---|
| API availability | 99.9% monthly | 5xx > 1% for 10 min |
| API latency p95 (read) | < 300 ms | p95 > 600 ms for 15 min |
| API latency p95 (ingest) | < 500 ms | p95 > 1 s for 15 min |
| Policy publish to device fetch | p95 < 60 s | > 5 min for any device |
| Device ack after fetch | p95 < 2 min | queue depth > threshold |
| Aggregation freshness | < 30 min | lag > 2 h |
| Export completion | < 10 min for 30-day scope | > 30 min |
| Retention sweep completion | daily | missed run |
| Supabase database size | < 70% of 500 MB | above 70% for 1 h |
| Project keepalive | daily success | 2 consecutive failures |
| Portal TTFB | < 800 ms p75 | regression > 20% |
| Portal render errors | < 0.1% of requests | any 5xx burst |
| Error budget burn | tracked | fast burn > 14.4x in 1 h |

Logging rules: structured JSON, request id, route template (not raw path with ids), status, duration, principal type, and family pseudonym. Never log tokens, cookies, event payloads, notification text, coordinates, media URLs, or full policy bodies.

Metrics are labeled by route class and result, not by family, to avoid cardinality explosion. Traces sample ingest and policy publish at 100% in staging and a bounded rate in production.

Alerts route to an on-call owner with a runbook link. Each alert names the user-visible symptom, not just the metric.

### 13.18 Backend and portal test plan

| Layer | Tests | Evidence |
|---|---|---|
| Unit | policy validation, conflict resolution, schedule/DST, canonicalization, completeness math, authorization helpers | coverage report |
| Contract | PostgREST view shapes, Edge Function request/response schemas, schema version acceptance window | generated-type diff on every PR |
| Integration | real Postgres, migrations up/down, idempotent ingest, partial batch, RLS enforcement | containerized test run |
| Security | authorization matrix per role, cross-family isolation, replay, token rotation, signed-URL expiry, rate limits, CSP headers | security suite report |
| Load | 10k devices, ingest sustained, report query p95, publish fanout burst | load report with plans |
| Failure injection | database failover, object storage outage, worker crash mid-job, FCM outage | chaos notes |
| Portal e2e | sign-in, invite, enroll, publish policy, view report, export, delete, plus a JavaScript-disabled pass | Playwright traces and HTML snapshots |
| Portal accessibility | axe plus manual keyboard and screen-reader pass on policy editor and reports | a11y report |
| Visual | key screens at 360/768/1280, light/dark, 200% zoom | snapshot diffs |
| Backup | restore to a scratch database and verify row counts | restore report |

No backend feature is "done" from unit tests alone: the authorization matrix, a real-Postgres integration test, and one end-to-end portal path are the minimum evidence.

### 13.19 Backend and portal work packages

| ID | Package | Depends on |
|---|---|---|
| `B0.1` | Data-plane spike: RLS, session pooler, Auth flows, dump/restore | §13.1 |
| `B0.2` | Schema and migration baseline | B0.1 |
| `B0.3` | Tenancy and RLS harness with isolation tests | B0.2 |
| `B1.1` | Auth, sessions, step-up, rate limits | B0.3 |
| `B1.2` | Family, membership, invite flows | B1.1 |
| `B1.3` | Device enrollment and key registry | B1.2 |
| `B2.1` | Policy draft/validate/preview/publish | B1.3 |
| `B2.2` | Canonicalization and signing | B2.1 |
| `B2.3` | Fanout and command delivery with acks | B2.2 |
| `B3.1` | Event and usage ingest with quotas | B1.3 |
| `B3.2` | Rejection taxonomy and dead-letter | B3.1 |
| `B3.3` | Aggregation and daily summaries | B3.1 |
| `B4.1` | Reports API with completeness and provenance | B3.3 |
| `B4.2` | Audit log and family-visible reads | B1.2 |
| `B5.1` | Portal service: SSR shell, session middleware, CSRF, CSP, route protection | B1.1 |
| `B5.2` | Overview and device detail | B5.1, B4.1 |
| `B5.3` | Policy editor with validation and preview | B5.1, B2.1 |
| `B5.4` | Requests, reports, people, audit screens | B5.2 |
| `B6.1` | Exports with encryption and expiry | B4.1 |
| `B6.2` | Deletion workflow and receipts | B3.1 |
| `B6.3` | Retention and object lifecycle | B3.1 |
| `B7.1` | Jobs framework, leases, dead-letter | B1.1 |
| `B7.2` | Observability, SLOs, dashboards, alerts | B7.1 |
| `B7.3` | Backup/restore drills and runbooks | B7.1 |
| `B8.1` | Load, security, and accessibility gates | all |
| `B8.2` | Staging parity and release checklist | B8.1 |

### 13.20 Capacity and performance budgets

Initial planning assumptions to validate with load tests:

| Dimension | Assumption | Design consequence |
|---|---|---|
| Families | 10k at launch, 100k by year two | family_id indexes everywhere, RLS cost measured |
| Devices per family | 1–4 | report queries scoped by device, not family-only |
| Events per device per day | 2k–20k | batch ingest, retention 14 days, partition when > 50M rows |
| Usage buckets per device per day | ≤ 200 packages | daily recompute is cheap |
| Ingest sustained | 50 events/s at launch | single worker fine, horizontal later |
| Publish burst | 1k devices in 60 s | fanout queue with backpressure |
| Report query | ≤ 300 ms p95 for 30 days | precomputed summaries, never scan raw events for charts |
| Storage per family per month | < 5 MB excluding media | retention keeps raw tables bounded |
| Media | disabled by default | capacity planning deferred to 0.3 |

Partition `device_events` by month once row count or index size justifies it; partitioning is a migration, so the decision must be made before the table reaches maintenance pain.

**Free-tier budget.** The free tier is the production target (§19.4): no raw event history on the server, a 72-hour/2,000-row buffer, and derived state only. That supports roughly 100–150 active devices at 500 MB with indexes. Beyond that the options are a paid plan or a second project; neither is in scope.

### 13.22 Additional documentation artifacts

```text
docs/
├── BACKEND_ARCHITECTURE.md
├── DATA_MODEL.md
├── API_GUIDE.md
├── POLICY_PUBLISHING.md
├── INGEST_PROTOCOL.md
├── AGGREGATION_DEFINITIONS.md
├── PORTAL_UX_SPEC.md
├── EDGE_PORTAL.md
├── PORTAL_ACCESSIBILITY.md
├── EXPORT_FORMAT.md
├── DELETION_RECEIPT.md
├── JOBS_AND_SCHEDULES.md
├── SLO_AND_ALERTING.md
└── DEPLOYMENT.md
```

Each document names its verified facts, assumptions, and blocking decisions. The API guide is generated from the committed OpenAPI artifact; the data model document is generated from migrations and reviewed by hand, so drift is visible in a diff.
