-- 55 — the event buffer is bounded: 2,000 rows per device, 2,000 events per hour
-- pgTAP: run with `supabase test db`
--
-- §13.20's measured ceiling depends on "2,000 buffered events per device". This file
-- proves the two limits that make that true, and — just as important — that the limits do
-- not reach the things they must never touch: blocked-app events and the audit log.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

-- ---------------------------------------------------------------------------
-- fixtures: a parent, a household, and three phones with different jobs here
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('a5000000-0000-0000-0000-000000000001'),
  ('a5000000-0000-0000-0000-000000000002');

insert into public.users (id, display_name) values
  ('a5000000-0000-0000-0000-000000000001', 'Parent'),
  ('a5000000-0000-0000-0000-000000000002', 'Ingest phone');

insert into public.families (id, name, created_by, timezone)
values ('c5000000-0000-0000-0000-000000000001', 'Buffer Family',
        'a5000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status)
values ('c5000000-0000-0000-0000-000000000001', 'a5000000-0000-0000-0000-000000000001',
        'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, timezone)
values
  -- the phone that talks to the ingest RPC
  ('d5000000-0000-0000-0000-000000000001', 'c5000000-0000-0000-0000-000000000001',
   'a5000000-0000-0000-0000-000000000002', 'Ingest phone', 'k', 'fp-55-ingest',
   'active', now() - interval '30 days', 'UTC'),
  -- the phone that is over the row budget
  ('d5000000-0000-0000-0000-000000000002', 'c5000000-0000-0000-0000-000000000001',
   null, 'Busy phone', 'k', 'fp-55-busy', 'active', now() - interval '30 days', 'UTC'),
  -- the phone with a blocked app
  ('d5000000-0000-0000-0000-000000000003', 'c5000000-0000-0000-0000-000000000001',
   null, 'Blocked-app phone', 'k', 'fp-55-blocked', 'active', now() - interval '30 days', 'UTC');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the rolling hourly budget
--
-- The budget is a setting so this can be proved with three rows rather than two
-- thousand. Three, not two thousand, is the same code path.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a5000000-0000-0000-0000-000000000002","role":"authenticated"}';
set local app.hourly_event_budget = '3';

select extensions.throws_ok(
  format(
    'select public.rpc_ingest_events_v1(%L::jsonb)',
    (select jsonb_agg(jsonb_build_object(
              'event_id', gen_random_uuid(),
              'event_type', 'APP_FOREGROUND_STARTED',
              'observed_at', now()))
       from generate_series(1, 4))),
  'PT429', 'RATE_LIMITED',
  'a batch larger than the whole hourly budget is refused before anything is stored');

select extensions.is(
  (public.rpc_ingest_events_v1(
     (select jsonb_agg(jsonb_build_object(
               'event_id', gen_random_uuid(),
               'event_type', 'APP_FOREGROUND_STARTED',
               'observed_at', now()))
        from generate_series(1, 2))) ->> 'accepted'),
  '2',
  'a batch inside the budget is accepted');

select extensions.throws_ok(
  format(
    'select public.rpc_ingest_events_v1(%L::jsonb)',
    (select jsonb_agg(jsonb_build_object(
              'event_id', gen_random_uuid(),
              'event_type', 'APP_FOREGROUND_STARTED',
              'observed_at', now()))
       from generate_series(1, 2))),
  'PT429', 'RATE_LIMITED',
  'the budget is rolling: the events already received this hour count against the next batch');

-- ---------------------------------------------------------------------------
-- the row budget
-- ---------------------------------------------------------------------------
reset role;

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at)
select 'c5000000-0000-0000-0000-000000000001',
       'd5000000-0000-0000-0000-000000000002',
       gen_random_uuid(),
       'APP_FOREGROUND_STARTED',
       now() - (i || ' minutes')::interval,
       now() - (i || ' minutes')::interval,
       now() + interval '7 days'
from generate_series(1, 5) as i;

select extensions.is(
  (public.job_offload_excess_v1(2, 100) ->> 'offloaded')::int >= 3,
  true,
  'the oldest rows past the buffer size are offloaded');

select extensions.is(
  (select count(*)::int from public.archived_device_events
    where device_id = 'd5000000-0000-0000-0000-000000000002'),
  3,
  'and they are in the archive, still readable, not destroyed');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'd5000000-0000-0000-0000-000000000002'),
  2,
  'the live buffer is left at the size the measurement assumed');

select extensions.is(
  (select bool_and(a.observed_at < b.oldest_live)
     from public.archived_device_events a,
          (select min(observed_at) as oldest_live from public.device_events
            where device_id = 'd5000000-0000-0000-0000-000000000002') b
    where a.device_id = 'd5000000-0000-0000-0000-000000000002'),
  true,
  'what was offloaded is older than everything kept: the newest rows are the ones that stay');

-- ---------------------------------------------------------------------------
-- blocked-app events are not part of the budget
--
-- §22.4: an app a parent blocked is retained deliberately, and the buffer is a bound on
-- ordinary capture. Trimming them would silently undo a rule the parent set.
-- ---------------------------------------------------------------------------
insert into public.app_capture_blocks (device_id, package_name, blocked_by)
values ('d5000000-0000-0000-0000-000000000003', 'com.example.blocked',
        'a5000000-0000-0000-0000-000000000001');

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  payload, retention_expires_at)
select 'c5000000-0000-0000-0000-000000000001',
       'd5000000-0000-0000-0000-000000000003',
       gen_random_uuid(),
       'APP_FOREGROUND_STARTED',
       now() - (i || ' minutes')::interval,
       now() - (i || ' minutes')::interval,
       jsonb_build_object('package_name', 'com.example.blocked'),
       now() + interval '7 days'
from generate_series(1, 3) as i;

select public.job_offload_excess_v1(1, 100);

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'd5000000-0000-0000-0000-000000000003'),
  3,
  'events for a blocked app stay put however far over the buffer the device is');

select extensions.is(
  (select count(*)::int from public.archived_device_events
    where device_id = 'd5000000-0000-0000-0000-000000000003'),
  0,
  'and none of them is moved to the archive either');

-- ---------------------------------------------------------------------------
-- the maintenance settings and the audit trail
-- ---------------------------------------------------------------------------
select extensions.ok(
  exists (
    select 1 from pg_class
    where oid = 'public.device_events'::regclass
      and 'autovacuum_vacuum_scale_factor=0.05' = any (reloptions)),
  'device_events vacuums on a small dead-row fraction instead of the 20% default');

select extensions.ok(
  (public.job_retention_v1() ? 'buffer_trimmed'),
  'retention reports the row-budget pass alongside the age sweep');

-- Take the count rather than assume an empty world: the claim is "the trim leaves the
-- audit trail alone", and that is only provable against rows that exist.
create temporary table audit_before on commit drop as
  select count(*)::int as n from public.audit_log;

select public.append_audit(
  'c5000000-0000-0000-0000-000000000001', 'system', null, 'BUFFER_TRIM_PROBE', null, null,
  '{}'::jsonb);
select public.job_offload_excess_v1(1, 100);

select extensions.is(
  (select count(*)::int from public.audit_log) - (select n from audit_before),
  1,
  'trimming events neither writes an audit row nor removes one');

select * from extensions.finish();

rollback;
