-- context snapshots — what the phone was doing, not what it was saying.
--
-- A usage number answers "how long". It does not answer "was the phone in her hand at
-- 11pm, or was it charging on the hall table". This migration adds the smallest record
-- that can answer the second question: one bounded snapshot per sync, with an explicit
-- status word beside every field.
--
-- Three properties are structural rather than conventional:
--
--   * A field is either a real reading (`state: ok` with a typed value), `unavailable`,
--     or `permission_denied`. There is no fourth shape and no null-with-no-explanation,
--     because "the phone did not say" and "the phone could not say" are different facts
--     and a parent reading "charging: unknown" is being told neither.
--   * A snapshot is at most 1,024 bytes and at most sixteen fields, enforced by a CHECK
--     on the table as well as by the RPC. This is a context line, not a log.
--   * It is Class C: seven days, enforced by `expires_at` and swept by the retention job.
--     It is also Priority-2: above 80% of the storage budget new snapshots are shed
--     before anything a parent would call history — the RPC says so in its reply rather
--     than failing, so the phone does not retry a snapshot that is meant to be droppable.
--
-- One snapshot per fifteen minutes, configurable downwards to a minute for tests and
-- upwards to an hour, because the sync interval is the phone's business and the floor is
-- the server's.

-- ---------------------------------------------------------------------------
-- What a field may be
--
-- One immutable function, so the table's CHECK, the RPC and the tests all agree on the
-- vocabulary. A new field is a migration with a case here, not a string a client invents.
-- ---------------------------------------------------------------------------
create or replace function public.context_field_valid(p_key text, p_value jsonb)
returns boolean
language sql
immutable
as $$
  select case p_key
    when 'battery_pct' then
      jsonb_typeof(p_value) = 'number'
      and (p_value #>> '{}') ~ '^(100|[0-9]{1,2})$'
    when 'is_charging' then jsonb_typeof(p_value) = 'boolean'
    when 'battery_saver' then jsonb_typeof(p_value) = 'boolean'
    when 'network_type' then
      jsonb_typeof(p_value) = 'string'
      and (p_value #>> '{}') in ('wifi', 'cellular', 'ethernet', 'none', 'vpn', 'other')
    when 'dnd_mode' then
      jsonb_typeof(p_value) = 'string'
      and (p_value #>> '{}') in ('off', 'priority', 'alarms', 'total_silence')
    when 'screen_rotation' then
      jsonb_typeof(p_value) = 'string'
      and (p_value #>> '{}') in ('portrait', 'landscape', 'reverse_portrait', 'reverse_landscape', 'undetermined')
    when 'theme_mode' then
      jsonb_typeof(p_value) = 'string'
      and (p_value #>> '{}') in ('light', 'dark')
    when 'fold_state' then
      jsonb_typeof(p_value) = 'string'
      and (p_value #>> '{}') in ('flat', 'folded', 'half_open')
    when 'sensors' then
      jsonb_typeof(p_value) = 'object'
      and octet_length(p_value::text) <= 512
    else false
  end;
$$;

comment on function public.context_field_valid(text, jsonb) is
  'The closed vocabulary of a context snapshot field, and the type each one must carry.';

-- ---------------------------------------------------------------------------
-- The record
-- ---------------------------------------------------------------------------
create table if not exists public.context_snapshots (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  captured_at timestamptz not null default now(),
  local_date date not null,
  fields jsonb not null,
  expires_at timestamptz not null default (now() + interval '7 days'),
  constraint context_snapshots_fields_object check (jsonb_typeof(fields) = 'object'),
  constraint context_snapshots_fields_bytes check (octet_length(fields::text) <= 1024),
  constraint context_snapshots_field_count check (jsonb_array_length(jsonb_path_query_array(fields, '$.*')) between 1 and 16),
  constraint context_snapshots_ttl check (expires_at <= captured_at + interval '7 days')
);

comment on table public.context_snapshots is
  'Class C context snapshots (<= 1 KB, <= 7 days): battery, network, DND, rotation, theme, fold, sensor states.';

create index if not exists context_snapshots_device_time_idx
  on public.context_snapshots (device_id, captured_at desc);
create index if not exists context_snapshots_expiry_idx
  on public.context_snapshots (expires_at);

alter table public.context_snapshots enable row level security;

drop policy if exists context_snapshots_read on public.context_snapshots;
create policy context_snapshots_read on public.context_snapshots
  for select to authenticated
  using (public.is_family_member(family_id));

-- A parent may read the phone's context and nobody may write it from a client: the
-- device RPC below is the only writer.
revoke all on public.context_snapshots from anon, authenticated;
grant select on public.context_snapshots to authenticated;

-- ---------------------------------------------------------------------------
-- The phone reports one
--
-- Three answers, all of them truthful:
--   stored     the snapshot is on record
--   shed       above the storage ceiling, so it was dropped on purpose (Priority 2)
--   throttled  a snapshot arrived less than the floor interval ago
--
-- None of them is an error: the phone's sync is not a command, and a dropped context line
-- must not block the events in the same check-in.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_context_snapshot_v1(p_fields jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_tz text;
  v_today date;
  v_min_seconds int := coalesce(nullif(current_setting('app.context_snapshot_min_seconds', true), '')::int, 900);
  v_ttl_days int := coalesce(nullif(current_setting('app.context_snapshot_ttl_days', true), '')::int, 7);
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_ratio numeric := coalesce(nullif(current_setting('app.context_shed_ratio', true), '')::numeric, 0.80);
  v_last timestamptz;
  v_key text;
  v_entry jsonb;
  v_state text;
  v_value jsonb;
  v_clean jsonb := '{}'::jsonb;
  v_id uuid;
  v_ratio numeric;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_fields) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'fields must be an object';
  end if;

  if p_fields = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a snapshot with no fields says nothing';
  end if;

  -- Priority-2 shedding, checked before anything is parsed: a full database must not
  -- spend work storing what it is about to throw away.
  v_budget := greatest(v_budget, 1);
  v_ratio := pg_database_size(current_database())::numeric / v_budget::numeric;
  if v_ratio >= v_shed_ratio then
    return jsonb_build_object(
      'stored', false,
      'shed', true,
      'used_ratio', round(v_ratio, 3),
      'fields', 0);
  end if;

  for v_key, v_entry in select key, value from jsonb_each(p_fields) loop
    if not (case v_key
              when 'battery_pct' then true
              when 'is_charging' then true
              when 'battery_saver' then true
              when 'network_type' then true
              when 'dnd_mode' then true
              when 'screen_rotation' then true
              when 'theme_mode' then true
              when 'fold_state' then true
              when 'sensors' then true
              else false
            end) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a context field', v_key);
    end if;

    if jsonb_typeof(v_entry) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s must be {state, value}', v_key);
    end if;

    v_state := v_entry ->> 'state';
    if v_state is null or v_state not in ('ok', 'unavailable', 'permission_denied') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s state must be ok, unavailable or permission_denied', v_key);
    end if;

    if v_state = 'ok' then
      v_value := v_entry -> 'value';
      if v_value is null then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = format('%s is ok but carries no value', v_key);
      end if;
      if not public.context_field_valid(v_key, v_value) then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = format('%s has a value outside its vocabulary', v_key);
      end if;
      -- Rebuilt, not stored as sent: an unknown extra key inside the entry would
      -- otherwise ride along into a table whose size budget assumes this shape.
      v_clean := v_clean || jsonb_build_object(
        v_key, jsonb_build_object('state', 'ok', 'value', v_value));
    else
      v_clean := v_clean || jsonb_build_object(v_key, jsonb_build_object('state', v_state));
    end if;
  end loop;

  if octet_length(v_clean::text) > 1024 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'a context snapshot is at most 1024 bytes';
  end if;

  -- A snapshot from the same minute twice is not two facts. The floor is the sync
  -- interval, and a clock that drifted a few seconds must not raise an error the phone
  -- would retry forever.
  v_min_seconds := greatest(60, least(v_min_seconds, 3600));
  select max(c.captured_at) into v_last
  from public.context_snapshots c
  where c.device_id = v_device;

  if v_last is not null and v_last > now() - make_interval(secs => v_min_seconds) then
    return jsonb_build_object(
      'stored', false,
      'throttled', true,
      'seconds_since_last', extract(epoch from now() - v_last)::int,
      'fields', 0);
  end if;

  select d.family_id, coalesce(nullif(d.timezone, ''), 'UTC')
    into v_family, v_tz
  from public.devices d
  where d.id = v_device;

  v_today := (now() at time zone v_tz)::date;
  v_ttl_days := greatest(1, least(v_ttl_days, 7));

  insert into public.context_snapshots (family_id, device_id, local_date, fields, expires_at)
  values (
    v_family, v_device, v_today, v_clean,
    now() + make_interval(days => v_ttl_days))
  returning id into v_id;

  return jsonb_build_object(
    'stored', true,
    'snapshot_id', v_id,
    'expires_in_days', v_ttl_days,
    'fields', jsonb_array_length(jsonb_path_query_array(v_clean, '$.*')));
end;
$$;

revoke all on function public.rpc_report_context_snapshot_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_context_snapshot_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- A parent reads the latest one
-- ---------------------------------------------------------------------------
create or replace function public.rpc_latest_context_snapshot_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_row record;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select c.captured_at, c.fields
    into v_row
  from public.context_snapshots c
  where c.device_id = p_device
    and c.expires_at > now()
  order by c.captured_at desc
  limit 1;

  if not found then
    return jsonb_build_object('available', false);
  end if;

  return jsonb_build_object(
    'available', true,
    'captured_at', v_row.captured_at,
    'fields', v_row.fields);
end;
$$;

revoke all on function public.rpc_latest_context_snapshot_v1(uuid) from public, anon;
grant execute on function public.rpc_latest_context_snapshot_v1(uuid) to authenticated;
