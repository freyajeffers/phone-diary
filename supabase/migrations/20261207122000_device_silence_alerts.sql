-- device silence alerts — a phone that stops checking in becomes a fact the family owns.
--
-- The portal could already say "quiet for 3h 20m" beside a phone, but that sentence was
-- computed in the browser from `last_seen_at` at the moment somebody happened to look. A
-- parent who was not looking on that day learned nothing, which is the same failure the
-- guard-state events were written to fix (20261125070000): a state that only exists while
-- a page is open is not a state the family has.
--
-- This is §13.14's "stale device detector" and the `alerts` table from §13.3, with the
-- family/operator split made explicit:
--
--   public.alerts       family-facing. A parent may read it (RLS by membership) and
--                       acknowledge it. One open row per device per kind, deduplicated on
--                       a partial unique index so a week of silence is one alert with
--                       refreshed evidence rather than 168 of them.
--   public.ops_alerts   operator-facing (20261207120000). No family, no device.
--
-- The threshold is four hours, configurable, and clamped to at least one hour: the app
-- syncs on a fraction of that interval even on a battery-constrained phone, so anything
-- shorter would page a parent about a nap.
--
-- Low-battery suppression. A phone that said "4%" and then went quiet is doing what a
-- phone does; alerting on it teaches a parent to distrust the alert. The rule reads
-- `devices.info->>'battery_pct'`, which `rpc_update_device_info_v1` accepts from here on
-- and the Android client reports each cycle. It is deliberately narrow: only a last
-- reading of 5% or lower suppresses, and only the family alert — the operator's job run
-- still reports how many were suppressed, so a phone that died at 4% and stayed dead is
-- visible instead of invisible.

-- ---------------------------------------------------------------------------
-- The record
-- ---------------------------------------------------------------------------
create table if not exists public.alerts (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid references public.devices(id) on delete cascade,
  -- A closed vocabulary, like the push copy it feeds. A new kind is a migration with a
  -- sentence and a test, not a string invented at a call site.
  kind text not null check (kind in ('DEVICE_SILENT')),
  severity text not null check (severity in ('info', 'warning', 'critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open', 'acknowledged', 'resolved')),
  -- Counts and timestamps only: never a notification, never a title, never a location.
  evidence jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  acknowledged_at timestamptz,
  acknowledged_by uuid references public.users(id) on delete set null,
  resolved_at timestamptz
);

comment on table public.alerts is
  'Family-facing alerts. One open row per (family, dedupe key); evidence is counts and timestamps, never content.';

create unique index if not exists alerts_open_key
  on public.alerts (family_id, dedupe_key) where state <> 'resolved';
create index if not exists alerts_device_idx on public.alerts (device_id, created_at desc);
create index if not exists alerts_family_idx on public.alerts (family_id, state, created_at desc);

alter table public.alerts enable row level security;

drop policy if exists alerts_read on public.alerts;
create policy alerts_read on public.alerts
  for select to authenticated
  using (public.is_family_member(family_id));

-- No insert, update or delete grant: the job writes them as the definer and a parent
-- acknowledges through rpc_ack_alert_v1, so a client cannot invent an alert or silently
-- resolve one it does not like.
revoke all on public.alerts from anon, authenticated;
grant select on public.alerts to authenticated;

-- ---------------------------------------------------------------------------
-- Acknowledge — the parent's half of the conversation
-- ---------------------------------------------------------------------------
create or replace function public.rpc_ack_alert_v1(p_alert uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := (select auth.uid());
  v_row record;
begin
  if v_actor is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select a.id, a.family_id, a.device_id, a.kind, a.state
    into v_row
  from public.alerts a
  where a.id = p_alert;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_row.family_id, array['owner', 'parent']);

  -- A resolved alert stays resolved: acknowledging what is already over would rewrite
  -- the history of when a parent saw it.
  if v_row.state = 'resolved' then
    return jsonb_build_object('id', v_row.id, 'state', 'resolved');
  end if;

  -- Idempotent on purpose: a double-submit or a stale tab must not fail, and must not
  -- write a second audit row for one acknowledgement.
  if v_row.state = 'open' then
    update public.alerts
       set state = 'acknowledged',
           acknowledged_at = now(),
           acknowledged_by = v_actor
     where id = p_alert;

    perform public.append_audit(
      v_row.family_id, 'user', v_actor, 'ALERT_ACKNOWLEDGED', 'alert', p_alert,
      jsonb_build_object('kind', v_row.kind, 'device_id', v_row.device_id));
  end if;

  return jsonb_build_object('id', v_row.id, 'state', 'acknowledged');
end;
$$;

revoke all on function public.rpc_ack_alert_v1(uuid) from public, anon;
grant execute on function public.rpc_ack_alert_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- The detector
-- ---------------------------------------------------------------------------
create or replace function public.job_check_device_heartbeats_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_after int := coalesce(nullif(current_setting('app.device_silent_after_seconds', true), '')::int, 14400);
  v_low_battery int := coalesce(nullif(current_setting('app.device_silent_low_battery_pct', true), '')::int, 5);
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
    if r.battery_pct <= v_low_battery then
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
          'battery_pct', r.battery_pct));
    else
      -- Still silent: keep the first raise time and the acknowledgement, refresh only
      -- what changed. A parent who acknowledged "quiet for 4 hours" should see the same
      -- row later saying "quiet for 9 hours", not a queue of eleven alerts.
      update public.alerts
         set evidence = jsonb_build_object(
               'last_seen_at', r.last_seen_at,
               'silent_seconds', r.silent_seconds,
               'threshold_seconds', v_after,
               'battery_pct', r.battery_pct)
       where id = v_alert;
    end if;
  end loop;

  -- Anything no longer true resolves itself: the phone spoke again, the phone was
  -- revoked, or its battery reading dropped into the suppressed band. A parent never has
  -- to dismiss an alert that stopped being an alert.
  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'DEVICE_SILENT'
     and a.state <> 'resolved'
     and not exists (
       select 1 from public.devices d
       where d.id = a.device_id
         and d.enrollment_state = 'active'
         and coalesce(d.last_seen_at, d.created_at) < now() - make_interval(secs => v_after)
         and case
               when d.info ->> 'battery_pct' ~ '^(100|[0-9]{1,2})$'
                 then (d.info ->> 'battery_pct')::int
               else 100
             end > v_low_battery);
  get diagnostics v_resolved = row_count;

  return jsonb_build_object(
    'threshold_seconds', v_after,
    'low_battery_pct', v_low_battery,
    'silent', v_silent,
    'suppressed_low_battery', v_suppressed,
    'resolved', v_resolved);
end;
$$;

revoke all on function public.job_check_device_heartbeats_v1() from public, anon, authenticated;
grant execute on function public.job_check_device_heartbeats_v1() to service_role;

-- ---------------------------------------------------------------------------
-- The device may report its battery
--
-- Rebuilt from the live definition (20261204081000), not from the first version of this
-- function: the device_owner_* fields were added to the whitelist after it was written,
-- and a hand-retyped body once silently dropped a later addition in this repository.
-- `battery_pct` joins the list, validated: this value decides whether a parent is told
-- their child's phone has gone quiet, so "4%" is the only shape that can arrive — not
-- "low", not "-1", not a payload.
-- ---------------------------------------------------------------------------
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
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version',
    'battery_pct'
  ];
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
      -- A percentage is 0..100 and nothing else. A malformed value is dropped rather than
      -- stored, because the silence alert reads this column to decide whether to speak.
      if v_key = 'battery_pct' and v_value !~ '^(100|[0-9]{1,2})$' then
        continue;
      end if;
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
    end if;
  end loop;

  if v_clean = '{}'::jsonb then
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

  return jsonb_build_object('ok', true, 'fields', (select count(*) from jsonb_object_keys(v_clean)));
end;
$$;

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Seed and schedule
-- ---------------------------------------------------------------------------
insert into public.job_runs (job, cadence) values ('heartbeats', interval '10 minutes')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; heartbeat schedule not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_heartbeats';
  perform cron.schedule(
    'pd_heartbeats',
    '*/10 * * * *',
    'select public.job_run_v1(''heartbeats'')');
  raise notice 'scheduled pd_heartbeats';
end;
$$;
