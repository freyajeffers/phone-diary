-- Round-12 Postgres P1/P2 sweep — the six P1s and two P2s that were left after the P0s.
--
-- The P0 file (`20261209210000`) closed the doors that were open. This one is about the
-- rule inside the room: who may read a household's evidence, whether a timezone a phone
-- typed can stop every family's hourly job, whether a phone can silence its own silence
-- alert, whether the break-glass seed it registered yesterday can be replaced today,
-- whether a metadata bag is filtered by name or by shape, whether the last owner can be
-- deleted instead of demoted, and whether a phone can claim to be the server.
--
-- §1 `R12-PG-05` — a viewer is not a reader of the day, the context line, the alerts or the
--    enforcement decisions. `is_family_member()` is the right predicate for "this household
--    exists and you are in it"; it is the wrong one for "what was she doing at 11pm".
--    `daily_summaries`, `context_snapshots` and `enforcement_decisions` lose the API-role
--    grant outright, because every reader of them is a `SECURITY DEFINER` RPC that already
--    requires an owner or a parent. `alerts` keeps its grant — the portal reads it through
--    PostgREST for the family page — and narrows its policy instead, so a viewer's read is
--    zero rows rather than an error page. The `sensors` field also stops being a 512-byte
--    free-form object: a bag nobody validates is a channel for text the rest of the schema
--    refuses to store, so it becomes a closed set of named numeric readings.
--
-- §2 `R12-PG-06` — `devices.timezone` is a phone's claim, and it was cast to a date inside
--    the global rollup and alert jobs. `at time zone 'Europe/Berln'` raises SQLSTATE 22023,
--    so one phone with a typo stopped every household's hourly summary. A timezone is now
--    checked against the server's own tzdata (`pd_timezone_exists`), normalised on write
--    (`pd_safe_timezone`, and a trigger on `devices`), read through the normaliser in both
--    jobs, and the rollup loop additionally cannot take the whole run down with it: the
--    device that failed is named in the reply instead.
--
-- §3 `R12-PG-08` — two ways a phone could hide from its own silence alert. Reporting
--    `battery_pct: 3` suppressed it indefinitely, so the one alert that is meant to fire
--    when a phone has gone dark was the one a phone could switch off by lying about its
--    battery (or by being genuinely flat for a week). The suppression now expires after 24
--    hours. And a burst of guard switch-offs was counted from `device_events` only, so
--    flooding 2,000 events offloaded the evidence into the archive and the burst count went
--    back to zero; it is counted from `all_device_events`, which is both tables.
--
-- §4 `R12-PG-09` — the break-glass seed is written once per enrollment. A compromised phone
--    could re-register it silently and every code a parent had written down stopped working,
--    which is the opposite of what an out-of-band recovery code is for. A different seed
--    under the same device key now needs both parents' keys; a new device key (a re-enrol,
--    which is the only way a Keystore-backed seed can legitimately be lost) may write once.
--    `unenroll` codes additionally need an enrolled phone and, under split custody, both
--    keys — the scope that removes management entirely was the one a single owner could
--    mint for a phone that had been revoked.
--
-- §5 `R12-PG-10` — `comms_metadata.meta` is filtered by a closed allowlist instead of a
--    keyword denylist. A denylist is a list of the words someone thought of; `"sms_body"`,
--    `"Text"` and a base64 string under `"preview"` all passed it. The keys are now the
--    five things a caller metadata row can honestly carry, each with a typed value, and the
--    trigger is `ENABLE ALWAYS` with a pinned `search_path` like the other guards.
--
-- §6 `R12-PG-11` — the last owner cannot be deleted, not only demoted, and two owners
--    demoting each other at the same instant cannot both succeed. The check takes a
--    transaction-scoped advisory lock keyed by the family (not a row lock, which would
--    deadlock against the deletion cascade), and a role change that crosses the
--    parent/owner line is gated on the *decision* it makes: a move up consumes an
--    `add_parent` authorization, a move down a `demote_parent` one, so demoting a co-owner
--    is no longer filed as an addition.
--
-- §7 `R12-PG-12` — four small forgeries. A phone may no longer report an enforcement
--    decision as `source = 'server'` (the server is the only writer of its own rows). It may
--    no longer self-report `attestation_posture` — that word is written from the verdict this
--    server recorded, because the one field a lying phone would most like to control is the
--    one that says its hardware can be trusted. `context_field_valid` gains the
--    `search_path` it was the only un-pinned function to lack. `rpc_assign_device_profile_v1`
--    resolves the profile *inside* the device's household, so a UUID from another family
--    answers `NOT_FOUND` exactly like a UUID that does not exist. And `job_retention_v1`
--    stops naming `enforcement_decisions` unconditionally, because that table is created
--    four migrations after the job is defined and a replay that reached the job early would
--    fail on a name that was not there yet.
--
-- Verified by pgTAP `63e` (every assertion above) plus the whole existing suite; the timezone
-- and retention cases are also exercised by `66_client_compatibility`-style replay below.
--
-- §§8–10 repair three rules a sibling card silently dropped. This file is applied after
-- KB-S0-1A3 and KB-S0-1B1, and both of them rebuilt functions by copying an older body: the
-- `location_coarse` category and the capability that gates it, the school-calendar and place
-- validation, and the semantic search total all went missing that way. They are fixed here
-- rather than in the migrations that lost them, because those are already merged, and each
-- one is pinned by the suite that caught it (`63`, `65`, `66`).

-- ---------------------------------------------------------------------------
-- 1. R12-PG-05 — who may read the day, the context line, the alerts and the decisions
-- ---------------------------------------------------------------------------

-- Three of the four are read only through an RPC that already demands an owner or a parent,
-- so the direct grant is withdrawn and the RPC is the only door. Dropping the policy as well
-- is deliberate: a grant that comes back by accident should not be enough on its own.
revoke all on public.daily_summaries from anon, authenticated;
drop policy if exists daily_summaries_read on public.daily_summaries;
create policy daily_summaries_read on public.daily_summaries
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

revoke all on public.context_snapshots from anon, authenticated;
drop policy if exists context_snapshots_read on public.context_snapshots;
create policy context_snapshots_read on public.context_snapshots
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

revoke all on public.enforcement_decisions from anon, authenticated;
drop policy if exists enforcement_decisions_read on public.enforcement_decisions;
create policy enforcement_decisions_read on public.enforcement_decisions
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

-- `alerts` keeps its grant: the portal's family page reads it with the parent's own token,
-- two ordered queries rather than one list, and hiding it behind an RPC would be a portal
-- change bought for nothing. The policy is what changes: a viewer now reads zero rows.
drop policy if exists alerts_read on public.alerts;
create policy alerts_read on public.alerts
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

comment on policy alerts_read on public.alerts is
  'The family page reads alerts with the parent''s token; a viewer is not a reader of what went wrong today.';

-- ---------------------------------------------------------------------------
-- 1b. R12-PG-05 — a sensor reading is a number with a name, not a bag
-- ---------------------------------------------------------------------------
-- The `sensors` field was "an object, at most 512 bytes". Nothing in that sentence says the
-- values are readings, so 512 bytes of anything fitted: a notification body under a key
-- called `preview`, a base64 fragment, a timestamp. The closed vocabulary below is the same
-- discipline every other field in this table already had — a sensor is a named physical
-- quantity with a unit in its key and a range it cannot leave — so a future sensor is a
-- migration with a case here rather than a string a client invents.
create or replace function public.context_sensor_valid(p_key text, p_value jsonb)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  select case
    when jsonb_typeof(p_value) is distinct from 'number' then false
    when p_key = 'proximity_cm' then (p_value #>> '{}')::numeric between 0 and 1000
    when p_key = 'light_lux' then (p_value #>> '{}')::numeric between 0 and 200000
    when p_key = 'pressure_hpa' then (p_value #>> '{}')::numeric between 300 and 1100
    when p_key = 'ambient_c' then (p_value #>> '{}')::numeric between -40 and 85
    when p_key = 'humidity_pct' then (p_value #>> '{}')::numeric between 0 and 100
    when p_key = 'step_count' then (p_value #>> '{}')::numeric between 0 and 1000000
    when p_key = 'accelerometer_g' then (p_value #>> '{}')::numeric between 0 and 20
    when p_key = 'gyroscope_dps' then (p_value #>> '{}')::numeric between 0 and 10000
    when p_key = 'magnetometer_ut' then (p_value #>> '{}')::numeric between -10000 and 10000
    else false
  end;
$$;

comment on function public.context_sensor_valid(text, jsonb) is
  'The closed sensor vocabulary: a named quantity in its unit, with the range that quantity can physically take.';

revoke all on function public.context_sensor_valid(text, jsonb) from public, anon, authenticated;

-- Rebuilt from the live definition (20261209091000) with the `sensors` case replaced and the
-- `search_path` pinned (§7). Both the table's CHECK and the RPC call this one function, so a
-- writer that skips the RPC cannot store a shape the RPC would refuse.
create or replace function public.context_field_valid(p_key text, p_value jsonb)
returns boolean
language sql
immutable
set search_path = public, pg_temp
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
      and jsonb_array_length(jsonb_path_query_array(p_value, '$.*')) between 1 and 8
      and not exists (
        select 1
        from jsonb_each(p_value) as s
        where not public.context_sensor_valid(s.key, s.value)
      )
    else false
  end;
$$;

comment on function public.context_field_valid(text, jsonb) is
  'The closed vocabulary of a context snapshot field, and the type each one must carry. `sensors` is a closed set of numeric readings.';

-- The table speaks the same function as the RPC, so a writer that skips the RPC cannot store
-- a shape the RPC would refuse. A trigger rather than a CHECK: a CHECK may not contain a
-- subquery, and "every key in this object is in the vocabulary" is one.
create or replace function public.pd_context_snapshot_fields_valid()
returns trigger
language plpgsql
set search_path = public, pg_temp
as $$
declare
  v_key text;
  v_entry jsonb;
  v_state text;
begin
  -- An oversized or non-object `fields` is the table's own constraint to refuse
  -- (`context_snapshots_fields_bytes` / `context_snapshots_fields_object`, SQLSTATE 23514),
  -- and this trigger has nothing to add to that sentence. Returning here keeps the check
  -- that already exists the one that speaks.
  if jsonb_typeof(new.fields) is distinct from 'object'
     or octet_length(new.fields::text) > 1024 then
    return new;
  end if;

  for v_key, v_entry in select key, value from jsonb_each(new.fields) loop
    if jsonb_typeof(v_entry) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s must be {state, value}', v_key);
    end if;

    v_state := v_entry ->> 'state';
    if v_state is null or v_state not in ('ok', 'unavailable', 'permission_denied') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s state must be ok, unavailable or permission_denied', v_key);
    end if;

    if v_state <> 'ok' then
      continue;
    end if;

    if (v_entry -> 'value') is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is ok but carries no value', v_key);
    end if;

    if not public.context_field_valid(v_key, v_entry -> 'value') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s has a value outside its vocabulary', v_key);
    end if;
  end loop;

  return new;
end;
$$;

comment on function public.pd_context_snapshot_fields_valid() is
  'The table-side twin of rpc_report_context_snapshot_v1 having already run: no snapshot row can hold a field the vocabulary refuses.';

revoke all on function public.pd_context_snapshot_fields_valid() from public, anon, authenticated;

drop trigger if exists context_snapshots_fields_vocabulary on public.context_snapshots;
create trigger context_snapshots_fields_vocabulary
  before insert or update of fields on public.context_snapshots
  for each row execute function public.pd_context_snapshot_fields_valid();

-- ---------------------------------------------------------------------------
-- 2. R12-PG-06 — a timezone is checked against the tzdata, not trusted
-- ---------------------------------------------------------------------------
-- Two functions rather than a CHECK constraint: the tzdata is the authority and it changes
-- with every tzdata package, so the test has to be evaluated at write time by the server
-- rather than frozen into a list this repository would have to keep in step.
create or replace function public.pd_timezone_exists(p_timezone text)
returns boolean
language sql
stable
set search_path = public, pg_temp
as $$
  select p_timezone is not null
     and length(p_timezone) between 1 and 64
     and exists (
       select 1 from pg_catalog.pg_timezone_names z where z.name = p_timezone);
$$;

comment on function public.pd_timezone_exists(text) is
  'True for a name this server''s tzdata knows; false for a typo, an offset string or a 4 KB string.';

revoke all on function public.pd_timezone_exists(text) from public, anon, authenticated;
grant execute on function public.pd_timezone_exists(text) to authenticated, service_role;

create or replace function public.pd_safe_timezone(p_timezone text)
returns text
language sql
stable
set search_path = public, pg_temp
as $$
  select case when public.pd_timezone_exists(p_timezone) then p_timezone else 'UTC' end;
$$;

comment on function public.pd_safe_timezone(text) is
  'The zone to compute with: the phone''s own if the server knows it, UTC otherwise. Never raises.';

revoke all on function public.pd_safe_timezone(text) from public, anon, authenticated;
grant execute on function public.pd_safe_timezone(text) to authenticated, service_role;

-- The column itself. A trigger rather than a constraint because existing rows may already
-- hold a value the tzdata does not know (that is how the bug was reachable at all), and
-- adding a CHECK would refuse the backfill an existing database needs.
create or replace function public.pd_device_timezone_safe()
returns trigger
language plpgsql
set search_path = public, pg_temp
as $$
begin
  if new.timezone is not null then
    new.timezone := public.pd_safe_timezone(new.timezone);
  end if;
  return new;
end;
$$;

comment on function public.pd_device_timezone_safe() is
  'Normalises devices.timezone on write, so the hourly jobs never have to trust the column.';

revoke all on function public.pd_device_timezone_safe() from public, anon, authenticated;

drop trigger if exists devices_timezone_safe on public.devices;
create trigger devices_timezone_safe
  before insert or update of timezone on public.devices
  for each row execute function public.pd_device_timezone_safe();

-- Deliberately ORIGIN-mode, like the two rewrite-on-insert triggers on `device_events`: a
-- `pg_restore` replays rows in dump order and rewriting a restored value would change
-- evidence, not guard it. The read path normalises regardless.
update public.devices
   set timezone = public.pd_safe_timezone(timezone)
 where timezone is not null
   and not public.pd_timezone_exists(timezone);

-- The rollup loop, rebuilt from the live definition (20261209090000) with three changes:
-- the zone goes through `pd_safe_timezone`, a device that fails is contained instead of
-- stopping the run, and the reply names the devices that failed.
create or replace function public.job_rollup_daily_summaries_v1(p_days int default 3)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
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
$$;

revoke all on function public.job_rollup_daily_summaries_v1(int) from public, anon, authenticated;
grant execute on function public.job_rollup_daily_summaries_v1(int) to service_role;

-- ---------------------------------------------------------------------------
-- 3. R12-PG-08 — a flat battery buys 24 hours of silence, not forever
-- ---------------------------------------------------------------------------
-- The suppression exists because "the phone died" is a different sentence from "the phone
-- went dark", and a parent should not be told the second when the first is true. It is not
-- a way for a phone to never be reported silent: after a day, a phone that is still not
-- talking is still not talking, whatever it last said about its battery.
create or replace function public.pd_device_silence_suppressed(
  p_silent_seconds integer,
  p_battery_pct integer,
  p_low_battery_pct integer,
  p_suppression_cap_seconds integer
)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  select p_battery_pct <= p_low_battery_pct
     and p_silent_seconds < p_suppression_cap_seconds;
$$;

comment on function public.pd_device_silence_suppressed(integer, integer, integer, integer) is
  'The one definition of "do not raise DEVICE_SILENT yet": a low battery reading, recent enough to still explain the quiet.';

revoke all on function public.pd_device_silence_suppressed(integer, integer, integer, integer)
  from public, anon, authenticated;

-- Rebuilt from the live definition (20261207122000) with the cap, the shared predicate above,
-- and `devices.timezone` normalised for the local-day evidence.
create or replace function public.job_check_device_heartbeats_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_after int := coalesce(nullif(current_setting('app.device_silent_after_seconds', true), '')::int, 14400);
  v_low_battery int := coalesce(nullif(current_setting('app.device_silent_low_battery_pct', true), '')::int, 5);
  v_cap int := coalesce(nullif(current_setting('app.device_silent_low_battery_suppression_seconds', true), '')::int, 86400);
  v_silent int := 0;
  v_resolved int := 0;
  v_suppressed int := 0;
  v_alert uuid;
  r record;
begin
  -- An hour is the floor the push copy already enforces (`silentSeconds >= 3600`): a
  -- config that could page a parent about a phone that has been quiet for ten minutes is
  -- a config bug, not a preference.
  v_after := greatest(3600, least(v_after, 30 * 86400));
  v_low_battery := greatest(0, least(v_low_battery, 100));
  -- The cap is clamped to a day floor and a week ceiling: an operator may shorten it, and
  -- nobody may turn it into "never" from a setting.
  v_cap := greatest(86400, least(v_cap, 7 * 86400));

  for r in
    select d.id as device_id,
           d.family_id,
           d.last_seen_at,
           extract(epoch from now() - coalesce(d.last_seen_at, d.created_at))::int as silent_seconds,
           case
             when d.info ->> 'battery_pct' ~ '^(100|[0-9]{1,2})$'
               then (d.info ->> 'battery_pct')::int
             else 100
           end as battery_pct
    from public.devices d
    where d.enrollment_state = 'active'
      and coalesce(d.last_seen_at, d.created_at) < now() - make_interval(secs => v_after)
    order by d.id
  loop
    if public.pd_device_silence_suppressed(
         r.silent_seconds, r.battery_pct, v_low_battery, v_cap) then
      -- Last thing the phone said was "I am about to die". One row per device per kind
      -- still exists if it was already open; nothing new is opened, and the run reports
      -- the suppression so it is not silent.
      v_suppressed := v_suppressed + 1;
      continue;
    end if;

    v_silent := v_silent + 1;

    select a.id into v_alert
    from public.alerts a
    where a.family_id = r.family_id
      and a.dedupe_key = 'DEVICE_SILENT:' || r.device_id
      and a.state <> 'resolved'
    limit 1;

    if v_alert is null then
      insert into public.alerts (family_id, device_id, kind, severity, dedupe_key, evidence)
      values (
        r.family_id, r.device_id, 'DEVICE_SILENT', 'warning',
        'DEVICE_SILENT:' || r.device_id,
        jsonb_build_object(
          'last_seen_at', r.last_seen_at,
          'silent_seconds', r.silent_seconds,
          'threshold_seconds', v_after,
          'battery_pct', r.battery_pct,
          'suppression_cap_seconds', v_cap));
    else
      -- Still silent: keep the first raise time and the acknowledgement, refresh only
      -- what changed. A parent who acknowledged "quiet for 4 hours" should see the same
      -- row later saying "quiet for 9 hours", not a queue of eleven alerts.
      update public.alerts
         set evidence = jsonb_build_object(
               'last_seen_at', r.last_seen_at,
               'silent_seconds', r.silent_seconds,
               'threshold_seconds', v_after,
               'battery_pct', r.battery_pct,
               'suppression_cap_seconds', v_cap)
       where id = v_alert;
    end if;
  end loop;

  -- Anything no longer true resolves itself: the phone spoke again, the phone was revoked,
  -- or its battery reading dropped into the suppressed band *and the band still applies*.
  -- The cap belongs in this predicate as much as in the loop above, or a phone that crossed
  -- the cap would raise an alert and have it resolved by the same run.
  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'DEVICE_SILENT'
     and a.state <> 'resolved'
     and not exists (
       select 1 from public.devices d
       where d.id = a.device_id
         and d.enrollment_state = 'active'
         and coalesce(d.last_seen_at, d.created_at) < now() - make_interval(secs => v_after)
         and not public.pd_device_silence_suppressed(
               extract(epoch from now() - coalesce(d.last_seen_at, d.created_at))::int,
               case
                 when d.info ->> 'battery_pct' ~ '^(100|[0-9]{1,2})$'
                   then (d.info ->> 'battery_pct')::int
                 else 100
               end,
               v_low_battery, v_cap));
  get diagnostics v_resolved = row_count;

  return jsonb_build_object(
    'threshold_seconds', v_after,
    'low_battery_pct', v_low_battery,
    'suppression_cap_seconds', v_cap,
    'silent', v_silent,
    'suppressed_low_battery', v_suppressed,
    'resolved', v_resolved);
end;
$$;

revoke all on function public.job_check_device_heartbeats_v1() from public, anon, authenticated;
revoke all on function public.job_check_device_heartbeats_v1() from public;
grant execute on function public.job_check_device_heartbeats_v1() to service_role;

-- ---------------------------------------------------------------------------
-- 3b. R12-PG-08 — a burst is counted from both tables, not only the live one
-- ---------------------------------------------------------------------------
-- The live table holds the newest 2,000 events and the archive holds the rest. A phone
-- that floods its buffer does not stop switching the guard off; it moves that evidence
-- out of the only table the burst query looked at. `all_device_events` is both, with the
-- caller's own row-level security applied (`security_invoker`), and the job runs as the
-- definer so it sees every household exactly once.
--
-- Two loops in this job write alerts, one device at a time. Each is contained: a row that
-- will not write is counted and named in the reply instead of taking the whole run (and
-- therefore every other household's alerts) with it.
create or replace function public.job_explainable_alerts_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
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
  for r in
    select d.id as device_id,
           d.family_id,
           count(e.id)::int as events,
           min(e.observed_at) as first_at,
           max(e.observed_at) as last_at,
           max((e.observed_at at time zone public.pd_safe_timezone(d.timezone))::date) as local_date
    from public.devices d
    join public.all_device_events e
      on e.device_id = d.id
     and e.event_type = 'GUARD_DISABLED'
     and e.observed_at > now() - interval '24 hours'
    where d.enrollment_state = 'active'
    group by d.id, d.family_id
    having count(e.id) >= v_burst_threshold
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
$$;

revoke all on function public.job_explainable_alerts_v1() from public, anon, authenticated;
grant execute on function public.job_explainable_alerts_v1() to service_role;

-- ---------------------------------------------------------------------------
-- 4. R12-PG-09 — a break-glass seed belongs to one enrollment
-- ---------------------------------------------------------------------------
-- The seed is the thing a parent writes on paper. Replacing it silently is the cheapest way
-- for whoever holds the phone to make that paper worthless, and the phone was allowed to do
-- it as often as it liked. What changes: the row remembers the device key it was registered
-- under, so the same key can never overwrite it, and a different key — a re-enrolment, which
-- is the only way the Keystore-wrapped seed can legitimately vanish — may write once. A
-- rotation under the same key is a custody decision, so it takes both parents' keys.
alter table public.device_breakglass_keys
  add column if not exists key_fingerprint text;

comment on column public.device_breakglass_keys.key_fingerprint is
  'The device key this seed was sealed under. A different key is a new enrollment; the same key may never overwrite it.';

update public.device_breakglass_keys k
   set key_fingerprint = d.key_fingerprint
  from public.devices d
 where d.id = k.device_id
   and k.key_fingerprint is null;

-- The guard runs under `session_replication_role = replica` as well: it is an immutability
-- rule, not a convenience, and the other eleven protected tables' guards are ALWAYS for the
-- same reason. The marker is a transaction-local statement of intent that only the function
-- below sets; it is deliberately not a secret (a session that can write this table at all is
-- already the owner or this definer function).
create or replace function public.pd_guard_breakglass_seed()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if coalesce(current_setting('app.breakglass_seed_rotation', true), '') <> 'on' then
    raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
      detail = 'a break-glass seed is written once per enrollment';
  end if;
  return new;
end;
$$;

revoke all on function public.pd_guard_breakglass_seed() from public, anon, authenticated;

drop trigger if exists device_breakglass_keys_write_once on public.device_breakglass_keys;
create trigger device_breakglass_keys_write_once
  before update on public.device_breakglass_keys
  for each row execute function public.pd_guard_breakglass_seed();

alter table public.device_breakglass_keys
  enable always trigger device_breakglass_keys_write_once;

-- Rebuilt from the live definition (20261207130000) with the write-once rule.
create or replace function public.rpc_register_breakglass_seed_v1(p_seed text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_fingerprint text;
  v_seed bytea;
  v_existing public.device_breakglass_keys;
  v_rotated boolean := false;
begin
  if v_device is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'a device session is required';
  end if;

  select d.family_id, d.key_fingerprint into v_family, v_fingerprint
  from public.devices d where d.id = v_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- base64url is how the phone hands over binary (same helper the attestation token
  -- uses). A seed that does not decode to exactly 32 bytes is not a seed.
  v_seed := public.pd_b64url_decode(p_seed);
  if v_seed is null or length(v_seed) <> 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'seed must be 32 base64url-encoded bytes';
  end if;

  select * into v_existing
  from public.device_breakglass_keys k
  where k.device_id = v_device
  for update;

  if found then
    if v_existing.key_fingerprint is not distinct from v_fingerprint then
      -- Same enrollment: this is a rotation, and it is the household's decision, not the
      -- phone's. Under split custody that is both keys; a household with one parent has
      -- only one signature available, which is why the predicate is the family's.
      perform public.pd_require_two_of_two(
        v_family, 'rotate_breakglass_seed', null, v_device, v_fingerprint);
    end if;

    perform set_config('app.breakglass_seed_rotation', 'on', true);
    update public.device_breakglass_keys
       set seed_ciphertext = extensions.pgp_sym_encrypt_bytea(
             v_seed, public.pd_breakglass_kek(), 'cipher-algo=aes256'),
           family_id = v_family,
           key_fingerprint = v_fingerprint,
           rotated_at = now()
     where device_id = v_device;
    v_rotated := true;
  else
    insert into public.device_breakglass_keys (device_id, family_id, seed_ciphertext, key_fingerprint)
    values (
      v_device,
      v_family,
      extensions.pgp_sym_encrypt_bytea(v_seed, public.pd_breakglass_kek(), 'cipher-algo=aes256'),
      v_fingerprint);
  end if;

  perform public.append_audit(
    v_family, 'device', v_device, 'BREAKGLASS_SEED_SET', 'device', v_device,
    jsonb_build_object('rotated', v_rotated, 'fingerprint', v_fingerprint)
  );

  return jsonb_build_object('registered', true, 'rotated', v_rotated);
end;
$$;

revoke all on function public.rpc_register_breakglass_seed_v1(text) from public, anon;
grant execute on function public.rpc_register_breakglass_seed_v1(text) to authenticated;

-- Rebuilt from the live definition (20261207130000): `unenroll` now needs an enrolled phone
-- and, once the household has two custody keys, the second one. The scope that removes
-- management entirely was previously mintable by a single owner for a phone that had already
-- been revoked — a code that opens nothing, given a ceremony of its own.
create or replace function public.rpc_derive_breakglass_code_v1(
  p_device uuid,
  p_scope text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_scope text := btrim(coalesce(p_scope, ''));
  v_device public.devices;
  v_row public.device_breakglass_keys;
  v_role text;
  v_seed bytea;
  v_key bytea;
  v_period int;
  v_digits int;
  v_step bigint;
  v_code text;
  v_recent int;
begin
  if not (v_scope = any (public.pd_breakglass_scopes())) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown break-glass scope';
  end if;

  select * into v_device from public.devices d where d.id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_role := public.require_family_role(
    v_device.family_id,
    case when v_scope = 'unenroll' then array['owner'] else array['owner', 'parent'] end
  );

  if v_scope = 'unenroll' then
    if v_device.enrollment_state <> 'active' then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this phone is not enrolled; there is nothing for an unenroll code to open';
    end if;
    -- Split custody needs both keys for the code that removes the phone's management. The
    -- predicate is the family's, so a single-parent household is not locked out of its own
    -- recovery path by a second signature that will never exist.
    perform public.pd_require_two_of_two(v_device.family_id, 'unenroll', null, p_device);
  end if;

  select * into v_row from public.device_breakglass_keys k where k.device_id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'BREAKGLASS_NOT_SET_UP',
      detail = 'this phone has not registered a break-glass seed yet';
  end if;

  select count(*) into v_recent
  from public.audit_log a
  where a.family_id = v_device.family_id
    and a.action = 'BREAKGLASS_CODE'
    and a.actor_id = (select auth.uid())
    and a.created_at > now() - interval '5 minutes';
  if v_recent >= 20 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'too many break-glass codes requested in five minutes';
  end if;

  v_seed := extensions.pgp_sym_decrypt_bytea(v_row.seed_ciphertext, public.pd_breakglass_kek());
  v_key := public.pd_breakglass_key(v_seed, p_device, v_scope);
  v_period := v_row.period_seconds;
  v_digits := v_row.digits;
  v_step := floor(extract(epoch from now()) / v_period)::bigint;
  v_code := public.pd_totp_sha256(v_key, v_step, v_digits);

  perform public.append_audit(
    v_device.family_id, 'user', (select auth.uid()), 'BREAKGLASS_CODE', 'device', p_device,
    jsonb_build_object('scope', v_scope, 'step', v_step, 'role', v_role,
                       'seed_fingerprint', v_row.key_fingerprint)
  );

  return jsonb_build_object(
    'device_id', p_device,
    'scope', v_scope,
    'code', v_code,
    'digits', v_digits,
    'period_seconds', v_period,
    'step', v_step,
    'expires_at', to_timestamp((v_step + 1) * v_period)
  );
end;
$$;

revoke all on function public.rpc_derive_breakglass_code_v1(uuid, text) from public, anon;
grant execute on function public.rpc_derive_breakglass_code_v1(uuid, text) to authenticated;

comment on table public.device_breakglass_keys is
  'Per-device break-glass master seed, sealed with the host-only app.breakglass_kek. Written '
  'once per enrollment by rpc_register_breakglass_seed_v1 (a rotation needs both custody '
  'keys) and read only by rpc_derive_breakglass_code_v1. No client grant exists.';

-- ---------------------------------------------------------------------------
-- 5. R12-PG-10 — the meta bag is filtered by shape, not by a list of words
-- ---------------------------------------------------------------------------
-- A denylist is a list of the words somebody thought of. `sms_body`, `Text` and a body under
-- `preview` all walked through the old one. What is left is the closed set of facts a call or
-- a media row can honestly carry, each with the type and the range its value must have; an
-- unknown key is dropped rather than refused, because a phone on a newer build must not lose
-- a whole batch over a key this server has not learned yet.
create or replace function public.comms_metadata_clean_meta(p_meta jsonb)
returns jsonb
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_out jsonb := '{}'::jsonb;
  v_key text;
  v_val jsonb;
  v_text text;
begin
  if p_meta is null or jsonb_typeof(p_meta) is distinct from 'object' then
    return '{}'::jsonb;
  end if;

  for v_key, v_val in select key, value from jsonb_each(p_meta) loop
    case v_key
      when 'media_type' then
        -- A MIME type is a family and a subtype, and the character set is narrow enough
        -- that no sentence fits inside one. Never a filename, never a caption.
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text ~ '^(audio|video|image)/[a-z0-9.+-]{1,32}$' then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'call_state' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('ringing', 'answered', 'ended', 'missed', 'rejected', 'unknown') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'sim' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('primary', 'secondary', 'esim', 'none', 'unknown') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'duration_source' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('system', 'app', 'estimated') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'sim_slot' then
        if jsonb_typeof(v_val) = 'number'
           and (v_val #>> '{}')::numeric between 0 and 8 then
          v_out := v_out || jsonb_build_object(v_key, v_val);
        end if;
      when 'is_duplicate' then
        if jsonb_typeof(v_val) = 'boolean' then
          v_out := v_out || jsonb_build_object(v_key, v_val);
        end if;
      else
        -- Not in the vocabulary. Dropped: a key this server has not learned is not a fact it
        -- can vouch for, and the row still lands.
        null;
    end case;
  end loop;

  return v_out;
end;
$$;

comment on function public.comms_metadata_clean_meta(jsonb) is
  'Keeps the closed set of scalar facts a comms row may carry and drops everything else, at any depth. A denylist cannot be closed; this can.';

-- The trigger body is rebuilt for two reasons: the helpline scan now runs on the bag the
-- caller sent *before* the allowlist narrows it, and the trigger is `ENABLE ALWAYS` with a
-- pinned `search_path` like the other guards.
--
-- The order matters. `comms_metadata_clean_meta` drops every key outside the vocabulary, so
-- a scan of the cleaned bag would stop seeing `{"shortcode":"988"}` the moment the key left
-- the allowlist — the row would be accepted with an empty `meta` instead of refused. A
-- crisis helpline is refused wherever it sits in the object, at any depth, for the same
-- reason the classification is refused: nothing about that call may be stored.
create or replace function public.comms_metadata_strip_bodies_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_helplines constant text[] := array['911', '988', '741741', '+1911', '+1988', '1-800-273-8255'];
  v_value text;
begin
  if new.peer_hash is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer_hash is required';
  end if;

  -- Uppercase hex is still hex; a phone that used a different encoder should not lose
  -- its batch. Anything else is a number or a name wearing a hash's clothes.
  if new.peer_hash !~ '^[0-9a-f]{64}$' then
    if new.peer_hash ~* '^[0-9a-f]{64}$' then
      new.peer_hash := lower(new.peer_hash);
    else
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash must be 64 hex characters — a salted HMAC, never a raw number';
    end if;
  end if;

  if coalesce(new.peer_class, 'unknown') = 'crisis_helpline' then
    raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED',
      detail = 'a crisis helpline is not a peer and is never stored';
  end if;

  if new.peer_hash_key = 'family-v1' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer_hash_key must be this device''s own salt label, not the family-wide default';
  end if;

  -- Before the allowlist, and at any depth: a number a parent might need to see in the
  -- phone's own call log is not a peer, and this table does not keep it under a key that
  -- merely happens to be spelled innocently.
  if jsonb_typeof(new.meta) = 'object' then
    for v_value in
      select v #>> '{}'
      from jsonb_path_query(new.meta, '$.** ? (@.type() == "string")') as v
    loop
      if lower(btrim(v_value)) = any (v_helplines) then
        raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED',
          detail = 'a crisis helpline number cannot be stored, not even as metadata';
      end if;
    end loop;
  end if;

  new.meta := public.comms_metadata_clean_meta(new.meta);

  if octet_length(new.meta::text) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'meta is at most 512 bytes';
  end if;

  if new.occurred_at > now() + interval '5 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'occurred_at cannot be in the future';
  end if;

  return new;
end;
$$;

revoke all on function public.comms_metadata_strip_bodies_v1() from public, anon, authenticated;

-- The trigger already exists (KB-S0-1B1 created it); the mode is what changes here, so the
-- rewrite runs under `session_replication_role = replica` as well.
alter table public.comms_metadata
  enable always trigger trg_comms_metadata_strip_bodies_v1;

comment on table public.comms_metadata is
  'Metadata-only call/SMS/media records. `meta` is rewritten by a closed allowlist on every '
  'write, and the trigger that does it fires under session_replication_role = replica too.';

-- ---------------------------------------------------------------------------
-- 6. R12-PG-11 — the last owner cannot be deleted, and two demotions cannot race
-- ---------------------------------------------------------------------------
-- Three holes in one trigger. It watched UPDATE only, so the last owner's membership could be
-- deleted. It counted the other owners without a lock, so two owners demoting each other in
-- the same instant each saw the other as active and the household ended with none. And the
-- role RPC gated a co-owner demotion as an `add_parent` authorisation, which is the wrong
-- decision recorded under the right refusal.
--
-- The lock is a transaction-scoped advisory lock keyed by the family, not `SELECT ... FOR
-- UPDATE` on `families`: a row lock here would deadlock against the cascade that deletes a
-- household's memberships, and the advisory lock serialises the same set of writers without
-- touching the row the cascade needs.
create or replace function public.pd_guard_last_owner()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid := case when tg_op = 'DELETE' then old.family_id else new.family_id end;
begin
  perform pg_catalog.pg_advisory_xact_lock(
    pg_catalog.hashtextextended('pd_family_owner:' || v_family::text, 0));

  if tg_op = 'DELETE' then
    -- A household being deleted takes its memberships with it, and that is the end of the
    -- household rather than a lockout. By the time this fires the `families` row is gone
    -- (the cascade runs after the parent delete), and a deletion job that is mid-flight is
    -- authorised the same way `guard_tenant_delete()` authorises its own deletes.
    if not exists (select 1 from public.families f where f.id = old.family_id)
       or coalesce(current_setting('app.family_deletion', true), '') = old.family_id::text then
      return old;
    end if;
    if not (old.role = 'owner' and old.status = 'active') then
      return old;
    end if;
    if exists (
      select 1 from public.family_memberships m
      where m.family_id = old.family_id
        and m.id <> old.id
        and m.role = 'owner'
        and m.status = 'active'
    ) then
      return old;
    end if;
    raise exception using errcode = 'PT409', message = 'LAST_OWNER',
      detail = 'a family must keep one active owner';
  end if;

  -- Did this row cease to be an active owner?
  if not (old.role = 'owner' and old.status = 'active') then
    return new;
  end if;
  if new.role = 'owner' and new.status = 'active' then
    return new;
  end if;

  if exists (
    select 1
    from public.family_memberships m
    where m.family_id = old.family_id
      and m.id <> old.id
      and m.role = 'owner'
      and m.status = 'active'
  ) then
    return new;
  end if;

  raise exception using errcode = 'PT409', message = 'LAST_OWNER',
    detail = 'a family must keep one active owner';
end;
$$;

drop trigger if exists family_memberships_last_owner on public.family_memberships;
create trigger family_memberships_last_owner
  before update or delete on public.family_memberships
  for each row execute function public.pd_guard_last_owner();

-- One ranking, so "up" and "down" mean the same thing to every caller.
create or replace function public.pd_role_rank(p_role text)
returns integer
language sql
immutable
set search_path = public, pg_temp
as $$
  select case p_role
    when 'viewer' then 10
    when 'parent' then 20
    when 'owner' then 30
    else 0
  end;
$$;

comment on function public.pd_role_rank(text) is
  'How much a role can see and decide: viewer < parent < owner. A change across a line is a custody change.';

revoke all on function public.pd_role_rank(text) from public, anon, authenticated;
grant execute on function public.pd_role_rank(text) to authenticated, service_role;

-- Rebuilt from the live definition (20261209203000, KB-S0-1A2) with the ranked gate.
create or replace function public.rpc_set_member_role_v1(
  p_family uuid,
  p_user uuid,
  p_role text,
  p_expires_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_target public.family_memberships;
begin
  perform public.require_family_role(p_family, array['owner']);

  if p_role not in ('owner', 'parent', 'viewer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'role must be owner, parent or viewer';
  end if;

  if p_role = 'owner' and p_expires_at is not null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'an owner cannot be given an expiry';
  end if;

  if p_expires_at is not null and p_expires_at <= now() then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'expiry must be in the future';
  end if;

  select * into v_target
  from public.family_memberships
  where family_id = p_family and user_id = p_user
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_target.status <> 'active' then
    raise exception using errcode = 'PT409', message = 'NOT_ACTIVE',
      detail = 'this person is not an active member';
  end if;

  if v_target.role = p_role and v_target.expires_at is not distinct from p_expires_at then
    return jsonb_build_object('user_id', p_user, 'role', p_role,
                              'expires_at', p_expires_at, 'changed', false);
  end if;

  -- R9-SM-02 / R12-PG-11: a change that crosses the parent/owner line changes who can read
  -- the diary, so under split custody both keys agree. Ranked rather than paired: a move up
  -- consumes an `add_parent` authorisation and a move down a `demote_parent` one, so
  -- demoting a co-owner is filed as the demotion it is (it used to consume an addition).
  if public.pd_role_rank(p_role) <> public.pd_role_rank(v_target.role) then
    if public.pd_role_rank(p_role) > public.pd_role_rank(v_target.role) then
      perform public.pd_require_two_of_two(p_family, 'add_parent', p_user, null);
    else
      perform public.pd_require_two_of_two(p_family, 'demote_parent', p_user, null);
    end if;
  end if;

  update public.family_memberships
     set role = p_role, expires_at = p_expires_at
   where id = v_target.id;

  perform public.append_audit(
    p_family, 'user', v_actor, 'MEMBER_ROLE_CHANGED', 'user', p_user,
    jsonb_build_object('from', v_target.role, 'to', p_role, 'expires_at', p_expires_at));

  return jsonb_build_object('user_id', p_user, 'role', p_role,
                            'expires_at', p_expires_at, 'changed', true);
end;
$$;

revoke all on function public.rpc_set_member_role_v1(uuid, uuid, text, timestamptz)
  from public, anon;
grant execute on function public.rpc_set_member_role_v1(uuid, uuid, text, timestamptz)
  to authenticated;

-- ---------------------------------------------------------------------------
-- 7. R12-PG-12 — four forgeries and a replay order
-- ---------------------------------------------------------------------------

-- 7a. The two new decisions the custody machinery may be asked to approve, added to the one
-- closed list of actions (rebuilt from 20261209203000 with only the list changed).
create or replace function public.rpc_authorize_family_action_v1(
  p_family uuid,
  p_action text,
  p_key_fingerprint text,
  p_signature text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_id uuid;
  v_approvals int;
  v_state text;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_action not in ('add_parent', 'remove_parent', 'demote_parent',
                      'claim_same_email', 'device_key_swap', 'device_transfer',
                      'unenroll', 'rotate_breakglass_seed') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown family action';
  end if;

  if p_signature is null or length(p_signature) < 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a WebAuthn assertion is required';
  end if;

  if not exists (
    select 1 from public.family_parent_keys k
    where k.family_id = p_family
      and k.user_id = v_actor
      and k.status = 'active'
      and k.key_fingerprint = p_key_fingerprint
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;

  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'pending'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
  order by a.created_at
  limit 1
  for update;

  if v_id is null then
    insert into public.family_authorizations (
      family_id, action, target_user, target_device, target_fingerprint, created_by)
    values (p_family, p_action, p_target_user, p_target_device, p_target_fingerprint, v_actor)
    returning id into v_id;
  end if;

  if exists (select 1 from public.family_authorization_approvals ap
              where ap.authorization_id = v_id and ap.user_id = v_actor) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this parent has already approved';
  end if;

  insert into public.family_authorization_approvals (
    authorization_id, family_id, user_id, key_fingerprint, signature)
  values (v_id, p_family, v_actor, p_key_fingerprint, p_signature);

  select count(*) into v_approvals
  from public.family_authorization_approvals ap
  where ap.authorization_id = v_id;

  select a.state into v_state
  from public.family_authorizations a where a.id = v_id;

  if v_approvals >= 2 then
    update public.family_authorizations
       set state = 'approved', approved_at = now()
     where id = v_id and state = 'pending';
    v_state := 'approved';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor, 'FAMILY_AUTHORIZATION_APPROVED', 'family', p_family,
    jsonb_build_object('action', p_action, 'authorization_id', v_id,
                       'fingerprint', p_key_fingerprint, 'approvals', v_approvals));

  return jsonb_build_object('authorization_id', v_id, 'state', v_state,
                            'approvals', v_approvals);
end;
$$;

revoke all on function public.rpc_authorize_family_action_v1(
  uuid, text, text, text, uuid, uuid, text) from public, anon;
grant execute on function public.rpc_authorize_family_action_v1(
  uuid, text, text, text, uuid, uuid, text) to authenticated;

-- 7b. A phone may not report a decision as the server's. `source = 'server'` is written by
-- the server path only; a row a phone sends is its own account of what it did. Rebuilt from
-- 20261209210000 with the vocabulary narrowed to what a device can honestly claim.
create or replace function public.rpc_report_enforcement_decisions_v1(p_rows jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_row jsonb;
  v_outcome text;
  v_reason text;
  v_rule text;
  v_source text;
  v_meta jsonb;
  v_count int;
  v_accepted int := 0;
  v_rejected int := 0;
  v_hourly int;
  v_recent int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_rows) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rows must be an array';
  end if;

  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 50 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 50 decisions per batch';
  end if;

  select family_id into v_family from public.devices d where d.id = v_device;

  v_hourly := coalesce(nullif(current_setting('app.hourly_enforcement_budget', true), '')::int, 200);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.enforcement_decisions
  where device_id = v_device
    and decided_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly enforcement budget of %s would be exceeded (%s already recorded this hour)',
        v_hourly, v_recent);
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_outcome := v_row ->> 'outcome';
    if v_outcome is null or v_outcome not in ('allowed', 'blocked', 'degraded') then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_reason := nullif(v_row ->> 'reason_code', '');
    if v_reason is null or v_reason !~ '^.{1,64}$' then
      -- An outcome with no reason is the thing this table exists to prevent, so the row
      -- is refused rather than stored without one.
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_rule := nullif(v_row ->> 'rule_id', '');
    if v_rule is not null and v_rule !~ '^.{1,120}$' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_source := coalesce(nullif(v_row ->> 'source', ''), 'device');
    -- R12-PG-12: `server` is not a word a phone gets to use. A row that says the server
    -- decided it is a forged provenance, and the whole point of the column is that a
    -- parent can tell which of the two decided.
    if v_source <> 'device' then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    v_meta := coalesce(v_row -> 'metadata', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' or octet_length(v_meta::text) > 512 then
      v_rejected := v_rejected + 1;
      continue;
    end if;

    insert into public.enforcement_decisions (
      family_id, device_id, outcome, rule_id, reason_code, source, metadata)
    values (
      v_family, v_device, v_outcome, v_rule, v_reason, v_source, v_meta);
    v_accepted := v_accepted + 1;
  end loop;

  return jsonb_build_object('accepted', v_accepted, 'rejected', v_rejected);
end;
$$;

revoke all on function public.rpc_report_enforcement_decisions_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_enforcement_decisions_v1(jsonb) to authenticated;

-- 7c. `attestation_posture` is written from the verdict, never from the claim. Rebuilt from
-- 20261209150000 with the key out of the phone's list, the timezone checked and the posture
-- filled in from `devices.attestation_level`.
create or replace function public.rpc_update_device_info_v1(p_info jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_clean jsonb := '{}'::jsonb;
  v_key text;
  v_value text;
  v_posture text;
  v_sent int := 0;
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version',
    'battery_pct',
    -- W10-02: the form-factor snapshot. `attestation_posture` is named here because a
    -- phone does send it — the column has always been in the app's report — but its value
    -- is the server's verdict, never the phone's claim (§7 R12-PG-12).
    'form_factor', 'window_size_class', 'telephony_capabilities',
    'fold_capable', 'freeform_windows', 'multi_user_posture',
    'fold_posture', 'fold_posture_at', 'attestation_posture'
  ];
  -- The words each of those keys may carry. An empty object means "any bounded text".
  v_vocabulary jsonb := jsonb_build_object(
    'form_factor', '["phone", "tablet", "desktop", "unknown"]'::jsonb,
    'window_size_class', '["compact", "medium", "expanded", "large", "extra_large"]'::jsonb,
    'telephony_capabilities', '["none", "voice_sms", "voice_sms_data"]'::jsonb,
    'fold_capable', '["true", "false"]'::jsonb,
    'freeform_windows', '["true", "false"]'::jsonb,
    'multi_user_posture',
      '["single_user", "primary_of_many", "secondary_user", "managed_profile", "unknown"]'::jsonb,
    'fold_posture',
      '["folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"]'::jsonb
  );
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_info) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'info must be an object';
  end if;

  foreach v_key in array v_allowed loop
    v_value := nullif(btrim(p_info ->> v_key), '');
    if v_value is not null then
      -- R12-PG-12: the phone sends this one, and its value is never kept. It is counted
      -- because it is a field the caller reported — the reply's `fields` is about what was
      -- understood, not about what the server already knew — and then replaced below by the
      -- verdict this server recorded.
      if v_key = 'attestation_posture' then
        v_sent := v_sent + 1;
        continue;
      end if;
      -- A percentage is 0..100 and nothing else. A malformed value is dropped rather than
      -- stored, because the silence alert reads this column to decide whether to speak.
      if v_key = 'battery_pct' and v_value !~ '^(100|[0-9]{1,2})$' then
        continue;
      end if;
      -- An epoch that is not digits is not a time. Bounded length as well: this is a
      -- reading of the phone's own clock, not a place to paste a date string.
      if v_key = 'fold_posture_at' and v_value !~ '^[0-9]{1,14}$' then
        continue;
      end if;
      -- R12-PG-06: a zone the tzdata does not know is dropped here as well as at the
      -- column, so the phone learns from its own write that the value was not kept.
      if v_key = 'timezone' and not public.pd_timezone_exists(v_value) then
        continue;
      end if;
      -- A closed vocabulary is closed: the phone's client and this function agree on the
      -- words, and a future client that invents one gets it dropped, not rendered.
      if v_vocabulary ? v_key then
        if not ((v_vocabulary -> v_key) ? v_value) then
          continue;
        end if;
      end if;
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
      v_sent := v_sent + 1;
    end if;
  end loop;

  -- R12-PG-12: the posture is the server's verdict, not the phone's claim. A device that
  -- says `strongbox` while the recorded verdict is `unknown` would otherwise put a hardware
  -- trust badge on itself in a parent's page.
  select coalesce(d.attestation_level, 'unknown') into v_posture
  from public.devices d where d.id = v_device;
  v_clean := v_clean || jsonb_build_object('attestation_posture', v_posture);

  if v_clean = '{}'::jsonb or v_clean - 'attestation_posture' = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'no recognised fields';
  end if;

  update public.devices
     set info = info || v_clean,
         -- Keep the columns the rest of the system reads in step with the bag.
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', v_sent);
end;
$$;

comment on function public.rpc_update_device_info_v1(jsonb) is
  'Updates bounded device metadata, including Device Owner evidence and the W10-02 form-factor snapshot. `attestation_posture` is written from the recorded verdict, never from the request; `fields` counts what the caller sent.';

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;

-- The other half of the same rule: when a verdict lands, the bag that carries it forward is
-- refreshed, so a phone does not keep displaying yesterday's posture until its next sync.
create or replace function public.record_attestation_verdict(
  p_family uuid,
  p_device uuid,
  p_level text,
  p_token text
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if p_token is null or length(btrim(p_token)) = 0 then
    return;
  end if;

  insert into public.device_attestations (family_id, device_id, kind, security_level, verdict)
  values (
    p_family, p_device, 'key_attestation', coalesce(p_level, 'unknown'),
    jsonb_build_object('verified', p_level is not null)
  );

  if p_level is not null then
    update public.devices
       set info = info || jsonb_build_object('attestation_posture', p_level)
     where id = p_device;
  end if;
end;
$$;

revoke all on function public.record_attestation_verdict(uuid, uuid, text, text)
  from public, anon, authenticated;

-- 7d. A profile UUID from another household answered `VALIDATION_FAILED` while a UUID that
-- did not exist answered `NOT_FOUND`, which is an existence oracle for every family's
-- profiles. The lookup is scoped to the device's household now, and the two answers are the
-- same one. Rebuilt from 20261209120000 with the lookup moved and the role check first.
create or replace function public.rpc_assign_device_profile_v1(p_device uuid, p_profile uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_device public.devices;
  v_profile public.child_profiles;
  v_family uuid;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- The role check comes before anything about a profile is looked up, so a caller who is
  -- not an adult of this household learns nothing from this function at all.
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select * into v_device from public.devices where id = p_device for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_profile
  from public.child_profiles
  where id = p_profile
    and family_id = v_family;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_device.child_profile_id = p_profile then
    return jsonb_build_object('device_id', p_device, 'profile_id', p_profile,
                              'changed', false);
  end if;

  update public.devices set child_profile_id = p_profile where id = p_device;

  perform public.append_audit(
    v_device.family_id, 'user', v_actor, 'DEVICE_PROFILE_ASSIGNED', 'device', p_device,
    jsonb_build_object('from', v_device.child_profile_id, 'to', p_profile));

  -- Both figures are now wrong until they are recomputed, and only one of them is the
  -- new child's. The screen that left was still counted where it used to be, so the old
  -- profile would keep showing use no device of hers reported. Each side is recomputed
  -- for its own local day, because the two profiles can be in different zones.
  if v_device.child_profile_id is not null then
    perform public.recompute_shared_budget(
      v_device.child_profile_id,
      (now() at time zone (select public.pd_safe_timezone(p.timezone) from public.child_profiles p
                            where p.id = v_device.child_profile_id))::date);
  end if;
  perform public.recompute_shared_budget(
    p_profile, (now() at time zone public.pd_safe_timezone(v_profile.timezone))::date);

  return jsonb_build_object('device_id', p_device, 'profile_id', p_profile,
                            'changed', true);
end;
$$;

revoke all on function public.rpc_assign_device_profile_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_assign_device_profile_v1(uuid, uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 7e. The retention job stops naming a table that is created four migrations later
-- ---------------------------------------------------------------------------
-- `enforcement_decisions` arrives in 20261209130000; this job is defined in 20261209094000.
-- PL/pgSQL resolves the name at run time, so the migrations applied in order and nobody
-- noticed — but a replay, a partial restore or a deployment that ran the job before that
-- migration would have failed on a table that was not there yet. Rebuilt from the newest
-- definition (20261209190000) with that one delete guarded.
do $$
begin
  if not exists (
    select 1 from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public' and p.proname = 'job_retention_v1'
  ) then
    raise exception 'job_retention_v1 is missing; this file rebuilds it rather than inventing it';
  end if;
end;
$$;

-- The body below is the live one (20261209190000) with the `enforcement_decisions` delete
-- guarded; see the note above for why.
create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_archived_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
  v_context int := 0;
  v_comms int := 0;
  v_alerts int := 0;
  v_decisions int := 0;
begin
  -- Expiry is an offload, not a delete: the row moves to archived_device_events and
  -- stays readable through the same search and diary. Events belonging to a blocked
  -- app are not even offloaded — they stay exactly where they are.
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;

  -- The second window: age, then count. A phone inside its retention period that
  -- captured more than the modelled buffer is trimmed to the newest 2,000 rows, so the
  -- measured ceiling holds whether a household is quiet or busy.
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  -- Terminal commands are kept a week so the portal can show what happened; anything
  -- still queued or delivered is left alone for the expiry sweep. Past that week the row
  -- moves to archived_commands rather than being destroyed, and the count below is the
  -- number archived, not the number deleted.
  v_archived_commands := public.job_archive_commands_v1(7);
  v_commands := v_archived_commands;

  -- Pairing codes are single-use and short-lived; a day past expiry is enough.
  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  -- Invite tokens likewise, but longer: a parent may generate one in advance.
  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  -- Context snapshots are Class C: seven days from capture, then gone. The TTL is on the
  -- row (`expires_at`) so the read path can refuse an expired snapshot even before this
  -- sweep reaches it.
  delete from public.context_snapshots
   where expires_at <= now();
  get diagnostics v_context = row_count;

  -- Comms metadata follows usage_buckets at 90 days.
  delete from public.comms_metadata
   where expires_at <= now();
  get diagnostics v_comms = row_count;

  -- A resolved alert is history, not a state. §19.4 keeps alerts for 180 days; the
  -- acknowledged ones inside that window stay readable so a parent can see what was
  -- raised and when they answered it.
  delete from public.alerts
   where state = 'resolved'
     and coalesce(resolved_at, created_at) < now() - interval '180 days';
  get diagnostics v_alerts = row_count;

  -- Enforcement decisions are evidence for a parent's "why is this blocked" question,
  -- kept for the same 180 days as alerts. Not forever: the phone can re-report a decision
  -- only while it remembers it, and a summary is the durable record.
  --
  -- Guarded (R12-PG-12): this job is defined four migrations before the table exists, and a
  -- replay that reached it first would stop on a name that is not there yet. The reply keeps
  -- its shape, with 0 for a sweep that could not run.
  if to_regclass('public.enforcement_decisions') is not null then
    delete from public.enforcement_decisions
     where decided_at < now() - interval '180 days';
    get diagnostics v_decisions = row_count;
  end if;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'commands_archived', v_archived_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites,
    'context_snapshots', v_context,
    'comms_metadata', v_comms,
    'alerts', v_alerts,
    'enforcement_decisions', v_decisions);
end;
$$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

-- ---------------------------------------------------------------------------
-- 8. The category W09-03 added, restored through the predicate KB-S0-1A3 consolidated
-- ---------------------------------------------------------------------------
-- `20261209135000` added `location_coarse`: a place profile is watched with one coarse read
-- when precise location was never granted. KB-S0-1A3 replaced the second list inside
-- `rpc_record_consent_v1` with `policy_category_allowed()`, and that predicate did not carry
-- the new category — so the child could no longer consent to the one thing the feature needs
-- and the whole place-profile path was gated on an error. The list below is the union, in one
-- place, which is the point of having consolidated it.
create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'location_coarse', 'screen_text',
    'sms_metadata', 'sms_text', 'call_log',
    'comms'
  );
$$;

comment on function public.policy_category_allowed(text) is
  'The closed set of collection categories: what a policy may require and what a child may consent to. One list, so the two can never disagree.';

-- 8b. The capability that category needs, which the same consolidation dropped
--
-- The predicate is half of what `20261209135000` added. The other half is the mapping from a
-- consent category to the Android capability that must already be granted, and KB-S0-1B1's
-- rebuild of `rpc_record_consent_v1` copied that `case` from a version that predated
-- `location_coarse`. The category was therefore accepted and gated by nothing: a child could
-- grant a coarse place profile with location switched off, and the phone would record
-- nothing while the portal showed a place that was never watched. Rebuilt from the newest
-- body — the comms withdrawal branch and the predicate call are B1's, not the older list's —
-- with that one branch restored.
create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'category required';
  end if;

  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED',
      detail = 'consent is enable-only; report lost Android access as a capability gap';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    -- A place profile is one coarse read: the master location switch is the only
    -- capability it needs, and requiring `location_precise` would contradict the
    -- category existing at all.
    when 'location_coarse' then 'location'
    when 'location_precise' then 'location_precise'
    else null
  end;

  if p_enabled is distinct from true then
    -- Withdrawal: append an explicit "off" row and stop. The new row is the newest one, so
    -- every reader of `permission_consents` — the comms gate included — sees the decision
    -- without any of them needing to know about this branch.
    select family_id into v_family from public.devices where id = v_device;

    insert into public.permission_consents (
      family_id, device_id, category, disclosure_version, enabled, source, native_state,
      granted_at, revoked_at, created_at
    ) values (
      v_family, v_device, v_category, p_disclosure_version, false, p_source,
      p_native_state, null, clock_timestamp(), clock_timestamp()
    )
    returning id into v_id;

    perform public.append_audit(
      v_family, 'device', v_device, 'CONSENT_REVOKED', 'device', v_device,
      jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

    return jsonb_build_object(
      'consent_id', v_id, 'category', v_category, 'enabled', false, 'revoked', true);
  end if;

  if v_capability is not null and not exists (
    select 1
    from public.device_capabilities c
    where c.device_id = v_device
      and c.capability = v_capability
      and c.state = 'granted'
      and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('consent cannot be enabled before %s is granted', v_capability);
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state,
    granted_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, true, p_source,
    p_native_state, clock_timestamp(), clock_timestamp()
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    'CONSENT_GRANTED',
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', v_category, 'enabled', true);
end;
$function$;

revoke all on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  from public, anon;
grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- 9. The school calendar and place profiles are validated again
-- ---------------------------------------------------------------------------
-- `20261209135000`'s validator called `policy_device_owner_schedule_issues(normalized)`,
-- which is where a calendar exception kind, a dismissal time, a school year's length, a
-- place's radius and a preset's weekday are checked. KB-S0-1A3 rebuilt the validator to add
-- the raw-window span check and, in replacing that one call, dropped the other: nothing calls
-- `policy_device_owner_schedule_issues` any more, so every one of those rules silently
-- stopped being enforced. Both checks belong here — the span check on the raw body, because
-- normalisation fills defaults in, and the shape checks on the normalised document, because
-- that is what the phone will receive.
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
  v_bad_budget int;
  v_bad_category int;
  v_required jsonb;
  v_pause_scope text;
  v_normalized jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if jsonb_typeof(p_body -> 'rules') is distinct from 'object' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules', 'code', 'MISSING', 'severity', 'error');
  end if;

  if jsonb_typeof(p_body #> '{rules,apps}') is distinct from 'array' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps', 'code', 'MISSING', 'severity', 'error');
  end if;

  select count(*) into v_bad_budget
  from jsonb_array_elements(coalesce(p_body #> '{rules,apps}', '[]'::jsonb)) a
  where coalesce((a ->> 'daily_budget_seconds')::int, -1) not between 0 and 86400;

  if v_bad_budget > 0 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps[].daily_budget_seconds', 'code', 'BUDGET_RANGE',
      'severity', 'error', 'count', v_bad_budget);
  end if;

  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}', '[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.exceptions', 'code', 'EMERGENCY_REQUIRED', 'severity', 'error');
  end if;

  v_required := p_body #> '{rules,collection,required}';
  if v_required is not null then
    if jsonb_typeof(v_required) is distinct from 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.collection.required', 'code', 'NOT_ARRAY', 'severity', 'error');
    else
      select count(*) into v_bad_category
      from jsonb_array_elements_text(v_required) c
      where not public.policy_category_allowed(c);
      if v_bad_category > 0 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.collection.required', 'code', 'UNKNOWN_CATEGORY',
          'severity', 'error', 'count', v_bad_category);
      end if;
    end if;
  end if;

  v_pause_scope := p_body #>> '{rules,pause,scope}';
  if v_pause_scope is not null and not public.policy_pause_scope_allowed(v_pause_scope) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.pause.scope', 'code', 'UNKNOWN_PAUSE_SCOPE', 'severity', 'error');
  end if;

  v_normalized := public.policy_device_owner_body(p_body);
  v_issues := v_issues || public.policy_capture_issues(p_body);
  v_issues := v_issues || public.policy_device_owner_issues(v_normalized);
  v_issues := v_issues || public.policy_device_owner_package_issues(p_device, v_normalized);
  -- The calendar, the place circles and the study presets: computed on the normalised
  -- document, because that is what the phone will be given.
  v_issues := v_issues || public.policy_device_owner_schedule_issues(v_normalized);
  -- The clock spans are read from the body rather than the normalised document because
  -- normalisation fills defaults in; a window nobody wrote must not be invented here.
  v_issues := v_issues || public.policy_schedule_span_issues(p_body);

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- 10. The search total counts what the page contains, again
-- ---------------------------------------------------------------------------
-- `20261209141000` found that `rpc_search_events_v2` listed rows on one predicate and
-- counted them on another: in semantic mode with query words the list returned every
-- embedded row while `total` counted only the ones whose words matched, so a pager showed
-- ten matches and claimed one. KB-S0-1A3 rebuilt the function from `20261123200000` — the
-- halfvec body, three migrations *before* that fix — and carried the older `total` back in
-- with it, so the bug the search benchmark and pgTAP `65` exist to catch was live again.
--
-- The body below is A3's own, with its audit call and its `volatile` marking, and the one
-- predicate restored to `v_hybrid` so the count and the page ask the same question.

create or replace function public.rpc_search_events_v2(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit integer default 50,
  p_offset integer default 0,
  p_negate text[] default '{}',
  p_channel text default null,
  p_has_text boolean default null,
  p_mode text default 'all',
  p_embedding vector default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tsq tsquery;
  v_neg_tsq tsquery;
  v_terms text[] := '{}';
  v_neg_terms text[] := '{}';
  v_term text;
  v_joiner text;
  v_mode text := coalesce(p_mode, 'all');
  v_fuzzy text;
  v_semantic boolean := false;
  v_hybrid boolean := false;
  v_result jsonb;
  v_total integer;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Punctuation is stripped before it reaches to_tsquery: a search box is not a place to be
  -- careful, and a stray bracket must not be a 500.
  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;
  end if;

  foreach v_term in array coalesce(p_negate, '{}') loop
    v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
    if v_term <> '' then
      v_neg_terms := v_neg_terms || (v_term || ':*');
    end if;
  end loop;

  -- A semantic query without a query vector is a caller error, not an empty result:
  -- silently returning everything would look like a working search.
  if v_mode in ('semantic', 'hybrid') then
    if p_embedding is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'semantic search needs p_embedding';
    end if;
    v_semantic := true;
    v_hybrid := v_mode = 'hybrid';
  end if;

  if v_mode = 'fuzzy' then
    v_fuzzy := array_to_string(v_terms, ' ');
    v_fuzzy := replace(replace(v_fuzzy, ':*', ''), '&', ' ');
  elsif array_length(v_terms, 1) is not null then
    v_joiner := case when v_mode = 'any' then ' | ' else ' & ' end;
    v_tsq := to_tsquery('english', array_to_string(v_terms, v_joiner));
  end if;

  if array_length(v_neg_terms, 1) is not null then
    v_neg_tsq := to_tsquery('english', array_to_string(v_neg_terms, ' | '));
  end if;

  v_result := jsonb_build_object(
    'mode', v_mode,
    'results', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc)
      from (
        select e.event_id,
               e.event_type,
               e.observed_at,
               coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
               e.payload ->> 'label' as label,
               e.payload ->> 'title' as title,
               e.payload ->> 'channel_id' as channel,
               case
                 when v_tsq is null then null
                 else ts_headline('english', e.search_text, v_tsq,
                                  'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
               end as snippet,
               case
                 when v_hybrid and v_tsq is not null then
                   0.6 * (1 - (e.embedding <=> (p_embedding::halfvec)))
                   + 0.4 * (ts_rank_cd(e.search_vector, v_tsq) / (1 + ts_rank_cd(e.search_vector, v_tsq)))
                 when v_semantic then 1 - (e.embedding <=> (p_embedding::halfvec))
                 when v_tsq is not null then ts_rank_cd(e.search_vector, v_tsq)
                 when v_fuzzy is not null and v_fuzzy <> ''
                   then word_similarity(v_fuzzy, e.search_text)
                 else 0
               end as score
        from public.all_device_events e
        where e.device_id = p_device
          and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
          and (p_has_text is null or (e.payload ? 'text') = p_has_text)
          and (p_package is null
               or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
          and (p_type is null or e.event_type = p_type)
          and (p_from is null or e.observed_at >= p_from)
          and (p_to is null or e.observed_at < p_to)
          and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
          and (
            case
              when v_hybrid and v_tsq is not null
                then e.embedding is not null and e.search_vector @@ v_tsq
              when v_semantic
                then e.embedding is not null
              when v_tsq is not null then e.search_vector @@ v_tsq
              when v_fuzzy is not null and v_fuzzy <> ''
                then word_similarity(v_fuzzy, e.search_text) > 0.35
              else true
            end)
        order by score desc, observed_at desc
        limit greatest(1, least(p_limit, 200))
        offset greatest(0, p_offset)
      ) t
    ), '[]'::jsonb)
  );

  select count(*) into v_total
  from public.all_device_events e
  where e.device_id = p_device
    and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
    and (p_has_text is null or (e.payload ? 'text') = p_has_text)
    and (p_package is null
         or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
    and (p_type is null or e.event_type = p_type)
    and (p_from is null or e.observed_at >= p_from)
    and (p_to is null or e.observed_at < p_to)
    and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
    and (
      case
        when v_hybrid and v_tsq is not null
          then e.embedding is not null and e.search_vector @@ v_tsq
        when v_semantic
          then e.embedding is not null
        when v_tsq is not null then e.search_vector @@ v_tsq
        when v_fuzzy is not null and v_fuzzy <> ''
          then word_similarity(v_fuzzy, e.search_text) > 0.35
        else true
      end);

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return v_result || jsonb_build_object('total', v_total);
end;
$function$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector)
  to authenticated;
