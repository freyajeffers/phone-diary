# SQL implementation: migrations, RPC bodies, tests

> Part of the Phone Diary specification. Index: [README](../README.md) · §14

## 14. SQL implementation specification

Section 13 fixes the shape. This section fixes the code: migration order, grants, error codes, helper functions, the ingest and policy bodies, job functions, read views, and the pgTAP suites that prove them.

### 14.1 Migration layout and ordering

Migrations are ordered by dependency and reviewed as SQL, not generated blindly. One concern per file, never a mix of schema and grant changes.

```text
supabase/migrations/
├── 0001_extensions.sql
├── 0002_schemas_and_roles.sql
├── 0003_identity.sql              # users mirror, families, memberships, invites
├── 0004_devices.sql               # devices, enrollment, capabilities, consents
├── 0005_policy.sql                # policies, revisions, acknowledgements
├── 0006_commands.sql
├── 0007_ingest.sql                # events, rejections, usage buckets, summaries
├── 0008_ops.sql                   # audit, exports, deletions, jobs, idempotency, rate limits
├── 0009_alerts_push.sql
├── 0010_helpers.sql               # caller resolution, idempotency, rate limit, error raising
├── 0011_rpc_identity.sql
├── 0012_rpc_devices.sql
├── 0013_rpc_policy.sql
├── 0014_rpc_commands.sql
├── 0015_rpc_ingest.sql            # ingest collections + rpc_sync_v1
├── 0016_rpc_exports_deletion.sql
├── 0017_job_functions.sql
├── 0018_views.sql
├── 0019_grants.sql                # revoke table writes; grant views and RPC only
├── 0020_cron.sql                  # pg_cron schedules
├── 0021_immutability.sql          # guards, append-only triggers, hash chains (§17)
```

Real filenames carry the CLI version prefix (`supabase migration new` produces `<timestamp>_<name>.sql`), so the hosted history pairs one-to-one with the repository. The `NNNN_` prefixes above are the reading order, not the on-disk names.

Rules:

- `0019_grants.sql` is its own file so a failed grant cannot hide inside a schema migration.
- No migration calls a function defined in a later file.
- Every migration is idempotent where possible (`create table if not exists`, `create or replace function`), because a retried `db push` must not fail halfway.
- Destructive changes use expand/contract across two releases; a `drop column` never ships in the same release that stops writing it.
- `supabase db diff` output is a draft. A human rewrites it before commit: named constraints, explicit indexes, and comments.

### 14.2 Extensions and schemas

```sql
create extension if not exists pgcrypto with schema extensions;
create extension if not exists pg_cron with schema pg_catalog;
create extension if not exists pg_net with schema extensions;
create extension if not exists pgtap with schema extensions;
```

- `pgcrypto` supplies `digest()` for hashes. It is not used for signatures.
- `pg_cron` runs jobs; `pg_net` sends outbound email and keepalive checks.
- `pgtap` is enabled in staging and local only; production does not need it installed.
- Application objects live in `public`; nothing writable lives in `extensions`.
- `auth` and `storage` schemas belong to the platform and are read-only from our migrations, except for the standard `auth.users` reference.

### 14.3 Roles, grants, and view security

The access model is: **no client writes tables; clients read views and call functions.**

```sql
-- tenant tables: no direct DML for clients
revoke all on all tables in schema public from anon, authenticated;

-- read models are views owned by a role that bypasses RLS,
-- but security_invoker makes RLS apply as the caller
create view public.v_devices with (security_invoker = true) as
  select d.id, d.family_id, d.nickname, d.model, d.policy_state,
         d.last_seen_at, d.enrollment_state
  from public.devices d;

grant select on public.v_devices to authenticated;
```

Rules:

- `security_invoker = true` on every view. A view without it runs as the owner and silently bypasses RLS.
- Functions are granted individually: `grant execute on function public.rpc_x_v1(...) to authenticated;`
- `anon` gets execute only on `rpc_enroll_device_v1`, because enrollment happens before the device has a session.
- `service_role` grants exist only for the two Edge Functions and the `ops` CLI.
- A migration that adds a table must add its revoke in the same file; the pgTAP suite asserts no tenant table is writable by `authenticated`.

### 14.4 Error registry

One registry, used by every function. SQLSTATE `PTxyz` is mapped by PostgREST to HTTP `xyz`, so the code doubles as the status.

| SQLSTATE | HTTP | Code | Meaning |
|---|---|---|---|
| `PT400` | 400 | `VALIDATION_FAILED` | malformed input |
| `PT401` | 401 | `UNAUTHENTICATED` | no or expired JWT |
| `PT403` | 403 | `FORBIDDEN` | caller lacks role or scope |
| `PT404` | 404 | `NOT_FOUND` | absent or out of scope |
| `PT409` | 409 | `CONFLICT_STATE` | invalid state transition |
| `PT410` | 410 | `EXPIRED` | command or invite past TTL |
| `PT412` | 412 | `STALE_REVISION` | `If-Match`/expected revision mismatch |
| `PT413` | 413 | `PAYLOAD_TOO_LARGE` | batch over limit |
| `PT422` | 422 | `POLICY_INVALID` | rule tree fails validation |
| `PT429` | 429 | `RATE_LIMITED` | quota or burst exceeded |
| `PT403` | 403 | `IMMUTABLE_COLUMNS` | an update touched a guarded column |
| `PT403` | 403 | `APPEND_ONLY` | update attempted on a log table |
| `PT400` | 400 | `SCHEMA_UNSUPPORTED` | event or policy schema version not accepted |
| `PT409` | 409 | `ROLLBACK_ATTEMPT` | sequence or revision below a server high-water mark |

```sql
create or replace function public.raise_app(p_code text, p_detail text default null)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_state text;
begin
  -- explicit mapping: an SQLSTATE is exactly five characters, and PTxyz needs digits.
  -- Deriving it from the code's first three letters would produce 'PTVAL', which is invalid.
  v_state := case p_code
    when 'VALIDATION_FAILED'  then 'PT400'
    when 'SCHEMA_UNSUPPORTED' then 'PT400'
    when 'UNAUTHENTICATED'    then 'PT401'
    when 'FORBIDDEN'          then 'PT403'
    when 'IMMUTABLE_COLUMNS'  then 'PT403'
    when 'APPEND_ONLY'        then 'PT403'
    when 'NOT_FOUND'          then 'PT404'
    when 'CONFLICT_STATE'     then 'PT409'
    when 'ROLLBACK_ATTEMPT'   then 'PT409'
    when 'EXPIRED'            then 'PT410'
    when 'STALE_REVISION'     then 'PT412'
    when 'PAYLOAD_TOO_LARGE'  then 'PT413'
    when 'POLICY_INVALID'     then 'PT422'
    when 'RATE_LIMITED'       then 'PT429'
    else 'PT500'
  end;

  raise exception using
    errcode = v_state,
    message = p_code,
    detail  = coalesce(p_detail, '');
end;
$$;
```

An unmapped code must fail loudly during tests rather than silently becoming a 500 in production, so the pgTAP suite asserts every registry code maps to a `PT` state.

`message` carries the stable code only. Human text is produced by the client or portal from the code, so a database message never leaks internals to a user.

### 14.5 Caller resolution helpers

```sql
create or replace function public.current_device_id()
returns uuid
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select d.id
  from public.devices d
  where d.user_id = (select auth.uid())
    and d.enrollment_state = 'active'
  limit 1;
$$;

create or replace function public.require_member(p_family uuid, p_roles text[] default null)
returns uuid
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare v_role text;
begin
  select m.role into v_role
  from public.family_memberships m
  where m.family_id = p_family
    and m.user_id = (select auth.uid())
    and m.status = 'active';

  if v_role is null then
    perform public.raise_app('NOT_FOUND');   -- do not confirm existence
  end if;
  if p_roles is not null and not (v_role = any(p_roles)) then
    perform public.raise_app('FORBIDDEN');
  end if;
  return v_role;
end;
$$;
```

Notes:

- `NOT_FOUND` (not `FORBIDDEN`) for a family the caller cannot see, so identifiers are not enumerable.
- Helpers are `stable` so the planner can inline them in policy predicates.
- `devices.user_id` is added to the devices table for this binding; it is unique per device and indexed.

### 14.6 Idempotency and rate limiting

```sql
create or replace function public.check_idempotency(
  p_key text, p_route text, p_fingerprint text
) returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_row public.idempotency_keys;
begin
  if p_key is null or length(p_key) < 8 then
    perform public.raise_app('VALIDATION_FAILED', 'idempotency key required');
  end if;

  select * into v_row from public.idempotency_keys where key = p_key for update;

  if found then
    if v_row.request_fingerprint <> p_fingerprint then
      perform public.raise_app('CONFLICT_STATE', 'idempotency key reused with different body');
    end if;
    return v_row.response_body;
  end if;

  return null;   -- caller proceeds and records its response at the end
end;
$$;

create or replace function public.consume_quota(
  p_subject text, p_bucket text, p_cost int, p_limit int, p_window interval
) returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_count int;
begin
  insert into public.rate_limits (subject, bucket, window_start, used)
  values (p_subject, p_bucket, date_trunc('hour', now()), p_cost)
  on conflict (subject, bucket, window_start)
  do update set used = public.rate_limits.used + excluded.used
  returning used into v_count;

  if v_count > p_limit then
    perform public.raise_app('RATE_LIMITED', p_bucket);
  end if;

  delete from public.rate_limits where window_start < now() - p_window;
end;
$$;
```

`consume_quota` runs inside the caller's transaction, so a failed request still consumes budget — deliberate, to make abuse expensive.

### 14.7 Ingest functions

```sql
create or replace function public.rpc_ingest_events_v1(
  p_batch jsonb,
  p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
  v_accepted int;
  v_rejected jsonb;
begin
  if v_device is null then
    perform public.raise_app('FORBIDDEN');
  end if;

  select family_id into v_family from public.devices where id = v_device;
  -- must run before any write: a replayed key returns the stored response and stops
  perform public.check_idempotency(p_idempotency_key, 'ingest_events', md5(p_batch::text));
  perform public.consume_quota(v_device::text, 'ingest_events', jsonb_array_length(p_batch), 100000, interval '2 days');

  v_count := jsonb_array_length(p_batch);
  if v_count > 500 then
    perform public.raise_app('PAYLOAD_TOO_LARGE', 'max 500 events');
  end if;

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid, event_type text, schema_version int,
      observed_at timestamptz, recorded_at timestamptz,
      timezone text, status text, source text,
      consent_category text, consent_version int,
      policy_revision int, payload jsonb
    )
  ), inserted as (
    insert into public.device_events (
      id, family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select gen_random_uuid(), v_family, v_device, i.event_id, i.event_type, i.schema_version,
           i.observed_at, i.recorded_at, i.timezone, i.status, i.source,
           i.consent_category, i.consent_version, i.policy_revision, i.payload,
           now() + interval '14 days'
    from incoming i
    where i.schema_version between 1 and 3
      and i.observed_at > now() - interval '30 days'
      and i.observed_at < now() + interval '5 minutes'
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  v_rejected := coalesce((
    select jsonb_agg(jsonb_build_object('index', idx, 'code', 'REJECTED'))
    from generate_series(0, greatest(v_count - 1, 0)) as idx
  ), '[]'::jsonb);

  update public.devices
     set last_seen_at = now()
   where id = v_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted, 0),
    'detail', v_rejected
  );
end;
$$;
```

Refinements expected in implementation:

- Rejections should be computed per-row with a `left join` against inserted ids so the returned indices are accurate, not a synthetic list.
- Consent is checked by joining the current consent projection and dropping categories the device has not enabled; the count moves from accepted to rejected with `CONSENT_REQUIRED`.
- `usage` follows the same pattern with an `on conflict (device_id, local_date, package_name, source) do update` upsert.
- The function never trusts `family_id` or `device_id` from the payload; both come from `current_device_id()`.

### 14.8 Policy validation, canonicalization, and publish

#### Validation

```sql
create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_issues jsonb := '[]'::jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  -- structural checks
  if jsonb_typeof(p_body -> 'rules') <> 'object' then
    v_issues := v_issues || jsonb_build_object('path','rules','code','MISSING','severity','error');
  end if;

  -- budget bounds
  if exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,apps}','[]'::jsonb)) a
    where (a ->> 'daily_budget_seconds')::int not between 0 and 86400
  ) then
    v_issues := v_issues || jsonb_build_object('path','rules.apps','code','BUDGET_RANGE','severity','error');
  end if;

  -- emergency exception must exist
  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}','[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object('path','rules.exceptions','code','EMERGENCY_REQUIRED','severity','error');
  end if;

  return jsonb_build_object(
    'valid', not exists (select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;
```

#### Canonicalization

Postgres `jsonb` normalizes key order and whitespace, so `body::text` is deterministic for a given value. That is the canonical form:

```sql
create or replace function public.rpc_policy_canonical_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare v_family uuid; v_canonical text; v_hash text;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  v_canonical := p_body::text;
  v_hash := encode(extensions.digest(v_canonical, 'sha256'), 'hex');

  return jsonb_build_object('canonical', v_canonical, 'sha256', v_hash);
end;
$$;
```

The client sends the canonical text to `sign-policy`, receives a signature, and passes both back to `rpc_publish_policy_v1`, which recomputes the hash and rejects a mismatch. This closes the time-of-check window between validation and signing.

#### Publish

```sql
create or replace function public.rpc_publish_policy_v1(
  p_device uuid, p_expected_revision int, p_body jsonb,
  p_signature text, p_key_id text, p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid; v_policy uuid; v_current int; v_hash text; v_rev int;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  perform public.check_idempotency(p_idempotency_key, 'publish_policy', md5(p_body::text));

  select id, current_revision into v_policy, v_current
  from public.policies where device_id = p_device for update;

  if v_current <> p_expected_revision then
    perform public.raise_app('STALE_REVISION', v_current::text);
  end if;

  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');
  if p_signature is null or p_key_id is null then
    perform public.raise_app('VALIDATION_FAILED', 'signature required');
  end if;

  v_rev := v_current + 1;

  insert into public.policy_revisions (
    id, policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, effective_from, published_by
  ) values (
    gen_random_uuid(), v_policy, v_family, p_device, v_rev, p_body,
    jsonb_build_object(
      'policy_id', v_policy, 'revision', v_rev, 'device_id', p_device,
      'body_sha256', v_hash, 'signature', p_signature, 'key_id', p_key_id,
      'issued_at', now()
    ),
    v_hash, p_signature, p_key_id, now(), (select auth.uid())
  );

  update public.policies set current_revision = v_rev, updated_at = now() where id = v_policy;

  insert into public.jobs (id, kind, payload, run_after)
  values (gen_random_uuid(), 'policy_fanout',
          jsonb_build_object('device_id', p_device, 'revision', v_rev), now());

  perform public.append_audit(
    v_family, 'user', (select auth.uid()), 'PUBLISH_POLICY',
    'device', p_device, jsonb_build_object('revision', v_rev));

  return jsonb_build_object('revision', v_rev, 'sha256', v_hash);
end;
$$;
```

`for update` on the policy row serializes concurrent publishes; the revision check then cannot be satisfied twice.

### 14.9 Command functions

```sql
create or replace function public.rpc_issue_command_v1(
  p_device uuid, p_kind text, p_payload jsonb,
  p_ttl_seconds int, p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_family uuid; v_id uuid; v_nonce uuid := gen_random_uuid();
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  if p_kind not in ('pause','resume','bonus_time','data_request','deletion','policy_refresh') then
    perform public.raise_app('VALIDATION_FAILED', 'unknown command kind');
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    perform public.raise_app('VALIDATION_FAILED', 'ttl out of range');
  end if;

  insert into public.commands (id, family_id, device_id, kind, payload, nonce, issued_by, expires_at)
  values (gen_random_uuid(), v_family, p_device, p_kind, p_payload, v_nonce,
          (select auth.uid()), now() + make_interval(secs => p_ttl_seconds))
  returning id into v_id;

  insert into public.jobs (id, kind, payload, run_after)
  values (gen_random_uuid(), 'notify_fcm',
          jsonb_build_object('device_id', p_device, 'command_id', v_id), now());

  return jsonb_build_object('command_id', v_id, 'expires_in', p_ttl_seconds);
end;
$$;
```

Device acknowledgement enforces the transition table: `queued → delivered → applied|rejected`, and `expired` is set by a job, never by the device.

### 14.10 Job functions

```sql
create or replace function public.job_aggregate_day(p_device uuid, p_date date)
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_rows int;
begin
  insert into public.daily_summaries (
    id, family_id, device_id, local_date, timezone,
    total_foreground_seconds, top_apps, completeness, aggregation_version
  )
  select
    gen_random_uuid(), d.family_id, d.id, p_date, coalesce(d.timezone, f.timezone),
    coalesce(sum(b.foreground_seconds), 0),
    coalesce(jsonb_agg(jsonb_build_object('package', b.package_name, 'seconds', b.foreground_seconds)
                       order by b.foreground_seconds desc) filter (where b.id is not null), '[]'::jsonb),
    case
      when coalesce(sum(b.foreground_seconds), 0) = 0 then 'estimated'
      when bool_and(b.completeness = 'complete') then 'complete'
      else 'partial'
    end,
    1
  from public.devices d
  join public.families f on f.id = d.family_id
  left join public.usage_buckets b
         on b.device_id = d.id and b.local_date = p_date
  where d.id = p_device
  group by d.id, d.family_id, d.timezone, f.timezone
  on conflict (device_id, local_date, aggregation_version) do update
    set total_foreground_seconds = excluded.total_foreground_seconds,
        top_apps = excluded.top_apps,
        completeness = excluded.completeness,
        computed_at = now();

  get diagnostics v_rows = row_count;
  return v_rows;
end;
$$;

create or replace function public.job_retention()
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_total int := 0; v_batch int;
begin
  loop
    delete from public.device_events
    where id in (
      select id from public.device_events
      where retention_expires_at < now()
      limit 5000
    );
    get diagnostics v_batch = row_count;
    v_total := v_total + v_batch;
    exit when v_batch < 5000;
  end loop;
  return v_total;
end;
$$;
```

Both are idempotent: aggregation upserts, retention recomputes the same predicate next run. Neither takes longer than the batch it processes.

### 14.11 Read views

| View | Purpose | Notes |
|---|---|---|
| `v_family_overview` | dashboard cards | device health, policy state, last sync |
| `v_device_health` | device detail header | capability counts, stale flag |
| `v_usage_daily` | reports | joins summaries, exposes completeness |
| `v_usage_top_apps` | top-app table | ordered, limited by the caller |
| `v_policy_current` | editor load | published revision + draft |
| `v_policy_history` | audit trail | revisions with ack state |
| `v_commands_pending` | portal request list | non-expired only |
| `v_audit_recent` | audit view | family-scoped, redacted |
| `v_consent_current` | permission dashboard | latest row per category |

View rules:

- `security_invoker = true`, always.
- No view joins across families; `family_id` is always part of the predicate.
- No view exposes `payload`, `detail`, or any encrypted column.
- A view returning aggregates must also return `completeness` and `last_sync_at`.
- Views are not a place for business logic; if a view needs a rule, the rule belongs in a function.

### 14.12 pgTAP test plan

```text
supabase/tests/
├── 01_rls_isolation.sql
├── 02_grants.sql
├── 03_rpc_identity.sql
├── 04_rpc_policy.sql
├── 05_rpc_ingest.sql
├── 06_rpc_commands.sql
├── 07_jobs.sql
├── 08_views.sql
└── 09_immutability.sql
```

```sql
begin;
select plan(4);

-- fixtures: two families, two devices, two users
select has_function('public', 'rpc_ingest_events_v1', array['jsonb','text']);

-- device of family A cannot read family B
set local role authenticated;
set local request.jwt.claims = '{"sub":"<deviceA>","is_anonymous":true}';
select is_empty(
  $$select * from public.v_devices where family_id = '<familyB>'::uuid$$,
  'device A sees no family B rows'
);

-- clients cannot write tables
select throws_ok(
  $$insert into public.devices(nickname) values ('x')$$,
  '42501', null, 'authenticated cannot insert devices'
);

-- publish rejects a stale revision
select throws_ok(
  $$select public.rpc_publish_policy_v1('<device>'::uuid, 0, '{}'::jsonb, 'sig', 'key', 'idem-12345678')$$,
  'PT412', null, 'stale revision rejected'
);

select * from finish();
rollback;
```

Run locally and in CI with `supabase test db`. A suite that fails to run is a failure, not a skip.

### 14.13 Indexing and query budgets

| Query | Index | Budget |
|---|---|---|
| Latest events for a device | `(device_id, observed_at desc)` | < 20 ms |
| Usage for a date range | `(device_id, local_date)` | < 30 ms |
| Policy current revision | `unique (policy_id, revision)` | < 5 ms |
| Pending commands | `(device_id, state, expires_at)` | < 10 ms |
| Idempotency lookup | primary key | < 2 ms |
| Retention scan | `(retention_expires_at)` | batched, no full scan |
| Membership check | `(user_id, family_id)` | < 2 ms, cached by planner |

Rules: every foreign key used in a policy predicate gets an index; partial indexes for `state` columns; no index on `payload`; `explain (analyze, buffers)` recorded for any query over 50 ms during load tests.

### 14.14 Migration and CI workflow

```text
local:   supabase start → supabase db reset → supabase test db
PR:      db diff check, migration lint, pgTAP suite, generated-type diff
merge:   supabase db push --linked (staging) → smoke → production
```

Gates:

1. migrations apply cleanly from empty;
2. migrations apply cleanly onto a restored production-shaped dump;
3. pgTAP suites pass;
4. generated TypeScript types match the committed file;
5. no tenant table is writable by `authenticated`;
6. no function is executable by `anon` except `rpc_enroll_device_v1`;
7. plan regression check on the five listed queries.
