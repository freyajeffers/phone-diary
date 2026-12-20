-- 20261220020000 — immutable usage evidence and per-device daily Merkle roots.
--
-- Usage buckets are evidence, not a mutable cache.  A later report appends a new
-- row (or is rejected by the caller); it never rewrites an earlier observation.
-- The root table is likewise append-only: once a day has been witnessed, a later
-- mutation is reported by verification rather than silently replacing the root.

begin;

-- ---------------------------------------------------------------------------
-- 1. Usage buckets are append-only, including under replica-mode sessions.
-- ---------------------------------------------------------------------------

drop trigger if exists usage_buckets_no_update on public.usage_buckets;
drop trigger if exists usage_buckets_delete_guard on public.usage_buckets;
drop trigger if exists usage_buckets_truncate_guard on public.usage_buckets;

create trigger usage_buckets_no_update
  before update on public.usage_buckets
  for each row execute function public.deny_update();

create trigger usage_buckets_delete_guard
  before delete on public.usage_buckets
  for each row execute function public.deny_update();

create trigger usage_buckets_truncate_guard
  before truncate on public.usage_buckets
  for each statement execute function public.deny_truncate();

alter table public.usage_buckets
  enable always trigger usage_buckets_no_update;
alter table public.usage_buckets
  enable always trigger usage_buckets_delete_guard;
alter table public.usage_buckets
  enable always trigger usage_buckets_truncate_guard;

-- Keep the grant floor explicit.  The RPCs remain the normal write path; the
-- service role is the only role allowed to append or finalize evidence directly.
revoke all on public.usage_buckets from public, anon, authenticated;
grant select on public.usage_buckets to authenticated;
grant insert, select on public.usage_buckets to service_role;

-- ---------------------------------------------------------------------------
-- 2. One immutable root per device and local day.
-- ---------------------------------------------------------------------------

create table if not exists public.usage_bucket_merkle_roots (
  device_id uuid not null references public.devices(id) on delete restrict,
  local_date date not null,
  root_sha256 text not null check (root_sha256 ~ '^[0-9a-f]{64}$'),
  leaf_count bigint not null check (leaf_count >= 0),
  created_at timestamptz not null default now(),
  primary key (device_id, local_date)
);

comment on table public.usage_bucket_merkle_roots is
  'Append-only per-device daily Merkle roots over usage_buckets; recomputable evidence.';
comment on column public.usage_bucket_merkle_roots.root_sha256 is
  'SHA-256 Merkle root using PD_USAGE_BUCKET_LEAF_V1 and PD_USAGE_BUCKET_NODE_V1.';

alter table public.usage_bucket_merkle_roots enable row level security;

create policy usage_bucket_merkle_roots_read on public.usage_bucket_merkle_roots
  for select to authenticated
  using (
    device_id = public.current_device_id()
    or exists (
      select 1
      from public.devices d
      where d.id = usage_bucket_merkle_roots.device_id
        and public.is_family_member(d.family_id)
    )
  );

create or replace function public.pd_usage_bucket_roots_no_write()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  raise exception using errcode = 'PT403', message = 'APPEND_ONLY',
    detail = tg_table_name;
end;
$$;

revoke all on function public.pd_usage_bucket_roots_no_write() from public, anon, authenticated;

drop trigger if exists usage_bucket_merkle_roots_no_update
  on public.usage_bucket_merkle_roots;
drop trigger if exists usage_bucket_merkle_roots_no_delete
  on public.usage_bucket_merkle_roots;
drop trigger if exists usage_bucket_merkle_roots_no_truncate
  on public.usage_bucket_merkle_roots;

create trigger usage_bucket_merkle_roots_no_update
  before update on public.usage_bucket_merkle_roots
  for each row execute function public.pd_usage_bucket_roots_no_write();
create trigger usage_bucket_merkle_roots_no_delete
  before delete on public.usage_bucket_merkle_roots
  for each row execute function public.pd_usage_bucket_roots_no_write();
create trigger usage_bucket_merkle_roots_no_truncate
  before truncate on public.usage_bucket_merkle_roots
  for each statement execute function public.deny_truncate();

alter table public.usage_bucket_merkle_roots
  enable always trigger usage_bucket_merkle_roots_no_update;
alter table public.usage_bucket_merkle_roots
  enable always trigger usage_bucket_merkle_roots_no_delete;
alter table public.usage_bucket_merkle_roots
  enable always trigger usage_bucket_merkle_roots_no_truncate;

revoke all on public.usage_bucket_merkle_roots from public, anon, authenticated;
grant select on public.usage_bucket_merkle_roots to authenticated;
grant insert, select on public.usage_bucket_merkle_roots to service_role;

-- ---------------------------------------------------------------------------
-- 3. Deterministic leaf and tree functions.
-- ---------------------------------------------------------------------------
-- The byte-for-byte leaf input is deliberately explicit.  Dates are ISO dates,
-- UUIDs are their canonical lowercase text, counters are decimal text, and NULL
-- dimensions use the empty string.  Rows are sorted by leaf hash, making the
-- result independent of scan/index order.  Odd nodes are duplicated.

create or replace function public.pd_usage_bucket_leaf_sha256(
  p_device_id uuid,
  p_local_date date,
  p_timezone text,
  p_package_name text,
  p_category text,
  p_foreground_seconds integer,
  p_source text,
  p_completeness text,
  p_sync_proof_id uuid
)
returns text
language sql
immutable
parallel safe
set search_path = public, pg_temp
as $$
  select encode(extensions.digest(
    convert_to(
      'PD_USAGE_BUCKET_LEAF_V1|' ||
      coalesce(p_device_id::text, '') || '|' ||
      coalesce(to_char(p_local_date, 'YYYY-MM-DD'), '') || '|' ||
      coalesce(p_timezone, '') || '|' ||
      coalesce(p_package_name, '') || '|' ||
      coalesce(p_category, '') || '|' ||
      coalesce(p_foreground_seconds::text, '') || '|' ||
      coalesce(p_source, '') || '|' ||
      coalesce(p_completeness, '') || '|' ||
      coalesce(p_sync_proof_id::text, ''),
      'UTF8'),
    'sha256'), 'hex');
$$;

revoke all on function public.pd_usage_bucket_leaf_sha256(
  uuid, date, text, text, text, integer, text, text, uuid)
  from public, anon, authenticated;
grant execute on function public.pd_usage_bucket_leaf_sha256(
  uuid, date, text, text, text, integer, text, text, uuid) to service_role;

create or replace function public.pd_usage_device_daily_merkle(
  p_device_id uuid,
  p_local_date date
)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_level text[];
  v_next text[];
  v_i integer;
begin
  select coalesce(array_agg(leaf order by leaf), '{}'::text[])
    into v_level
  from (
    select public.pd_usage_bucket_leaf_sha256(
      u.device_id, u.local_date, u.timezone, u.package_name, u.category,
      u.foreground_seconds, u.source, u.completeness, u.sync_proof_id) as leaf
    from public.usage_buckets u
    where u.device_id = p_device_id
      and u.local_date = p_local_date
  ) leaves;

  if coalesce(array_length(v_level, 1), 0) = 0 then
    return encode(extensions.digest(''::bytea, 'sha256'), 'hex');
  end if;

  while array_length(v_level, 1) > 1 loop
    v_next := '{}'::text[];
    v_i := 1;
    while v_i <= array_length(v_level, 1) loop
      v_next := v_next || encode(extensions.digest(
        convert_to('PD_USAGE_BUCKET_NODE_V1|' ||
          v_level[v_i] ||
          case when v_i + 1 <= array_length(v_level, 1)
               then v_level[v_i + 1] else v_level[v_i] end,
          'UTF8'), 'sha256'), 'hex');
      v_i := v_i + 2;
    end loop;
    v_level := v_next;
  end loop;

  return v_level[1];
end;
$$;

revoke all on function public.pd_usage_device_daily_merkle(uuid, date)
  from public, anon, authenticated;
grant execute on function public.pd_usage_device_daily_merkle(uuid, date) to service_role;

-- ---------------------------------------------------------------------------
-- 4. Finalize and verify roots.
-- ---------------------------------------------------------------------------

create or replace function public.pd_record_usage_device_daily_merkle(
  p_device_id uuid,
  p_local_date date
)
returns text
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_root text := public.pd_usage_device_daily_merkle(p_device_id, p_local_date);
  v_count bigint;
  v_existing text;
begin
  select count(*) into v_count
  from public.usage_buckets
  where device_id = p_device_id and local_date = p_local_date;

  insert into public.usage_bucket_merkle_roots(device_id, local_date, root_sha256, leaf_count)
  values (p_device_id, p_local_date, v_root, v_count)
  on conflict (device_id, local_date) do nothing;

  select root_sha256 into v_existing
  from public.usage_bucket_merkle_roots
  where device_id = p_device_id and local_date = p_local_date;

  if v_existing is distinct from v_root then
    raise exception using errcode = 'PT409', message = 'ROOT_ALREADY_EXISTS',
      detail = 'usage buckets no longer match the stored daily root';
  end if;
  return v_existing;
end;
$$;

revoke all on function public.pd_record_usage_device_daily_merkle(uuid, date)
  from public, anon, authenticated;
grant execute on function public.pd_record_usage_device_daily_merkle(uuid, date) to service_role;

create or replace function public.pd_verify_usage_device_daily_merkle(
  p_device_id uuid,
  p_local_date date
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_stored public.usage_bucket_merkle_roots%rowtype;
  v_actual text := public.pd_usage_device_daily_merkle(p_device_id, p_local_date);
  v_count bigint;
begin
  select * into v_stored
  from public.usage_bucket_merkle_roots
  where device_id = p_device_id and local_date = p_local_date;
  select count(*) into v_count
  from public.usage_buckets
  where device_id = p_device_id and local_date = p_local_date;

  return jsonb_build_object(
    'device_id', p_device_id,
    'local_date', p_local_date,
    'stored_root', v_stored.root_sha256,
    'computed_root', v_actual,
    'stored_leaf_count', v_stored.leaf_count,
    'computed_leaf_count', v_count,
    'root_present', v_stored.device_id is not null,
    'valid', v_stored.device_id is not null
      and v_stored.root_sha256 = v_actual
      and v_stored.leaf_count = v_count
  );
end;
$$;

revoke all on function public.pd_verify_usage_device_daily_merkle(uuid, date)
  from public, anon, authenticated;
grant execute on function public.pd_verify_usage_device_daily_merkle(uuid, date) to service_role;

-- The historical ingest RPC used ON CONFLICT DO UPDATE.  Keep its public contract and
-- proof creation, but make a re-report a counted no-op: an immutable bucket cannot be
-- rewritten.  This is the smallest compatibility rewrite and does not change its caller
-- authorization, validation, or device-lock behavior.
create or replace function public.rpc_ingest_usage_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
  v_rows int;
  v_proof uuid;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;
  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 200 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 200 usage buckets per batch';
  end if;

  v_family := public.pd_require_active_device(v_device, true);
  v_proof := public.pd_record_device_batch_proof(v_family, v_device, p_batch);

  begin
    with incoming as (
      select *
      from jsonb_to_recordset(p_batch) as x(
        local_date date, timezone text, package_name text, category text,
        foreground_seconds int, source text, completeness text
      )
    ), valid as (
      select i.*
      from incoming i
      where i.local_date is not null
        and i.package_name is not null
        and i.local_date <= current_date
    ), inserted as (
      insert into public.usage_buckets (
        family_id, device_id, local_date, timezone, package_name, category,
        foreground_seconds, source, completeness, last_sync_at, sync_proof_id
      )
      select v_family, v_device, i.local_date, coalesce(i.timezone, 'UTC'),
             i.package_name, i.category, greatest(coalesce(i.foreground_seconds, 0), 0),
             coalesce(i.source, 'usage_stats'), coalesce(i.completeness, 'partial'),
             now(), v_proof
      from valid i
      on conflict (device_id, local_date, package_name, source) do nothing
      returning 1
    )
    select (select count(*) from valid)::int into v_rows;

    update public.devices set last_seen_at = now() where id = v_device;
    return jsonb_build_object(
      'accepted', v_rows,
      'rejected', greatest(v_count - v_rows, 0),
      'sync_proof_id', v_proof
    );
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'usage batch contains an invalid typed field';
  end;
end;
$$;

revoke all on function public.rpc_ingest_usage_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_usage_v1(jsonb) to authenticated;

commit;
