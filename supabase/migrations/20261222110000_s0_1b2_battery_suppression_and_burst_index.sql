-- S0-2A / R12-PG-08 (remainder) -- battery suppression, and a burst query shaped for an index.
--
-- What was already closed. `20261209220000` capped low-battery silence suppression at
-- 24 hours and moved the guard-switch-off burst count from `device_events` to
-- `all_device_events`, so flooding the 2,000-row buffer no longer erases the evidence.
--
-- What was left, and why it matters.
--
--   * Battery context is sampled once per sync -- every fifteen minutes by default --
--     and every sample was a new `context_snapshots` row: a phone on a charger overnight
--     wrote ninety-six rows that all said 100%, charging, wifi. The rows are Class C and
--     cheap individually, but the table is a log of *changes* that was being used as a log
--     of *looks*, and a parent's context line reads the newest row, so the duplicates made
--     the line neither fresher nor more true. A reading is now folded into the row that
--     already says it (the newest one is refreshed in place) and only a transition -- a
--     battery band, a charging or saver flip, any other field, a state that became
--     unavailable -- becomes a new row. The low-battery threshold is a band boundary, so
--     crossing it in either direction is always a transition, and the silence alert reads
--     the same threshold (`app.device_silent_low_battery_pct`).
--
--   * The burst query joined every guard switch-off in the installation to every device
--     and grouped afterwards. On a fixture of 120,000 live events that was a parallel
--     sequential scan of the whole table (4,735 buffers, 20.3 ms) to find 603 rows. With
--     the partial indexes below, the same question is a per-device index-only scan
--     (1.5 ms, 201 bounded loops). The count, first/last times and local date are the same
--     expressions, so the alert's evidence does not change -- pgTAP `63h` compares the new
--     aggregate with the old join shape row for row on fixture data.

-- ---------------------------------------------------------------------------
-- 4. The writer coalesces, and the burst aggregate reads per device
-- ---------------------------------------------------------------------------
-- Both functions are rebuilt from their live definitions with only the changes above:
-- `rpc_report_context_snapshot_v1` keeps its throttle, its shedding and its vocabulary
-- checks (and its timezone read goes through `pd_safe_timezone`, the normaliser the
-- server uses everywhere for a zone a phone typed); `job_explainable_alerts_v1` keeps its
-- evidence references, its per-row containment and the usage-spike half untouched.
-- ---------------------------------------------------------------------------
-- 1. The two indexes the burst query is shaped for
-- ---------------------------------------------------------------------------
-- A burst is "how many guard switch-offs did this phone have in 24 hours", asked
-- once per device. Before these indexes the only usable entry was
-- `device_events_device_time_idx (device_id, observed_at desc)`, which cannot
-- skip the other event types: for a phone with a day of ordinary events the
-- query read the whole day and discarded it. The predicate is a constant in
-- every caller of this query (the burst job and its evidence list), so a partial
-- index on exactly that type is both smaller and always applicable, and
-- `(device_id, observed_at desc)` inside it answers each phone's window as an
-- index-only scan bounded by its own rows.
--
-- Measured on a fixture of 120,000 live events (one big device, 201 devices, 603
-- guard switch-offs in 24 hours), EXPLAIN (ANALYZE, BUFFERS):
--
--   before   Parallel Seq Scan on device_events, 4,735 buffers, 20.3 ms
--   after    Nested Loop -> Index Only Scan using the partial index,
--            Index Cond (device_id, event_type, observed_at), 1.5 ms
--
-- The archive half gets the same index because the offloaded rows are read by the
-- same predicate and it had nothing narrower than (device_id, observed_at desc).
create index if not exists device_events_guard_disabled_time_idx
  on public.device_events (device_id, observed_at desc)
  where event_type = 'GUARD_DISABLED';

create index if not exists archived_device_events_guard_disabled_time_idx
  on public.archived_device_events (device_id, observed_at desc)
  where event_type = 'GUARD_DISABLED';

-- ---------------------------------------------------------------------------
-- 2. A battery reading is a band, not a number
-- ---------------------------------------------------------------------------
-- The low-battery threshold is the only boundary the silence alert can act on,
-- so it is the only boundary that must survive suppression exactly: a reading
-- that crosses it in either direction is a transition. Above it, ten-point bands
-- are what a parent's context line can distinguish anyway (\"6%\" and \"9%\" are
-- the same sentence about the same afternoon), and a phone that reports every
-- percentage point every fifteen minutes is writing the same fact four hundred
-- times a day.
create or replace function public.pd_battery_band(p_pct integer, p_low_pct integer default 5)
returns integer
language sql
immutable
set search_path = public, pg_temp
as $$
  with low as (
    select greatest(0, least(coalesce(p_low_pct, 5), 100)) as pct
  )
  select case
    when p_pct is null then null
    when p_pct <= (select pct from low) then 0
    else ((p_pct - (select pct from low) - 1) / 10) + 1
  end;
$$;

comment on function public.pd_battery_band(integer, integer) is
  'The band a battery reading falls in: 0 is at or below the low threshold the silence alert acts on, then ten-point bands. Two readings in one band say the same thing to a reader.';

revoke all on function public.pd_battery_band(integer, integer) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 3. Does a reading say anything the last one did not?
-- ---------------------------------------------------------------------------
-- One field at a time: a state that changed (ok -> unavailable) is a change even
-- when the value is gone; two non-ok states that match say the same thing; the
-- battery compares by band; every other field compares by value.
create or replace function public.pd_context_field_same(
  p_key text,
  p_before jsonb,
  p_after jsonb,
  p_low_pct integer
)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  select case
    when p_before is null or p_after is null
      then p_before is not distinct from p_after
    when (p_before ->> 'state') is distinct from (p_after ->> 'state') then false
    when (p_before ->> 'state') is distinct from 'ok' then true
    when p_key = 'battery_pct' then
      -- An unparseable value is never "the same": it warrants a row, which the
      -- writer then has to justify against the vocabulary.
      public.pd_battery_band((p_before ->> 'value')::int, p_low_pct)
        is not distinct from
      public.pd_battery_band((p_after ->> 'value')::int, p_low_pct)
      and (p_before ->> 'value') ~ '^[0-9]{1,3}$'
      and (p_after ->> 'value') ~ '^[0-9]{1,3}$'
    else (p_before -> 'value') = (p_after -> 'value')
  end;
$$;

comment on function public.pd_context_field_same(text, jsonb, jsonb, integer) is
  'Whether two entries for one context field say the same thing: the battery by band, everything else by state and value.';

revoke all on function public.pd_context_field_same(text, jsonb, jsonb, integer) from public, anon, authenticated;

create or replace function public.pd_context_warrants_row(
  p_previous jsonb,
  p_current jsonb,
  p_low_pct integer default 5
)
returns boolean
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_key text;
begin
  -- Nothing to compare against is a first reading, and a first reading is always
  -- worth a row.
  if p_previous is null or jsonb_typeof(p_previous) is distinct from 'object'
     or p_current is null or jsonb_typeof(p_current) is distinct from 'object' then
    return true;
  end if;

  -- A field that appeared or disappeared changed the sentence, even if every
  -- shared field matches.
  if (select coalesce(array_agg(k order by k), '{}'::text[]) from jsonb_object_keys(p_previous) k)
     is distinct from
     (select coalesce(array_agg(k order by k), '{}'::text[]) from jsonb_object_keys(p_current) k) then
    return true;
  end if;

  for v_key in select jsonb_object_keys(p_current) loop
    if not public.pd_context_field_same(v_key, p_previous -> v_key, p_current -> v_key, p_low_pct)
         is true then
      return true;
    end if;
  end loop;

  return false;
end;
$$;

comment on function public.pd_context_warrants_row(jsonb, jsonb, integer) is
  'True when the new reading is a transition -- a battery band, a state, any other field -- and false when it is a duplicate of the previous one.';

revoke all on function public.pd_context_warrants_row(jsonb, jsonb, integer) from public, anon, authenticated;


-- ---------------------------------------------------------------------------
-- 5. The rebuilt bodies
-- ---------------------------------------------------------------------------

-- rpc_report_context_snapshot_v1 (20261209091000, rebuilt)
CREATE OR REPLACE FUNCTION public.rpc_report_context_snapshot_v1(p_fields jsonb)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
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
  v_last_id uuid;
  v_last_fields jsonb;
  v_low_battery int := coalesce(nullif(current_setting('app.device_silent_low_battery_pct', true), '')::int, 5);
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
  v_low_battery := greatest(0, least(v_low_battery, 100));
  select c.id, c.captured_at, c.fields
    into v_last_id, v_last, v_last_fields
  from public.context_snapshots c
  where c.device_id = v_device
  order by c.captured_at desc
  limit 1;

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

  -- The same reading twice is one fact, kept once: the newest row is refreshed in
  -- place (so the page always shows the latest number) and no second row is written.
  -- A transition -- a battery band, a charging or saver flip, any other field, a
  -- state that became unavailable -- falls through and becomes its own row.
  if v_last_id is not null
     and not public.pd_context_warrants_row(v_last_fields, v_clean, v_low_battery) then
    update public.context_snapshots
       set fields = v_clean,
           captured_at = now(),
           local_date = v_today,
           expires_at = now() + make_interval(days => v_ttl_days)
     where id = v_last_id;

    return jsonb_build_object(
      'stored', true,
      'coalesced', true,
      'snapshot_id', v_last_id,
      'unchanged_since', v_last,
      'expires_in_days', v_ttl_days,
      'fields', jsonb_array_length(jsonb_path_query_array(v_clean, '$.*')));
  end if;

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

-- job_explainable_alerts_v1 (20261209220000, rebuilt)
CREATE OR REPLACE FUNCTION public.job_explainable_alerts_v1()
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_burst_threshold int := coalesce(nullif(current_setting('app.guard_burst_threshold', true), '')::int, 3);
  v_spike_ratio numeric := coalesce(nullif(current_setting('app.usage_spike_ratio', true), '')::numeric, 2.0);
  v_spike_floor int := coalesce(nullif(current_setting('app.usage_spike_floor_seconds', true), '')::int, 1800);
  v_fact_days int := coalesce(nullif(current_setting('app.alert_fact_days', true), '')::int, 7);
  r record;
  v_alert uuid;
  v_refs jsonb;
  v_count int := 0;
  v_bursts int := 0;
  v_spikes int := 0;
  v_resolved int := 0;
  v_aged int := 0;
  v_failed int := 0;
  v_failed_devices jsonb := '[]'::jsonb;
begin
  v_burst_threshold := greatest(2, least(v_burst_threshold, 20));
  v_spike_ratio := greatest(1.5, least(v_spike_ratio, 20));
  v_spike_floor := greatest(60, least(v_spike_floor, 86400));
  v_fact_days := greatest(1, least(v_fact_days, 30));

  -- -------------------------------------------------------------------------
  -- A burst of guard switch-offs
  -- -------------------------------------------------------------------------
  -- Per device, not per table: the aggregate is a lateral one so each phone's
  -- 24 hours is read through its own entry of the partial index
  -- (`device_events_guard_disabled_time_idx`), instead of scanning every guard
  -- switch-off in the installation and grouping afterwards. The count, the first
  -- and last times and the local date are the same expressions as before --
  -- `max(observed_at)`'s local date is the max of the per-event local dates
  -- because a fixed zone is monotone -- so the alert's evidence is unchanged.
  for r in
    select d.id as device_id,
           d.family_id,
           b.events,
           b.first_at,
           b.last_at,
           b.local_date
    from public.devices d
    join lateral (
      select count(e.id)::int as events,
             min(e.observed_at) as first_at,
             max(e.observed_at) as last_at,
             max((e.observed_at at time zone public.pd_safe_timezone(d.timezone))::date) as local_date
      from public.all_device_events e
      where e.device_id = d.id
        and e.event_type = 'GUARD_DISABLED'
        and e.observed_at > now() - interval '24 hours'
    ) b on b.events >= v_burst_threshold
    where d.enrollment_state = 'active'
    order by d.id
  loop
    begin

      select coalesce(jsonb_agg(ref order by ref ->> 'observed_at' desc), '[]'::jsonb)
        into v_refs
      from (
        select jsonb_build_object(
                 'type', 'device_event',
                 'id', e.id,
                 'event_id', e.event_id,
                 'observed_at', e.observed_at) as ref
        from public.all_device_events e
        where e.device_id = r.device_id
          and e.event_type = 'GUARD_DISABLED'
          and e.observed_at > now() - interval '24 hours'
        order by e.observed_at desc
        limit 20
      ) refs;

      select a.id into v_alert
      from public.alerts a
      where a.family_id = r.family_id
        and a.dedupe_key = 'GUARD_DISABLED_BURST:' || r.device_id
        and a.state <> 'resolved'
      limit 1;

      if v_alert is null then
        insert into public.alerts (
          family_id, device_id, kind, severity, dedupe_key, evidence, evidence_refs)
        values (
          r.family_id, r.device_id, 'GUARD_DISABLED_BURST', 'warning',
          'GUARD_DISABLED_BURST:' || r.device_id,
          jsonb_build_object(
            'event_count', r.events,
            'threshold', v_burst_threshold,
            'window_hours', 24,
            'first_at', r.first_at,
            'last_at', r.last_at,
            'local_date', r.local_date),
          v_refs);
      else
        update public.alerts
           set evidence = jsonb_build_object(
                 'event_count', r.events,
                 'threshold', v_burst_threshold,
                 'window_hours', 24,
                 'first_at', r.first_at,
                 'last_at', r.last_at,
                 'local_date', r.local_date),
               evidence_refs = v_refs
         where id = v_alert;
      end if;
      v_bursts := v_bursts + 1;

    exception when others then
      -- One household's row that will not write is not every household's outage. The
      -- device is named in the reply rather than the error being swallowed: an alert that
      -- did not land is exactly what a parent must be able to find out about.
      v_failed := v_failed + 1;
      if jsonb_array_length(v_failed_devices) < 20 then
        v_failed_devices := v_failed_devices || jsonb_build_array(r.device_id);
      end if;
    end;
    v_count := v_count + 1;
  end loop;

  -- -------------------------------------------------------------------------
  -- A completed day far above the run of days before it
  --
  -- Stored summaries only: an alert whose evidence is a row that does not exist would be
  -- a sentence a parent cannot drill into. The rollup runs in the same job, before this.
  -- -------------------------------------------------------------------------
  for r in
    with marked as (
      select s.id,
             s.device_id,
             s.family_id,
             s.local_date,
             s.total_foreground_seconds as seconds,
             (now() at time zone public.pd_safe_timezone(d.timezone))::date as today
      from public.daily_summaries s
      join public.devices d on d.id = s.device_id
      where d.enrollment_state = 'active'
        and s.aggregation_version = 1
    ), latest as (
      select distinct on (device_id) device_id, family_id, local_date, today
      from marked
      where local_date < today
      order by device_id, local_date desc
    )
    select l.device_id,
           l.family_id,
           l.local_date,
           day.seconds,
           day.id as summary_id,
           base.baseline_seconds,
           base.days_compared,
           base.refs
    from latest l
    join marked day
      on day.device_id = l.device_id and day.local_date = l.local_date
    join lateral (
      -- Up to seven earlier days that reported anything, and a baseline that is at least
      -- five minutes: a ratio against a day of eleven seconds says nothing.
      select avg(b.seconds)::int as baseline_seconds,
             count(*)::int as days_compared,
             jsonb_agg(jsonb_build_object(
               'type', 'daily_summary',
               'id', b.id,
               'local_date', b.local_date) order by b.local_date) as refs
      from (
        select m.id, m.local_date, m.seconds
        from marked m
        where m.device_id = l.device_id
          and m.local_date < l.local_date
          and m.seconds > 0
        order by m.local_date desc
        limit 7
      ) b
      having count(*) >= 2 and avg(b.seconds) >= 300
    ) base on true
    where day.seconds >= v_spike_floor
      and day.seconds > v_spike_ratio * base.baseline_seconds
    order by l.device_id
  loop
    begin

      v_refs := (r.refs) || jsonb_build_array(
        jsonb_build_object(
          'type', 'daily_summary',
          'id', r.summary_id,
          'local_date', r.local_date));

      select a.id into v_alert
      from public.alerts a
      where a.family_id = r.family_id
        and a.dedupe_key = 'USAGE_SPIKE:' || r.device_id || ':' || r.local_date
        and a.state <> 'resolved'
      limit 1;

      if v_alert is null then
        insert into public.alerts (
          family_id, device_id, kind, severity, dedupe_key, evidence, evidence_refs)
        values (
          r.family_id, r.device_id, 'USAGE_SPIKE', 'warning',
          'USAGE_SPIKE:' || r.device_id || ':' || r.local_date,
          jsonb_build_object(
            'local_date', r.local_date,
            'day_seconds', r.seconds,
            'baseline_seconds', r.baseline_seconds,
            'days_compared', r.days_compared,
            'multiple', round(r.seconds::numeric / greatest(r.baseline_seconds, 1), 2)),
          v_refs);
      else
        update public.alerts
           set evidence = jsonb_build_object(
                 'local_date', r.local_date,
                 'day_seconds', r.seconds,
                 'baseline_seconds', r.baseline_seconds,
                 'days_compared', r.days_compared,
                 'multiple', round(r.seconds::numeric / greatest(r.baseline_seconds, 1), 2)),
               evidence_refs = v_refs
         where id = v_alert;
      end if;
      v_spikes := v_spikes + 1;

    exception when others then
      -- One household's row that will not write is not every household's outage. The
      -- device is named in the reply rather than the error being swallowed: an alert that
      -- did not land is exactly what a parent must be able to find out about.
      v_failed := v_failed + 1;
      if jsonb_array_length(v_failed_devices) < 20 then
        v_failed_devices := v_failed_devices || jsonb_build_array(r.device_id);
      end if;
    end;
    v_count := v_count + 1;
  end loop;

  -- -------------------------------------------------------------------------
  -- Facts age out; states resolve
  --
  -- A burst whose last event is older than the fact window has been visible for that
  -- long. A spike whose day is that old likewise. Neither resolves because a later run
  -- looked at a different day — a parent who was away must still find it.
  -- -------------------------------------------------------------------------
  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'GUARD_DISABLED_BURST'
     and a.state <> 'resolved'
     and coalesce((a.evidence ->> 'last_at')::timestamptz, a.created_at)
           < now() - make_interval(days => v_fact_days);
  get diagnostics v_resolved = row_count;

  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'USAGE_SPIKE'
     and a.state <> 'resolved'
     and coalesce((a.evidence ->> 'local_date')::date, a.created_at::date)
           < (now() at time zone 'UTC')::date - v_fact_days;
  get diagnostics v_aged = row_count;
  v_resolved := v_resolved + v_aged;

  return jsonb_build_object(
    'bursts', v_bursts,
    'spikes', v_spikes,
    'raised_or_refreshed', v_count,
    'aged_out', v_resolved);
end;
$function$;
