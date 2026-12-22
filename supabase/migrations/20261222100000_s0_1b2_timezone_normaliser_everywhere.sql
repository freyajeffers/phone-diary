-- KB-S0-1B2 follow-up / Packet 26 Part B6 (R12-PG-06)
--
-- Timezone input is user input, and `at time zone` raises on a name this
-- server's tzdata does not know (SQLSTATE 22023). 20261209220000 introduced
-- pd_timezone_exists()/pd_safe_timezone() and routed the daily rollup's device
-- select and the alert job through them, but several call sites still convert
-- with a value read straight from a column:
--
--   rpc_device_stats_v1            v_tz := coalesce(nullif(devices.timezone,''),'UTC')
--   rpc_device_usage_v1            same, then date_trunc('day', now() at time zone v_tz)
--   rpc_report_context_snapshot_v1  same, then (now() at time zone v_tz)::date
--   pd_profile_budget_json         p_profile.timezone, in a DECLARE default
--   job_rollup_daily_summaries_v1   v_today := (now() at time zone v_device.timezone)::date
--   rpc_family_daily_summaries_v1   coalesce(nullif(d.timezone,''),'UTC') inline
--
-- devices.timezone is normalised by a trigger on write, but the column predates
-- that trigger and a restored backup or a direct service-role write can carry a
-- value the tzdata no longer knows (zones are renamed and retired). The
-- parent-facing RPCs answered a 500 for that; pd_profile_budget_json raised
-- inside its DECLARE block, before its first statement, so no handler in any
-- caller could attribute it to a profile.
--
-- Every one of those now reads through pd_safe_timezone(), which answers UTC for
-- anything the server does not know. Nothing else about the functions changes:
-- same volatility, arguments, grants and return shape, and a valid zone converts
-- exactly as before (pd_safe_timezone returns the name unchanged when it
-- exists). Each body below is the live definition with only those expressions
-- replaced -- taken from pg_get_functiondef(), not from an older migration, so
-- no later fix is silently reverted by an older body.

begin;

-- ---------------------------------------------------------------------------
-- rpc_device_stats_v1 (20261122174132)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_stats_v1(p_device uuid, p_days integer default 7)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tz text;
  v_days int := greatest(1, least(coalesce(p_days, 7), 90));
  v_from timestamptz := now() - make_interval(days => greatest(1, least(coalesce(p_days, 7), 90)));
begin
  select family_id, public.pd_safe_timezone(timezone)
    into v_family, v_tz
  from public.devices where id = p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  return jsonb_build_object(
    'days', v_days,
    'timezone', v_tz,

    -- One row per day that has activity; empty days are the portal's job to fill
    -- in, not the database's to invent.
    'daily', coalesce((
      select jsonb_agg(row_to_json(d)::jsonb order by d.local_date)
      from (
        select (e.observed_at at time zone v_tz)::date as local_date,
               count(*) as events,
               count(*) filter (where e.event_type = 'APP_FOREGROUND_STARTED') as app_opens,
               count(*) filter (where e.event_type = 'NOTIFICATION_POSTED') as notifications,
               count(*) filter (where e.event_type = 'LOCATION_SAMPLE') as locations,
               count(*) filter (where e.event_type = 'SCREEN_TEXT') as screen_texts,
               count(*) filter (where e.event_type like 'APP_%' and e.event_type <> 'APP_FOREGROUND_STARTED')
                 as app_changes
        from public.device_events e
        where e.device_id = p_device and e.observed_at >= v_from
        group by 1
      ) d
    ), '[]'::jsonb),

    -- The mix, so a parent can see whether they are getting what the policy asked
    -- for rather than assuming it.
    'mix', coalesce((
      select jsonb_object_agg(kind, n)
      from (
        select case
                 when e.event_type = 'NOTIFICATION_POSTED' then 'notifications'
                 when e.event_type = 'APP_FOREGROUND_STARTED' then 'app_opens'
                 when e.event_type in ('APP_INSTALLED','APP_UNINSTALLED','APP_UPDATED') then 'app_changes'
                 when e.event_type = 'LOCATION_SAMPLE' then 'locations'
                 when e.event_type = 'SCREEN_TEXT' then 'screen_texts'
                 else 'other'
               end as kind,
               count(*) as n
        from public.device_events e
        where e.device_id = p_device and e.observed_at >= v_from
        group by 1
      ) m
    ), '{}'::jsonb),

    -- Time per app comes from the platform's own counters, not from our events.
    'top_apps', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.seconds desc)
      from (
        select u.package_name as package,
               max(a.label) as label,
               sum(u.foreground_seconds)::int as seconds
        from public.usage_buckets u
        left join public.device_apps a
          on a.device_id = u.device_id and a.package_name = u.package_name
        where u.device_id = p_device
          and u.local_date >= (now() at time zone v_tz)::date - v_days
        group by 1
        having sum(u.foreground_seconds) > 0
        order by 3 desc
        limit 8
      ) t
    ), '[]'::jsonb),

    -- Capture health: the difference between "nothing happened" and "nothing was
    -- recorded" is the whole reason a parent distrusts a diary.
    'health', jsonb_build_object(
      'last_event_at', (select max(observed_at) from public.device_events where device_id = p_device),
      'last_sync_at', (select last_seen_at from public.devices where id = p_device),
      -- How many apps the parent has excluded, which is real data. The count of
      -- events a block discarded is not stored anywhere yet: ingest drops them and
      -- returns the number to the device. Reporting a zero here would read as
      -- "your blocks caught nothing", so it is absent rather than invented.
      'blocked_apps', coalesce((
        select count(*) from public.app_capture_blocks where device_id = p_device), 0),
      'screen_texts', coalesce((
        select count(*) from public.device_events
        where device_id = p_device and observed_at >= v_from and event_type = 'SCREEN_TEXT'), 0),
      'unembedded', coalesce((
        select count(*)
        from public.device_events e
        left join public.event_embeddings m on m.event_row_id = e.id
        where e.device_id = p_device and e.observed_at >= v_from and m.event_row_id is null), 0))
  );
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_device_usage_v1 (20261123050000)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_usage_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tz text;
  v_paired timestamptz;
  v_basis text;
  v_start timestamptz;
  v_day date;
  v_seconds bigint;
  v_ceiling bigint;
  v_clamped boolean := false;
begin
  select d.family_id, public.pd_safe_timezone(d.timezone), d.created_at
    into v_family, v_tz, v_paired
  from public.devices d
  where d.id = p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_family, array['owner', 'parent']);

  if now() - v_paired < interval '24 hours' then
    v_basis := 'since_pairing';
    v_start := v_paired;
  else
    v_basis := 'today';
    v_start := date_trunc('day', now() at time zone v_tz) at time zone v_tz;
  end if;

  v_day := (v_start at time zone v_tz)::date;

  select coalesce(sum(u.foreground_seconds), 0)
    into v_seconds
  from public.usage_buckets u
  where u.device_id = p_device
    and u.local_date = v_day;

  v_ceiling := greatest(0, extract(epoch from (now() - v_start)))::bigint;
  if v_seconds > v_ceiling then
    v_clamped := true;
    v_seconds := v_ceiling;
  end if;

  return jsonb_build_object(
    'seconds', v_seconds,
    'basis', v_basis,
    'window_start', v_start,
    'local_day', v_day,
    'timezone', v_tz,
    'paired_at', v_paired,
    'ceiling_seconds', v_ceiling,
    'clamped', v_clamped);
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_report_context_snapshot_v1 (20261209091000)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_context_snapshot_v1(p_fields jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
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

  select d.family_id, public.pd_safe_timezone(d.timezone)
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
$function$;

-- ---------------------------------------------------------------------------
-- pd_profile_budget_json (20261209120000)
-- ---------------------------------------------------------------------------
create or replace function public.pd_profile_budget_json(p_profile public.child_profiles)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  -- Through the normaliser: a zone the server no longer knows must not raise
  -- before the first statement, where no caller's handler could attribute it.
  v_date date := (now() at time zone public.pd_safe_timezone(p_profile.timezone))::date;
  v_seq bigint;
  v_apps jsonb;
  v_devices jsonb;
  v_split boolean;
  v_budget integer := 0;
  v_used integer := 0;
  v_remaining integer := 0;
  v_overshoot integer := 0;
begin
  v_seq := public.recompute_shared_budget(p_profile.id, v_date);

  select coalesce(jsonb_agg(jsonb_build_object(
           'package', b.package,
           'budget_seconds', b.budget_seconds,
           'used_seconds', b.used_seconds,
           'remaining_seconds', greatest(b.budget_seconds - b.used_seconds, 0),
           'overshoot_seconds', greatest(b.used_seconds - b.budget_seconds, 0)
         ) order by b.package), '[]'::jsonb),
         coalesce(sum(b.budget_seconds), 0),
         coalesce(sum(b.used_seconds), 0),
         coalesce(sum(greatest(b.budget_seconds - b.used_seconds, 0)), 0),
         coalesce(sum(greatest(b.used_seconds - b.budget_seconds, 0)), 0)
    into v_apps, v_budget, v_used, v_remaining, v_overshoot
  from public.pd_child_budget_rows(p_profile.id, v_date) b
  where b.budget_seconds is not null;

  select coalesce(jsonb_agg(jsonb_build_object(
           'id', d.id,
           'nickname', d.nickname,
           'last_seen_at', d.last_seen_at,
           'stale', (d.last_seen_at is null
                     or d.last_seen_at < now() - make_interval(
                          secs => p_profile.offline_grace_margin_seconds))
         ) order by d.created_at), '[]'::jsonb)
    into v_devices
  from public.devices d
  where d.child_profile_id = p_profile.id
    and d.enrollment_state <> 'revoked';

  -- Two devices, one of them silent past the grace margin: each is counting locally
  -- against a budget it cannot see spend from the other. The overshoot is what that cost.
  v_split := jsonb_array_length(v_devices) > 1 and exists (
    select 1 from jsonb_array_elements(v_devices) e where (e ->> 'stale')::boolean
  );

  return jsonb_build_object(
    'profile_id', p_profile.id,
    'family_id', p_profile.family_id,
    'name', p_profile.name,
    'timezone', p_profile.timezone,
    'local_date', v_date,
    'offline_grace_margin_seconds', p_profile.offline_grace_margin_seconds,
    'seq', v_seq,
    'budget_seconds', v_budget,
    'used_seconds', v_used,
    'remaining_seconds', v_remaining,
    'overshoot_seconds', v_overshoot,
    'split_brain', v_split,
    'apps', v_apps,
    'devices', v_devices,
    'computed_at', now()
  );
end;
$function$;

-- ---------------------------------------------------------------------------
-- job_rollup_daily_summaries_v1 (20261209220000)
-- ---------------------------------------------------------------------------
create or replace function public.job_rollup_daily_summaries_v1(p_days integer default 3)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_days int := greatest(1, least(coalesce(p_days, 3), 31));
  v_algorithm constant int := 1;
  v_device record;
  v_today date;
  v_date date;
  v_sum jsonb;
  v_written int := 0;
  v_touched int := 0;
  v_complete int := 0;
  v_partial int := 0;
  v_degraded int := 0;
  v_failed int := 0;
  v_failed_devices jsonb := '[]'::jsonb;
begin
  for v_device in
    select d.id,
           d.family_id,
           public.pd_safe_timezone(d.timezone) as timezone,
           (coalesce(d.created_at, now()) at time zone public.pd_safe_timezone(d.timezone))::date as started
    from public.devices d
    -- Revoked phones are not rolled up: they are not reporting, and a growing column of
    -- 'degraded' rows for a phone that left the family is not a fact worth storing.
    where d.enrollment_state = 'active'
    order by d.id
  loop
    -- One row that cannot be read is one household's afternoon lost, not every household's.
    -- The device is named in the reply rather than the message being swallowed: a rollup
    -- that stopped for everybody was the original bug, and a rollup that hides the phone it
    -- could not read would be the same silence in a quieter voice.
    begin
      -- The loop variable was normalised in the select above, so this cast cannot
      -- raise for a zone name.
      v_today := (now() at time zone v_device.timezone)::date;

      for i in 0 .. (v_days - 1) loop
        v_date := v_today - i;
        if v_date < v_device.started then
          continue;
        end if;

        v_sum := public.daily_summary_compute(v_device.id, v_date);

        insert into public.daily_summaries (
          family_id, device_id, local_date, timezone,
          total_foreground_seconds, top_apps, completeness, aggregation_version, bucket_rows)
        values (
          v_device.family_id, v_device.id, v_date, v_device.timezone,
          (v_sum ->> 'total_foreground_seconds')::int,
          v_sum -> 'top_apps',
          v_sum ->> 'completeness',
          v_algorithm,
          (v_sum ->> 'bucket_rows')::int)
        on conflict (device_id, local_date, aggregation_version) do update
          set total_foreground_seconds = excluded.total_foreground_seconds,
              top_apps = excluded.top_apps,
              completeness = excluded.completeness,
              bucket_rows = excluded.bucket_rows,
              timezone = excluded.timezone,
              computed_at = now()
          -- Only when the day actually changed. An hourly job that rewrites 40 unchanged
          -- rows an hour is 1,000 dead tuples a day per device on a free tier.
          where public.daily_summaries.total_foreground_seconds is distinct from excluded.total_foreground_seconds
             or public.daily_summaries.top_apps is distinct from excluded.top_apps
             or public.daily_summaries.completeness is distinct from excluded.completeness
             or public.daily_summaries.timezone is distinct from excluded.timezone;

        get diagnostics v_touched = row_count;
        v_written := v_written + v_touched;

        case v_sum ->> 'completeness'
          when 'complete' then v_complete := v_complete + 1;
          when 'partial' then v_partial := v_partial + 1;
          else v_degraded := v_degraded + 1;
        end case;
      end loop;
    exception when others then
      v_failed := v_failed + 1;
      if jsonb_array_length(v_failed_devices) < 20 then
        v_failed_devices := v_failed_devices || jsonb_build_array(v_device.id);
      end if;
    end;
  end loop;

  return jsonb_build_object(
    'days', v_days,
    'summaries', v_written,
    'complete', v_complete,
    'partial', v_partial,
    'degraded', v_degraded,
    'failed', v_failed,
    'failed_devices', v_failed_devices);
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_family_daily_summaries_v1 (20261209090000)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_family_daily_summaries_v1(p_family uuid, p_days integer default 30)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_days int := greatest(1, least(coalesce(p_days, 30), 730));
  v_device record;
  v_today date;
  v_sum jsonb;
  v_rows jsonb := '[]'::jsonb;
  v_days_json jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  for v_device in
    select d.id,
           public.pd_safe_timezone(d.timezone) as timezone,
           (coalesce(d.created_at, now()) at time zone public.pd_safe_timezone(d.timezone))::date as started
    from public.devices d
    where d.family_id = p_family
    order by d.created_at, d.id
  loop
    v_today := (now() at time zone v_device.timezone)::date;

    select coalesce(
             jsonb_agg(
               jsonb_build_object(
                 'local_date', s.local_date,
                 'total_foreground_seconds', s.total_foreground_seconds,
                 'top_apps', s.top_apps,
                 'completeness', s.completeness,
                 'summary_id', s.id,
                 'provisional', false)
               order by s.local_date),
             '[]'::jsonb)
      into v_days_json
    from public.daily_summaries s
    where s.device_id = v_device.id
      and s.local_date between v_today - (v_days - 1) and v_today - 1;

    if v_today >= v_device.started then
      v_sum := public.daily_summary_compute(v_device.id, v_today);
      if (v_sum ->> 'bucket_rows')::int > 0 then
        v_days_json := v_days_json || jsonb_build_array(
          jsonb_build_object(
            'local_date', v_today,
            'total_foreground_seconds', (v_sum ->> 'total_foreground_seconds')::int,
            'top_apps', v_sum -> 'top_apps',
            'completeness', v_sum ->> 'completeness',
            'summary_id', null,
            'provisional', true));
      end if;
    end if;

    v_rows := v_rows || jsonb_build_array(
      jsonb_build_object(
        'device_id', v_device.id,
        'timezone', v_device.timezone,
        'started_on', v_device.started,
        'days', v_days_json));
  end loop;

  return jsonb_build_object('days', v_days, 'devices', v_rows);
end;
$function$;

commit;
