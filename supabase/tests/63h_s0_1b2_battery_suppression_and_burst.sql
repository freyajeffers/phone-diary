-- Assembly for supabase/tests/63h_s0_1b2_battery_suppression_and_burst.sql
-- The pre-index join shape, as a set-returning function inside the test transaction.
create function pg_temp.burst_old_shape(p_threshold int)
returns table (device_id uuid, events int, first_at timestamptz, last_at timestamptz, local_date date)
language sql
as $$
  select d.id as device_id,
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
  having count(e.id) >= p_threshold
$$;

-- The new lateral shape, verbatim from job_explainable_alerts_v1's loop.
create function pg_temp.burst_new_shape(p_threshold int)
returns table (device_id uuid, events int, first_at timestamptz, last_at timestamptz, local_date date)
language sql
as $$
  select d.id as device_id,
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
  ) b on b.events >= p_threshold
  where d.enrollment_state = 'active'
  order by d.id
$$;

-- Ages a device's context rows past the fifteen-minute floor while keeping their
-- current order (the newest stays newest), so a test can report again without
-- waiting and without making "the newest row" ambiguous.
create function pg_temp.age_context(p_device uuid)
returns void
language sql
as $$
  update public.context_snapshots c
     set captured_at = now() - interval '20 minutes' - (r.n || ' minutes')::interval,
         expires_at = now() + interval '6 days'
    from (select id, row_number() over (order by captured_at desc, id desc) as n
            from public.context_snapshots
           where device_id = p_device) r
   where c.id = r.id;
$$;
-- 63h -- KB-S0-1B2 follow-up: battery suppression and the indexed burst query
-- pgTAP: run with `npx supabase test db`
--
-- What is under test is two claims a parent's page depends on:
--
--   1. a phone that keeps saying the same thing about its battery writes one row
--      that stays current, not a row every fifteen minutes -- and every real
--      transition (a band, a charging flip, a field that became unavailable)
--      still gets its own row;
--   2. the burst aggregate, now shaped for a partial index, counts exactly what
--      the un-indexed join shape counted, on the same fixture rows.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(36);

-- ---------------------------------------------------------------------------
-- fixtures: one household, one owner, one phone with a known device session
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('f1000000-0000-0000-0000-000000000001'),
  ('f1000000-0000-0000-0000-000000000002');
insert into public.users (id, display_name) values
  ('f1000000-0000-0000-0000-000000000001', 'Owner'),
  ('f1000000-0000-0000-0000-000000000002', 'Second owner');
insert into public.families (id, name, created_by, timezone) values
  ('f2000000-0000-0000-0000-000000000001', 'Battery House',
   'f1000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('f2000000-0000-0000-0000-000000000001', 'f1000000-0000-0000-0000-000000000001', 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, install_id)
values ('f3000000-0000-0000-0000-000000000001', 'f2000000-0000-0000-0000-000000000001',
        'f1000000-0000-0000-0000-000000000002', 'Battery phone', 'k-battery', 'fp-battery',
        'active', 'install-battery');

-- every phone in this database is made to look alive: the burst job counts
-- across the whole installation, so a seeded demo phone must not become part of
-- the expected count. Rolled back with the rest of the file.
update public.devices set last_seen_at = now() where id::text not like 'f3000000%';

-- ---------------------------------------------------------------------------
-- §1 the band: the low threshold is the only exact boundary
-- ---------------------------------------------------------------------------
select extensions.is(public.pd_battery_band(3, 5), 0, 'a flat reading is band zero');
select extensions.is(public.pd_battery_band(5, 5), 0, 'exactly at the low threshold is band zero');
select extensions.is(public.pd_battery_band(6, 5), 1, 'one point above it leaves the band');
select extensions.is(public.pd_battery_band(15, 5), 1, 'and the whole ten-point band with it');
select extensions.is(public.pd_battery_band(16, 5), 2, 'the next ten points are the next band');
select extensions.is(public.pd_battery_band(100, 5), 10, 'a full battery is the last band');
select extensions.is(public.pd_battery_band(null, 5), null, 'no reading is no band');

-- ---------------------------------------------------------------------------
-- §2 a duplicate is a duplicate, a transition is not
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_context_warrants_row(
    '{"battery_pct":{"state":"ok","value":81}}'::jsonb,
    '{"battery_pct":{"state":"ok","value":84}}'::jsonb, 5),
  false,
  'two readings in one band warrant no new row');

select extensions.is(
  public.pd_context_warrants_row(
    '{"battery_pct":{"state":"ok","value":85}}'::jsonb,
    '{"battery_pct":{"state":"ok","value":86}}'::jsonb, 5),
  true,
  'and the next band is a new row');

select extensions.is(
  public.pd_context_warrants_row(
    '{"battery_pct":{"state":"ok","value":6}}'::jsonb,
    '{"battery_pct":{"state":"ok","value":5}}'::jsonb, 5),
  true,
  'crossing the low threshold downwards is a transition');

select extensions.is(
  public.pd_context_warrants_row(
    '{"battery_pct":{"state":"ok","value":5}}'::jsonb,
    '{"battery_pct":{"state":"ok","value":6}}'::jsonb, 5),
  true,
  'and so is crossing it back up');

select extensions.is(
  public.pd_context_warrants_row(
    '{"is_charging":{"state":"ok","value":true}}'::jsonb,
    '{"is_charging":{"state":"ok","value":false}}'::jsonb, 5),
  true,
  'a charging flip is a transition even at the same battery');

select extensions.is(
  public.pd_context_warrants_row(
    '{"network_type":{"state":"ok","value":"wifi"}}'::jsonb,
    '{"network_type":{"state":"unavailable"}}'::jsonb, 5),
  true,
  'a reading that became unavailable is a transition');

select extensions.is(
  public.pd_context_warrants_row(
    '{"network_type":{"state":"unavailable"}}'::jsonb,
    '{"network_type":{"state":"unavailable"}}'::jsonb, 5),
  false,
  'but two unavailable readings say the same nothing');

select extensions.is(
  public.pd_context_warrants_row(
    '{"dnd_mode":{"state":"ok","value":"off"}}'::jsonb,
    '{"dnd_mode":{"state":"ok","value":"off"},"theme_mode":{"state":"ok","value":"dark"}}'::jsonb,
    5),
  true,
  'a field that appeared is a change to the sentence');

select extensions.is(
  public.pd_context_warrants_row(null, '{"battery_pct":{"state":"ok","value":50}}'::jsonb, 5),
  true,
  'a first reading always warrants a row');

-- ---------------------------------------------------------------------------
-- §3 the writer: one row that stays current, and a new row on a transition
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":84},"network_type":{"state":"ok","value":"wifi"}}') ->> 'stored'),
  'true',
  'the first reading is stored');

-- The per-device floor is checked first, so a duplicate is only reported as a
-- duplicate once the floor has passed: the rows are aged here exactly as the
-- throttle test in 61 backdates its snapshot.
reset role;
select pg_temp.age_context('f3000000-0000-0000-0000-000000000001');
set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":83},"network_type":{"state":"ok","value":"wifi"}}') ->> 'coalesced'),
  'true',
  'a second reading in the same band is folded into the row that already says it');

reset role;
select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  1,
  'and no second row exists');

select extensions.is(
  (select fields -> 'battery_pct' ->> 'value'
     from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  '83',
  'the kept row carries the newest reading, not the first one');

select pg_temp.age_context('f3000000-0000-0000-0000-000000000001');
set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":4},"network_type":{"state":"ok","value":"wifi"}}') ->> 'coalesced')
    is null,
  true,
  'a battery that crossed the low threshold is not folded away');

reset role;
select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  2,
  'it gets its own row');

select pg_temp.age_context('f3000000-0000-0000-0000-000000000001');
set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":4},"network_type":{"state":"ok","value":"cellular"}}') ->> 'coalesced')
    is null,
  true,
  'a network change beside the same battery is a transition, not a duplicate');

reset role;
select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  3,
  'it gets its own row too');

select pg_temp.age_context('f3000000-0000-0000-0000-000000000001');
set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":4},"network_type":{"state":"ok","value":"cellular"}}') ->> 'coalesced'),
  'true',
  'the same reading again is folded into the newest row');

reset role;
select extensions.is(
  (select fields from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'
    order by captured_at desc
    limit 1),
  '{"battery_pct": {"state": "ok", "value": 4}, "network_type": {"state": "ok", "value": "cellular"}}'::jsonb,
  'and the newest row is the one that was refreshed, with its latest fields');

select extensions.is(
  (select public.pd_battery_band((fields -> 'battery_pct' ->> 'value')::int, 5)
     from public.context_snapshots
    where device_id = 'f3000000-0000-0000-0000-000000000001'
    order by captured_at desc
    limit 1),
  0,
  'the latest row is still the low-battery one: a suppressed duplicate never loses the band');

-- The throttle is still the throttle: a row inside the floor is not written twice.
set local role authenticated;
select extensions.is(
  (public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok","value":50}}') ->> 'throttled'),
  'true',
  'the per-device floor still applies before coalescing');
reset role;

-- ---------------------------------------------------------------------------
-- §4 the burst aggregate: the new shape counts what the old one counted
-- ---------------------------------------------------------------------------
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at)
values
  ('f2000000-0000-0000-0000-000000000001', 'f3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '3 hours', now() - interval '3 hours',
   now() + interval '2 days'),
  ('f2000000-0000-0000-0000-000000000001', 'f3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '2 hours', now() - interval '2 hours',
   now() + interval '2 days'),
  ('f2000000-0000-0000-0000-000000000001', 'f3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '1 hours', now() - interval '1 hours',
   now() + interval '2 days'),
  -- an event of another type, one of them old, one of them inside the window
  ('f2000000-0000-0000-0000-000000000001', 'f3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'SCREEN_ON', now() - interval '1 hours', now() - interval '1 hours',
   now() + interval '2 days'),
  ('f2000000-0000-0000-0000-000000000001', 'f3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '30 hours', now() - interval '30 hours',
   now() + interval '2 days');

-- one of the guard switch-offs is offloaded: the archive half must be counted too
insert into public.archived_device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at, received_at,
  timezone, status, source, payload, prev_hash, entry_hash, retention_expires_at)
select d.id, d.family_id, d.device_id, d.event_id, d.event_type, d.observed_at, d.recorded_at,
       d.received_at, d.timezone, d.status, d.source, d.payload, d.prev_hash, d.entry_hash,
       d.retention_expires_at
from public.device_events d
where d.device_id = 'f3000000-0000-0000-0000-000000000001'
  and d.event_type = 'GUARD_DISABLED'
  and d.observed_at < now() - interval '2 hours 30 minutes';

delete from public.device_events d
where d.device_id = 'f3000000-0000-0000-0000-000000000001'
  and d.event_type = 'GUARD_DISABLED'
  and d.observed_at < now() - interval '2 hours 30 minutes'
  and exists (select 1 from public.archived_device_events a where a.id = d.id)
  -- the archive write guard refuses changes under an ordinary role; the rows are
  -- the fixture's own and the test runs as the owner
  ;

select extensions.is(
  (select count(*)::int from pg_temp.burst_old_shape(3) o
    full join pg_temp.burst_new_shape(3) n using (device_id)
   where o.device_id is distinct from n.device_id
      or o.events is distinct from n.events
      or o.first_at is distinct from n.first_at
      or o.last_at is distinct from n.last_at
      or o.local_date is distinct from n.local_date),
  0,
  'the indexed shape agrees with the join shape on devices, counts, times and local date');

select extensions.is(
  (select events from pg_temp.burst_new_shape(3)
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  (select events from pg_temp.burst_old_shape(3)
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  'including on the device whose evidence is split across the live table and the archive');

select extensions.is(
  (select events from pg_temp.burst_new_shape(3)
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  3,
  'three switch-offs in the window: the offloaded one counts, the thirty-hour-old one does not');

select extensions.is(
  (select count(*)::int from pg_temp.burst_new_shape(4)
    where device_id = 'f3000000-0000-0000-0000-000000000001'),
  0,
  'a threshold above the count raises nothing');

-- The job itself, end to end: the alert it writes carries the same evidence.
insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, install_id)
values ('f3000000-0000-0000-0000-000000000002', 'f2000000-0000-0000-0000-000000000001',
        null, 'Quiet phone', 'k-quiet', 'fp-quiet', 'active', 'install-quiet');

set local app.guard_burst_threshold = '3';
select extensions.ok(
  (public.job_explainable_alerts_v1() ->> 'bursts')::int >= 1,
  'the job raises the burst from the indexed shape');
reset app.guard_burst_threshold;

select extensions.is(
  (select (evidence ->> 'event_count')::int || '/' || jsonb_array_length(evidence_refs)::text
     from public.alerts
    where device_id = 'f3000000-0000-0000-0000-000000000001'
      and kind = 'GUARD_DISABLED_BURST'),
  '3/3',
  'and the alert says three events with three references behind it');

select extensions.ok(
  not exists (select 1 from public.alerts
               where device_id = 'f3000000-0000-0000-0000-000000000002'
                 and kind = 'GUARD_DISABLED_BURST'),
  'a phone with no switch-offs raises nothing');

-- ---------------------------------------------------------------------------
-- §5 the indexes exist as partial ones, on both halves
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from pg_indexes
    where schemaname = 'public'
      and indexname in ('device_events_guard_disabled_time_idx',
                        'archived_device_events_guard_disabled_time_idx')
      and indexdef like '%WHERE (event_type = ''GUARD_DISABLED''::text)%'),
  2,
  'both halves carry the partial (device_id, observed_at desc) index for the burst predicate');

select * from extensions.finish();

rollback;
