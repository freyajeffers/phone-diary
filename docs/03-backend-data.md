# Backend data: schema, tenancy, authorization

> Part of the Phone Diary specification. Index: [README](../README.md) · §13.2, §13.3, §13.4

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
  total_foreground_seconds integer not null check (total_foreground_seconds >= 0),
  top_apps jsonb not null,           -- [{package, seconds}], at most three, no labels
  completeness text not null check (completeness in ('complete','partial','degraded')),
  aggregation_version integer not null,
  bucket_rows integer not null,      -- how many usage_buckets the day was built from
  computed_at timestamptz not null default now(),
  unique (device_id, local_date, aggregation_version)
);

create table context_snapshots (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  captured_at timestamptz not null default now(),
  local_date date not null,
  fields jsonb not null,             -- {name: {state: ok|unavailable|permission_denied, value}}
  expires_at timestamptz not null,   -- captured_at + 7 days, enforced by a CHECK
  check (octet_length(fields::text) <= 1024)
);

create table comms_metadata (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  kind text not null check (kind in ('CALL_LIFECYCLE','SMS_METADATA','MEDIA_SESSION')),
  direction text not null,
  occurred_at timestamptz not null,
  duration_seconds integer,
  peer_hash text not null check (peer_hash ~ '^[0-9a-f]{64}$'),   -- salted HMAC, never a number
  peer_hash_key text not null,
  package_name text,
  meta jsonb not null default '{}'::jsonb,
  received_at timestamptz not null default now(),
  expires_at timestamptz not null,   -- 90 days
  unique (device_id, kind, occurred_at, peer_hash)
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

create table alerts (                      -- family-facing; RLS by membership
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid references devices(id) on delete cascade,
  kind text not null check (kind in ('DEVICE_SILENT')),
  severity text not null check (severity in ('info','warning','critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open','acknowledged','resolved')),
  evidence jsonb not null default '{}'::jsonb,   -- counts and timestamps, never content
  created_at timestamptz not null default now(),
  acknowledged_at timestamptz,
  acknowledged_by uuid references users(id) on delete set null,
  resolved_at timestamptz
);

-- One open row per (family, dedupe key). A cooldown column would let a second row in
-- beside the first; a partial unique index cannot.
create unique index alerts_open_key on alerts (family_id, dedupe_key)
  where state <> 'resolved';

create table ops_alerts (                  -- operator-facing; service_role only
  id uuid primary key,
  kind text not null,                      -- STORAGE_PRESSURE, JOB_STALE
  severity text not null check (severity in ('info','warning','critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open','resolved')),
  evidence jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  resolved_at timestamptz
);

create table job_runs (                    -- one row per scheduled job
  job text primary key,
  cadence interval not null,
  since timestamptz not null default now(),      -- when monitoring began
  last_started_at timestamptz,
  last_success_at timestamptz,
  last_failure_at timestamptz,
  last_error text,
  last_result jsonb not null default '{}'::jsonb,
  runs bigint not null default 0,
  failures bigint not null default 0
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
| Read usage summaries | yes | yes | no | self | no | internal |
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

### 13.5 Family deletion, deletion receipts and sensitive-read auditing

Deleting a family is the one operation that erases the portal's copy of everything, so it is
split into a request a person makes and a job the database finishes.

```sql
create table deletion_jobs (
  id uuid primary key,
  family_id uuid references families(id) on delete set null,
  family_fingerprint text not null,          -- sha256(family id)
  receipt_code text not null unique,         -- 32 random bytes, hex; issued at request time
  requested_by uuid references users(id) on delete set null,
  requested_at timestamptz not null,
  state text not null check (state in ('queued','running','done','failed','cancelled')),
  execute_after timestamptz not null,        -- requested_at (or the Rekor anchor) + 72h
  required_approvals smallint not null,      -- 2 when the household has two parents
  intent_sha256 text not null,               -- what an approval is bound to
  rekor jsonb not null default '{}',         -- the anchor, when a host supplied one
  cancelled_at timestamptz, cancelled_by uuid references users(id) on delete set null,
  attempts integer not null,
  last_error text, started_at timestamptz, completed_at timestamptz, receipt_id uuid
);

create table deletion_receipts (
  id uuid primary key,
  job_id uuid not null,
  code text not null unique,
  family_fingerprint text not null,
  completed_at timestamptz not null,
  payload text not null,                     -- the exact signed bytes
  payload_sha256 text not null,
  signature text not null,                   -- HMAC-SHA256(payload, app.deletion_receipt_key)
  key_id text not null, schema_version integer not null
);
```

Neither table has a client grant or an RLS policy: a job row names a family that is about to
be erased, and a receipt is read through a function that requires its code.

**Asking — a 72-hour notice, not an erasure (`KB-S0-1B1`).** A single owner used to be able to
end a household instantly, with no cooling-off, no second parent and no way back. The request
now computes `execute_after = now() + 72h` (or the transparency-log `integratedTime` it was
given, plus 72h — an anchor can only push the clock later), decides `required_approvals` from
the household (2 when two or more active owner/parent memberships exist, otherwise 1 — and
2 whenever the custody latch is on, i.e. two active `K_parent` keys are registered), records
the requester's own approval in `deletion_approvals`, marks
`families.deletion_state = 'pending_deletion'`, appends `FAMILY_DELETION_REQUESTED`, and
queues the job. It no longer revokes the phones: they keep working and recording, so a
cancellation finds the household exactly as it was. `rpc_approve_family_deletion_v1` records
a co-parent's agreement against the job's hashed intent (one per person; a second call is
`ALREADY_APPROVED`), and `rpc_cancel_family_deletion_v1` — owner only, and only while the job
is `queued` — sets the job `cancelled` and the family back to `active`.

**Finishing.** `pg_cron` runs `job_process_deletions_v1()` every five minutes, but it only
attempts a job whose `execute_after` has passed and whose approvals are complete; everything
else is reported as `waiting`. Each job runs in its own subtransaction so one failure cannot
stop the family behind it; a job that fails three times becomes `failed` and raises
`DELETION_STALLED`. `process_family_deletion_v1` refuses by name if it is called early
(`COOLING_OFF`) or without the approvals (`APPROVAL_REQUIRED`), and it is here — not at request
time — that every phone is revoked and queued commands are cancelled. `process_family_deletion_v1(job)` counts
what it is about to remove, reads the chain head and the `broken` count from
`verify_audit_chain`, signs a zero-PII payload (counts, chain head, timestamps, family
fingerprint) with the host receipt key (payload `v: 2`, which now also states `execute_after`, the approval
count and the anchor), then deletes in FK-safe order:
`audit_log` and `family_chain` (which are `on delete restrict`), `archived_device_events` and
`device_events` (the archive table has no foreign key to `families`, because `LIKE` does not
copy one), `provisioning_tokens` and `enrollment_sessions` (which reference `devices` with
`NO ACTION`, and are skipped only if the table does not exist — no migration in this
checkout creates `provisioning_tokens`, so a fresh database has none and a purge must not
fail because a schema lacks something), then the family row — after which everything else cascades. A device identity
that existed only for this family is removed; an account that is also a member or creator
elsewhere is not.

**The audit log is erasable exactly once, by that job.** Its delete guard is the same
`ENABLE ALWAYS` `guard_tenant_delete()` every other protected table uses (it fires even under
`session_replication_role = replica`). The trigger refuses every update, and refuses a delete
unless both are true: the transaction set
`app.family_deletion` to this family's id, *and* a `deletion_jobs` row for the same family is
`running`. A session flag alone cannot clear a chain; neither can a job row alone. `pgTAP` `59`
asserts the refusal first.

**Where the key lives.** The key is a row in `public.host_secrets` (`name = 'deletion_receipt_key'`),
read only by the definer helper `pd_deletion_receipt_key()`, which is revoked from everyone
but its owner. Only the database can sign, and only the database can verify, so the secret
never reaches the portal or the phone; the table has no grants to any API role and no
policy, and the reader is not executable by one. Since `KB-S0-1B1` (`20261209210000`) the
same table holds the break-glass KEK and the attestation HMAC, and the three `app.*` GUCs
are gone: a session `set app.deletion_receipt_key` used to be able to shadow the key, and
`pg_db_role_setting` was readable by any role. Rotating the key (replace the row) invalidates
receipts signed with the old one, so rotate only in a window when no receipt is being read.

**Reading the receipt.** `rpc_deletion_receipt_v1(code)` re-hashes the stored payload,
recomputes the HMAC and compares the fingerprint, and returns `valid`, `reason`, the payload
and the signature. It is granted to `anon` because the family it describes has no members left
to authenticate as; the code is the credential. The portal serves it at
`/deletion-receipt/<code>` (HTML, `?format=json` for the artifact), `noindex`.

**Host key.** A host with no key refuses the request before marking anything, and refuses to
verify a stored receipt rather than calling an unverifiable one valid:

```sql
-- The row the migration seeds can be replaced by the database owner; nothing in the API can
-- read or write this table, and a missing row refuses a deletion before anything is marked.
update public.host_secrets
   set secret = '<32+ random characters>', rotated_at = now()
 where name = 'deletion_receipt_key';
```

**Sensitive reads.** `rpc_log_sensitive_read_v1(p_family, p_device, p_category, p_rows,
p_window_days)` appends `READ_SENSITIVE_DATA` for the diary, an export or the audit view. The
category list is closed (`pd_sensitive_read_categories()`), the row count and window are
bounded, and the function takes no jsonb argument — so the detail object it writes
(`{category, rows[, window_days]}`) cannot carry content. The portal calls it *before* serving
`/diary` and `/export` and answers `503` if it fails: a Class D read that cannot be recorded is
not served. `pgTAP` `60` pins the shape, the bounds and the privileges.

### 13.6 Daily summaries, context snapshots and explainable alerts

A month of history is what a parent actually asks about, and the free tier cannot hold a
month of events. Four things now make that possible, and each one is a claim about evidence
rather than a score.

**The day.** `job_rollup_daily_summaries_v1(p_days)` (hourly, through `job_run_v1('rollups')`)
writes one row per device per local date from the phone's own `usage_buckets`, through the
single definition `daily_summary_compute(device, date)`. Three words say how much to trust it:
`complete` (every bucket the phone sent was itself complete), `partial` (something in it was
estimated or cut short), and `degraded` (no bucket arrived — the day is *unknown*, not zero
use). A day before the phone was paired is not written at all: it is not a day it missed. The
row stays under 500 bytes because `top_apps` holds three packages and no labels — labels live
in `device_apps` — which `pgTAP` `61` measures with `pg_column_size` on a realistic row.

`rpc_family_daily_summaries_v1(p_family, p_days)` returns every device at once, for up to 730
days. Completed days come back as stored; **today** is computed live and marked `provisional`,
because the rollup runs hourly and a page read at 16:00 must not present last night's figure
as today's. The rollup only rewrites a row whose numbers changed, so an idle household is not
a thousand dead tuples a day.

**The context.** A snapshot is at most sixteen fields and 1,024 bytes, each field carrying one
of three states — `ok` with a typed value, `unavailable`, or `permission_denied` — from a
closed vocabulary encoded once in `context_field_valid(key, value)`, which the table's
`BEFORE INSERT OR UPDATE` trigger, the RPC and the tests all read.
`rpc_report_context_snapshot_v1` answers `stored`, `throttled` (inside the floor interval,
default 15 minutes) or `shed`, and none of those is an error: a dropped context line must not
block the events in the same check-in. Above 80% of `app.storage_budget_bytes` new snapshots
are shed before anything a parent would call history, and `job_shed_context_snapshots_v1`
narrows the window to two days. Class C: `expires_at` is seven days from capture, enforced by a
`CHECK` as well as by the retention sweep.

**The comms metadata.** Three keys open the door and the server can check two of them itself:
the family's policy opts in (`rules.collection.required` names `comms`, or
`rules.comms.enabled`), and the child's own `comms` consent is enabled. The third — the
operating-system permission — is visible only to the phone, so the RPC refuses any batch whose
`p_permission` is not `granted` and records that this is an attestation, not a verification.
A `BEFORE INSERT OR UPDATE` trigger (`comms_metadata_strip_bodies_v1`) rewrites `meta`
through a closed allowlist (below), refuses a crisis helpline wherever it appears in the
object, and refuses anything that is not a 64-character hex `peer_hash`. There is no column that could hold a body,
a number or a recording — `pgTAP` `61` asserts that against `information_schema` rather than
trusting the trigger alone.

**The alerts.** `alerts.kind` gains `GUARD_DISABLED_BURST` (three or more `GUARD_DISABLED`
events in 24 hours) and `USAGE_SPIKE` (a completed day at more than twice the mean of up to
seven earlier days that reported, with a 30-minute floor). Neither is a risk score: each row
carries `evidence_refs`, the rows it was computed from, and a `CHECK` refuses an explainable
alert with an empty list. `job_explainable_alerts_v1` raises and refreshes them by
`dedupe_key`, so an hourly job is one row per fact rather than twenty-four. A *state* resolves
when it stops being true (`DEVICE_SILENT`, when the phone speaks again); a *fact about a day*
resolves when the day it names is a week old, so a parent who was away still finds it.
Acknowledgement is the existing `rpc_ack_alert_v1` and is unchanged.

**Who may read the day.** A viewer is a member, not a reader. `daily_summaries`,
`context_snapshots` and `enforcement_decisions` carry no API-role `GRANT` at all — every
reader of them is a `SECURITY DEFINER` RPC that already demands an owner or a parent, so the
grant was only ever a second door. `alerts` keeps its grant, because the family page reads it
with the parent's own token, and narrows its policy to owner/parent instead: a viewer's read is
zero rows rather than an error page.

**A sensor reading is a number with a name.** `sensors` used to be "an object, at most 512
bytes", which says nothing about the values — 512 bytes of a notification body under a key
called `preview` fitted. It is now a closed vocabulary in `context_sensor_valid(key, value)`:
nine named physical quantities, each with the unit in its key and the range it can physically
take, one to eight of them per snapshot. A table trigger (`context_snapshots_fields_vocabulary`)
runs the same function, so a writer that skips the RPC cannot store a shape the RPC refuses.

The trigger runs as its definer, and `context_field_valid` is internal. The trigger function
was invoker-rights, and the helper it calls (`context_field_valid`) is executable by PUBLIC
while the sensor vocabulary it calls is owner-only: a SQL function body is planned whole, so
any API-role caller got `permission denied for function context_sensor_valid` for
`battery_pct` as readily as for `light_lux`. The RPC path never saw it because its definer is
the owner. The trigger is now `SECURITY DEFINER` with a pinned `search_path` (the rule belongs
to the table, not to whoever wrote the row) and the helper is revoked from every API role. An
entry is also exactly what its state says: `{state}` when the reading is unavailable or denied,
`{state, value}` when it is ok, and no third key.

**A timezone is checked, normalised and contained.** `devices.timezone` is a phone's claim, and
the hourly rollup and alert jobs cast it to a date: `at time zone 'Europe/Berln'` raises
SQLSTATE 22023, so one typo stopped every household's summaries. `pd_timezone_exists(name)`
asks the server's own tzdata, `pd_safe_timezone(name)` answers the zone or `UTC` and never
raises, a `BEFORE INSERT OR UPDATE` trigger normalises the column on write, and both jobs read
through the normaliser. The rollup additionally runs each device in its own block: a row that
cannot be read is named in the reply (`failed_devices`) instead of taking the run with it.

**Silence expires.** Reporting `battery_pct: 3` used to suppress `DEVICE_SILENT` indefinitely,
so the one alert that exists to notice a phone gone dark was the one a phone could switch off
by lying about its battery — or by being genuinely flat for a week.
`pd_device_silence_suppressed(silent, battery, low, cap)` is the single definition, the default
cap is 24 hours (`app.device_silent_low_battery_suppression_seconds`, clamped 1–7 days), and
both the raise loop and the resolve predicate use it. A burst of guard switch-offs is now
counted from `all_device_events` — both the live table and the archive — because flooding the
2,000-row buffer used to move that evidence out of the only table the burst query looked at.

**A context reading is a change, not a look.** The context snapshot is sampled once per sync
(every fifteen minutes by default), and every sample used to be a new `context_snapshots` row:
a phone on a charger overnight wrote ninety-six rows that all said 100%, charging, wifi. The
table is a log of *changes* used as a log of *looks*, and a parent's context line reads the
newest row, so the duplicates made it neither fresher nor more true.
`pd_context_warrants_row(previous, current, low_pct)` is the single definition of "is this
worth a row": a battery reading compares by `pd_battery_band` (the low-battery threshold the
silence alert acts on is an exact boundary, then ten-point bands, so crossing the threshold in
either direction is always a transition), a state that changed is a change even when its
value is gone, and every other field compares by state and value. A duplicate is folded into
the newest row in place (fields, `captured_at`, `local_date` and `expires_at` refreshed, the
answer says `coalesced: true`); a transition inserts its own row. The per-device floor is
checked first, so a duplicate is only reported once the floor has passed. The same table's
burst query is shaped for an index: a per-device lateral aggregate answers each phone's 24
hours through the partial `(device_id, observed_at desc) WHERE event_type = 'GUARD_DISABLED'`
index on both halves, instead of joining every guard switch-off to every device and grouping
afterwards (120k-event fixture: 4,736 buffers and 40 ms became 1,663 buffers and 13 ms; the
counts, first/last times and local date are the same expressions, and pgTAP `63h` compares the
two shapes row for row).

**The meta bag is an allowlist.** `comms_metadata_clean_meta` keeps six named scalar facts
(`media_type`, `call_state`, `sim`, `duration_source`, `sim_slot`, `is_duplicate`), each with
the type and range its value must have, and drops everything else; a denylist is a list of the
words someone thought of, and `sms_body`, `Text` and a base64 body under `preview` all walked
through the old one. The trigger is `ENABLE ALWAYS` with a pinned `search_path`, and it scans
the bag the caller sent for a crisis helpline *before* the allowlist narrows it — a number under
a key the allowlist would drop is refused (`HELPLINE_EXCLUDED`), not quietly emptied.

**The last owner.** `pd_guard_last_owner` watched `UPDATE` only, so the last owner's membership
could be deleted, and it counted the other owners without a lock, so two owners demoting each
other in the same instant could leave a household with none. It now covers `BEFORE UPDATE OR
DELETE` and takes a transaction-scoped advisory lock keyed by the family — not a row lock on
`families`, which would deadlock against the deletion cascade. It is also `ENABLE ALWAYS`,
because under `session_replication_role = replica` the guard was skipped and the only owner
could be demoted; and it now judges the household the row is *leaving*, so an `UPDATE` that
moves the last owner to another family is refused like the removal it is. A household's own
removal is still allowed: by the time the cascade reaches the memberships the `families` row
is gone.

**Retention.** `job_retention_v1` now also sweeps `context_snapshots` (7 days),
`comms_metadata` (90 days, matching `usage_buckets`) and resolved alerts past 180 days.
Summaries are kept — 500 bytes a day is the reason they exist.

**Host keys and settings.** `app.storage_budget_bytes` (default 500 MB),
`app.context_shed_ratio` (0.80), `app.context_snapshot_min_seconds` (900, clamped 60–3600),
`app.context_snapshot_ttl_days` (7, clamped 1–7), `app.guard_burst_threshold` (3),
`app.usage_spike_ratio` (2.0), `app.usage_spike_floor_seconds` (1800),
`app.alert_fact_days` (7) and `app.device_silent_low_battery_suppression_seconds` (86400,
clamped 1–7 days). Every one is clamped in the function that reads it, so a mistyped setting is
a floor, not an outage.
## Households, roles and shared budgets

Three adults, with different jobs, are now three different rows rather than three names.

| Table / function | What it is for |
| :-- | :-- |
| `family_memberships.role` | `owner`, `parent` or `viewer` — the only three, checked by the column |
| `family_memberships.expires_at` | When access ends. `NULL` means it does not; an owner may never carry one |
| `is_family_member` / `has_family_role` / `family_role_of` / `require_family_role` | The four helpers every policy and RPC asks; all four honour `status` and `expires_at` |
| `rpc_list_members_v1(family)` | Adults with tier, expiry and whether each is the caller |
| `rpc_set_member_role_v1(family, user, role, expires_at?)` | Owner-only. Refuses an unknown tier, a past expiry, an expiry on an owner, and (through the trigger) the last owner leaving |
| `rpc_remove_member_v1(family, user)` | Anyone may end their own access; ending someone else's is an owner's decision; both are audited |
| `child_profiles` | The person a budget belongs to: name, timezone, `offline_grace_margin_seconds` (0–900), `budget_seq` |
| `devices.child_profile_id` | Which child this screen reports into. Filled by `pd_device_profile_default` on insert |
| `shared_budget_snapshots` | The last computed figure per child and local day. Derived, never written by a client |
| `rpc_child_profile_budget_v1(profile)` / `rpc_device_shared_budget_v1()` | The shared figure for a parent, and for the phone itself |
| `rpc_household_overview_v1(family)` | Members, the caller's tier and every child's figures in one read |

**How the shared figure is computed.** `pd_child_budget_rows(profile, day)` declares, per
package, the *minimum* `daily_budget_seconds` across the profile's non-revoked devices'
current policy revisions, and the *sum* of `usage_buckets.foreground_seconds` for that
package and day across the same devices. `recompute_shared_budget` serialises on the profile
row, writes `shared_budget_snapshots`, and increments `child_profiles.budget_seq` only when
something changed, so a retried upload is a genuine no-op and a sibling can tell whether its
own view is stale. `split_brain` is true when the profile has more than one device and at
least one has been silent longer than the grace margin; `overshoot_seconds` is what the
household spent past the limit, which is the honest number when a screen was counting alone.

**Why expiry lives in the helpers.** `devices_read`, `usage_buckets_read`, the diary policies
and every RPC call one of the four functions. Replacing their bodies in place means an
expiry is honoured by every policy that exists and every one added later — there is no second
place to remember.

**Last owner.** `pd_guard_last_owner` is a `BEFORE UPDATE` trigger: a row that stops being an
active owner is refused unless another active owner exists. It fires on the table, so a path
nobody has written yet is guarded too; the family's own deletion cascade is not a lockout,
because a deleted family has no memberships to keep.
### 13.6 School calendars, place profiles and study presets

Three policy blocks describe *when* and *where* the ordinary rules apply. All three live
inside `device_owner` in the signed body — there is no calendar service, no location table,
and no second source of truth for the phone to reconcile.

```jsonc
"device_owner": {
  "calendar": {                       // written by the portal's .ics importer
    "v": 1, "source": "school_district", "imported_at": "2026-08-01T12:00:00.000Z",
    "early_release_end": "12:30",     // family default, "HH:MM" or null
    "exceptions": [                   // inclusive date ranges, sorted by start
      { "kind": "no_school",     "start": "2026-11-26", "end": "2026-11-27",
        "start_time": null, "end_time": null, "summary": "Thanksgiving Holiday" },
      { "kind": "early_release", "start": "2026-12-11", "end": "2026-12-11",
        "start_time": "11:30", "end_time": "12:30", "summary": "Early Release Day" }
    ]
  },
  "location_profiles": {
    "enabled": true,
    "places": [                       // circles, not a trail: the family's own places
      { "id": "home",   "label": "Home",   "lat": 39.5296, "lon": -119.8138,
        "radius_m": 250, "profile": "home" },
      { "id": "school", "label": "School", "lat": 39.5400, "lon": -119.8200,
        "radius_m": 400, "profile": "school" }
    ],
    "overlays": {                     // a null field means "leave the base policy alone"
      "school": { "bedtime": { "start": "21:30", "end": "07:00" },
                  "focus": true, "focus_packages": ["org.kiwix.kiwixmobile"] }
    }
  },
  "study_presets": [
    { "id": "homework", "label": "Homework", "days": ["MO","TU","WE","TH","FR"],
      "start": "16:00", "end": "17:30", "packages": ["com.android.calculator2"],
      "camera_paused": true, "school_days_only": true }
  ]
}
```

**Why in the policy and not in tables.** The phone must decide these offline, and it
already trusts exactly one document. A calendar row on the server would be a second thing
to sync, a second thing to fail, and a second thing a parent cannot read. The signed body
is the whole answer, and the portal shows the list it signed before it signs it.

**Caps.** `20261209135000_school_calendar_and_profiles.sql` refuses at publish time what
the phone would otherwise have to scan past: more than 400 exceptions, a kind outside
`early_release | summer_break | no_school`, an end before its start, a dismissal time that
is not `HH:MM`, more than 12 places, a radius outside 100–5000 m, a profile name outside
`home | school | travel`, more than 8 study presets, a preset day outside `MO…SU`, or an
allowlist entry that is not a package name. `rpc_validate_policy_v1` gained one call
(`policy_device_owner_schedule_issues`) rather than a second validator, so a policy is
still judged once, in one place, before it is signed.

**Coarse location has its own consent.** `rpc_record_consent_v1` accepts
`location_coarse`, gated on the `location` capability and *not* on `location_precise`: a
family that wants "the school profile when the phone is at school" should not have to
grant precise tracking for it, and enabling one never implies the other. The Android side
maps the same category to `ACCESS_COARSE_LOCATION` in `ConsentPermissionPlan`.

**A pressed snow day is a command, not a policy revision.**
`20261209140000_day_override_command.sql` adds `day_override` to `commands` and to the
kind list `rpc_issue_command_v1` accepts, with one payload rule: `day` must be `snow_day`
or `sick_day`, so a third word is refused at issue time rather than arriving on a phone as
a silent no-op. Nothing else is needed — the existing role check (`owner`/`parent`), the
active-device guard, the audit `ISSUE_COMMAND` entry and the fetch/ack ledger all apply
unchanged, and the override itself never leaves the phone: the command carries the word
only, and the device stamps its own date.

**Release 0.3 keeps its own doors.** `20261212090000_release03_consented_media.sql` adds the
sign-off table (`release_signoffs`, no API-role grants: the definer gate is the only reader), the
capture request and artifact tables, the family-pause row, and the trust-level ledger. Three
rules are enforced by the schema rather than by the routes:

* `media_requests` refuses a request window longer than five minutes, a duplicate
  `(device_id, nonce)`, a transition out of the state machine, and an `accepted` that happens
  after `expires_at`; an expired request is answered `expired`, which is a returned verdict
  rather than an exception (an exception would roll the state change back and leave it pending).
* `media_artifacts` caps `duration_seconds` at 30, makes the 72-hour retention a check
  constraint, and builds the storage path from ids in the RPC so a phone cannot name an object
  outside its family. Updates may only touch `deleted_at`, and a delete is refused until
  retention has run out (or the family is being purged).
* `trust_level_transitions` is append-only (`deny_update`), and `pd_trust_level_of()` is the one
  definition of "where this phone is". `graduated` blocks new asks and new pauses.

`pd_sensitive_read_categories()` gains `media`, so `rpc_media_playback_v1` audits through the
same `pd_audit_sensitive_read` path as the diary, the archive and location.
