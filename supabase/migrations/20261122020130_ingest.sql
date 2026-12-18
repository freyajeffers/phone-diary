-- ingest — device events, usage buckets, and the batched sync envelope
--
-- §13.8 / §16: the device sends one envelope per cycle. Every collection is
-- atomic on its own, duplicates are silent no-ops, and the queue is only
-- trimmed client-side for items the server explicitly accepted.
--
-- Server retention here is a diagnostic window (72 h), not history: per §19.4
-- the device is the system of record for events older than that.

create table public.device_events (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  event_id uuid not null,
  event_type text not null,
  schema_version integer not null default 1 check (schema_version between 1 and 3),
  observed_at timestamptz not null,
  recorded_at timestamptz not null,
  received_at timestamptz not null default now(),
  timezone text,
  status text not null default 'observed'
    check (status in ('observed', 'inferred', 'unavailable', 'permission_denied', 'estimated')),
  source text not null default 'device',
  consent_category text,
  consent_version integer,
  policy_revision integer,
  payload jsonb not null default '{}'::jsonb,
  prev_hash text not null,
  entry_hash text not null,
  retention_expires_at timestamptz not null,
  unique (device_id, event_id)
);

create index device_events_device_time_idx on public.device_events (device_id, observed_at desc);
create index device_events_family_time_idx on public.device_events (family_id, observed_at desc);
create index device_events_retention_idx on public.device_events (retention_expires_at);

comment on table public.device_events is
  'Append-only diagnostic buffer (72 h). Hash-chained per device; see verify_device_chain().';

create table public.usage_buckets (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  local_date date not null,
  timezone text not null default 'UTC',
  package_name text not null,
  category text,
  foreground_seconds integer not null check (foreground_seconds >= 0),
  source text not null default 'usage_stats' check (source in ('usage_stats', 'device_report', 'estimated')),
  completeness text not null default 'partial' check (completeness in ('complete', 'partial', 'estimated')),
  last_sync_at timestamptz not null default now(),
  unique (device_id, local_date, package_name, source)
);

create index usage_buckets_device_date_idx on public.usage_buckets (device_id, local_date);

-- ---------------------------------------------------------------------------
-- Per-device hash chain (§17.6)
--
-- Concurrency: the client sends one envelope at a time (§16.6), and a batch is
-- a single statement, so inserts for one device are serialized in practice.
-- ---------------------------------------------------------------------------
create or replace function public.chain_device_events()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_prev text;
begin
  select entry_hash into v_prev
  from public.device_events
  where device_id = new.device_id
  order by received_at desc, event_id desc
  limit 1;

  v_prev := coalesce(v_prev, repeat('0', 64));
  new.prev_hash := v_prev;
  new.entry_hash := encode(
    extensions.digest(v_prev || '|' || new.event_id::text || '|' || new.payload::text, 'sha256'),
    'hex');
  return new;
end;
$$;

create trigger device_events_chain
  before insert on public.device_events
  for each row execute function public.chain_device_events();

create trigger device_events_no_update
  before update on public.device_events
  for each row execute function public.deny_update();

-- Verification starts from the oldest retained row, because retention deletes
-- whole rows from the front of the chain (§17.5): the anchor is that row's
-- prev_hash, and every later row must link to its predecessor.
create or replace function public.verify_device_chain(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_prev text := null;
  v_broken int := 0;
  v_entries int := 0;
begin
  for r in
    select event_id, prev_hash, entry_hash
    from public.device_events
    where device_id = p_device
    order by received_at, event_id
  loop
    if v_prev is not null and r.prev_hash <> v_prev then
      v_broken := v_broken + 1;
    end if;
    v_prev := r.entry_hash;
    v_entries := v_entries + 1;
  end loop;

  return jsonb_build_object('entries', v_entries, 'broken', v_broken);
end;
$$;

revoke all on function public.verify_device_chain(uuid) from public, anon;
grant execute on function public.verify_device_chain(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Ingest: events
-- ---------------------------------------------------------------------------
create or replace function public.rpc_ingest_events_v1(p_batch jsonb)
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
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  begin
    with incoming as (
      select *
      from jsonb_to_recordset(p_batch) as x(
        event_id uuid,
        event_type text,
        schema_version int,
        observed_at timestamptz,
        recorded_at timestamptz,
        timezone text,
        status text,
        source text,
        consent_category text,
        consent_version int,
        policy_revision int,
        payload jsonb
      )
    ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, v_device, i.event_id, i.event_type, coalesce(i.schema_version, 1),
           i.observed_at, coalesce(i.recorded_at, i.observed_at), i.timezone,
           coalesce(i.status, 'observed'), coalesce(i.source, 'device'),
           i.consent_category, i.consent_version, i.policy_revision,
           coalesce(i.payload, '{}'::jsonb),
           now() + interval '72 hours'
    from incoming i
    where i.event_id is not null
      and i.event_type is not null
      and i.observed_at is not null
      -- coalesce here too: filtering the raw column would drop every row that
      -- omits schema_version, because NULL between 1 and 3 is NULL, not true
      and coalesce(i.schema_version, 1) between 1 and 3
      and i.observed_at > now() - interval '30 days'
      and i.observed_at < now() + interval '5 minutes'
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = v_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted, 0)
  );
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'event batch contains an invalid typed field';
  end;
end;
$$;

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Ingest: usage buckets (upsert — a later, more complete report wins)
-- ---------------------------------------------------------------------------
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

  select family_id into v_family from public.devices where id = v_device;

  begin
    with incoming as (
      select *
      from jsonb_to_recordset(p_batch) as x(
        local_date date,
        timezone text,
        package_name text,
        category text,
        foreground_seconds int,
        source text,
        completeness text
      )
    ), upserted as (
    insert into public.usage_buckets (
      family_id, device_id, local_date, timezone, package_name, category,
      foreground_seconds, source, completeness, last_sync_at
    )
    select v_family, v_device, i.local_date, coalesce(i.timezone, 'UTC'),
           i.package_name, i.category, greatest(coalesce(i.foreground_seconds, 0), 0),
           coalesce(i.source, 'usage_stats'), coalesce(i.completeness, 'partial'), now()
    from incoming i
    where i.local_date is not null and i.package_name is not null
      and i.local_date <= current_date
    on conflict (device_id, local_date, package_name, source) do update
      set foreground_seconds = greatest(public.usage_buckets.foreground_seconds,
                                        excluded.foreground_seconds),
          category = coalesce(excluded.category, public.usage_buckets.category),
          completeness = excluded.completeness,
          last_sync_at = now()
    returning 1
  )
  select count(*) into v_rows from upserted;

  update public.devices set last_seen_at = now() where id = v_device;

  return jsonb_build_object(
    'accepted', v_rows,
    'rejected', greatest(v_count - v_rows, 0)
  );
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'usage batch contains an invalid typed field';
  end;
end;
$$;

revoke all on function public.rpc_ingest_usage_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_usage_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Heartbeat: cheap liveness and capability reporting
-- ---------------------------------------------------------------------------
create or replace function public.rpc_heartbeat_v1(p_state jsonb default '{}'::jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  update public.devices
     set last_seen_at = now(),
         app_version = coalesce(p_state ->> 'app_version', app_version),
         os_version = coalesce(p_state ->> 'os_version', os_version)
   where id = v_device;

  return jsonb_build_object('ok', true, 'server_time', now());
end;
$$;

revoke all on function public.rpc_heartbeat_v1(jsonb) from public, anon;
grant execute on function public.rpc_heartbeat_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Sync envelope (§16): one call per cycle
--
-- Order matters: acknowledgements, then usage, then events, then heartbeat.
-- Each collection is atomic on its own; a rejection in one does not roll back
-- another. Returns the current policy so the device needs no second call.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_envelope) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'envelope must be an object';
  end if;

  if octet_length(p_envelope::text) > 1048576 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'envelope exceeds 1 MB';
  end if;

  v_usage := p_envelope -> 'usage';
  if jsonb_typeof(v_usage) = 'array' and jsonb_array_length(v_usage) > 0 then
    v_result_usage := public.rpc_ingest_usage_v1(v_usage);
  end if;

  v_events := p_envelope -> 'events';
  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_result_events := public.rpc_ingest_events_v1(v_events);
  end if;

  if jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.rpc_heartbeat_v1(p_envelope -> 'heartbeat');
  end if;

  v_policy := public.rpc_fetch_policy_v1();

  return jsonb_build_object(
    'events', v_result_events,
    'usage', v_result_usage,
    'policy', v_policy,
    'server_time', now()
  );
end;
$$;

revoke all on function public.rpc_sync_v1(jsonb) from public, anon;
grant execute on function public.rpc_sync_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security
-- ---------------------------------------------------------------------------
alter table public.device_events enable row level security;
alter table public.usage_buckets enable row level security;

create policy device_events_read on public.device_events
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

create policy usage_buckets_read on public.usage_buckets
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

revoke all on public.device_events, public.usage_buckets from anon, authenticated;
grant select on public.device_events, public.usage_buckets to authenticated;
