-- 94 — Device chain-head cache (`devices.last_entry_hash`) and narrow
--      `(device_id, received_at DESC)` index (`device_events_device_received_idx`).
--
-- Verifies:
--   1. Schema & security invariants (nullable column, excluded from authenticated
--      SELECT, narrow index definition, SECURITY DEFINER + search_path,
--      service_role-only EXECUTE, ENABLE ALWAYS trigger, consent-before-chain order).
--   2. Empty-device genesis hash (`repeat('0', 64)`), normal multi-row batches,
--      duplicate `ON CONFLICT DO NOTHING` retries (pure duplicate, mixed batch,
--      and intra-batch duplicate), and post-retention-offload continuity.
--   3. `EXPLAIN (ANALYZE, BUFFERS)` plan for the 1-hour budget `COUNT(*)` query
--      uses `device_events_device_received_idx`.
-- pgTAP: run with `supabase test db` or `tools/migrate/run.sh`.

begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;

select extensions.plan(23);

-- ---------------------------------------------------------------------------
-- 1. Schema, privilege, function, and trigger invariants
-- ---------------------------------------------------------------------------
select extensions.is(
  (select is_nullable
   from information_schema.columns
   where table_schema = 'public'
     and table_name = 'devices'
     and column_name = 'last_entry_hash'),
  'YES',
  'public.devices.last_entry_hash exists and is nullable (expand-safe)');

select extensions.ok(
  not has_column_privilege('authenticated', 'public.devices', 'last_entry_hash', 'SELECT'),
  'authenticated cannot select public.devices.last_entry_hash');

select extensions.ok(
  (select pg_get_indexdef(c.oid) like '%(device_id, received_at DESC)%'
   from pg_class c
   join pg_namespace n on n.oid = c.relnamespace
   where n.nspname = 'public'
     and c.relname = 'device_events_device_received_idx'),
  'device_events_device_received_idx is defined on (device_id, received_at DESC)');

select extensions.ok(
  (select p.prosecdef
          and coalesce(array_to_string(p.proconfig, ','), '') like 'search_path=pg_catalog, public%'
   from pg_proc p
   join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname = 'chain_device_events'),
  'chain_device_events() preserves SECURITY DEFINER and search_path = pg_catalog, public');

select extensions.ok(
  (select not has_function_privilege('public', p.oid, 'execute')
          and not has_function_privilege('anon', p.oid, 'execute')
          and not has_function_privilege('authenticated', p.oid, 'execute')
          and has_function_privilege('service_role', p.oid, 'execute')
   from pg_proc p
   join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname = 'chain_device_events'),
  'chain_device_events() execute is restricted to service_role');

select extensions.is(
  (select t.tgenabled::text
   from pg_trigger t
   where t.tgrelid = 'public.device_events'::regclass
     and t.tgname = 'device_events_chain'),
  'A',
  'device_events_chain trigger remains ENABLE ALWAYS');

select extensions.ok(
  exists (
    select 1 from pg_trigger
    where tgrelid = 'public.device_events'::regclass
      and tgname = 'device_events_apply_consent'
  ) and ('device_events_apply_consent' < 'device_events_chain'),
  'device_events_apply_consent continues to sort before device_events_chain');

-- ---------------------------------------------------------------------------
-- Fixtures: one family, one parent, two devices (for planner selectivity)
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('94000000-0000-4000-8000-000000000001'),
  ('94000000-0000-4000-8000-000000000002'),
  ('94000000-0000-4000-8000-000000000003');

insert into public.users (id, display_name) values
  ('94000000-0000-4000-8000-000000000001', 'Chain Cache Owner'),
  ('94000000-0000-4000-8000-000000000002', 'Chain Cache Device 1'),
  ('94000000-0000-4000-8000-000000000003', 'Chain Cache Device 2');

insert into public.families (id, name, created_by) values
  ('94100000-0000-4000-8000-000000000001', 'Chain Cache Family',
   '94000000-0000-4000-8000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('94100000-0000-4000-8000-000000000001', '94000000-0000-4000-8000-000000000001',
   'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('94200000-0000-4000-8000-000000000001', '94100000-0000-4000-8000-000000000001',
   '94000000-0000-4000-8000-000000000002', 'Chain Phone 1', 'key-94-1', 'fp-94-1', 'active'),
  ('94200000-0000-4000-8000-000000000002', '94100000-0000-4000-8000-000000000001',
   '94000000-0000-4000-8000-000000000003', 'Chain Phone 2', 'key-94-2', 'fp-94-2', 'active');

-- ---------------------------------------------------------------------------
-- 2. Empty-device genesis hash
-- ---------------------------------------------------------------------------
select extensions.is(
  (select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001'),
  null,
  'a newly enrolled device starts with last_entry_hash = NULL');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object(
       'event_id', '94300000-0000-4000-8000-000000000001',
       'event_type', 'SCREEN_ON',
       'observed_at', now() - interval '10 minutes',
       'payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '1',
  'first event on an empty device is accepted');

reset role;

select extensions.is(
  (select prev_hash from public.device_events
   where device_id = '94200000-0000-4000-8000-000000000001'
     and event_id = '94300000-0000-4000-8000-000000000001'),
  repeat('0', 64),
  'first event on an empty device receives the 64-zero genesis prev_hash');

select extensions.is(
  (select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001'),
  (select entry_hash from public.device_events
   where device_id = '94200000-0000-4000-8000-000000000001'
     and event_id = '94300000-0000-4000-8000-000000000001'),
  'devices.last_entry_hash advances to the first event entry_hash');

-- ---------------------------------------------------------------------------
-- 3. Normal multi-row batch
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000002', 'event_type', 'APP_FOREGROUND_STARTED', 'observed_at', now() - interval '9 minutes', 'payload', jsonb_build_object('package_name', 'com.example.a')),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000003', 'event_type', 'APP_FOREGROUND_ENDED',   'observed_at', now() - interval '8 minutes', 'payload', jsonb_build_object('package_name', 'com.example.a')),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000004', 'event_type', 'SCREEN_OFF',             'observed_at', now() - interval '7 minutes', 'payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '3',
  'multi-row batch accepts all three new events');

reset role;

select extensions.is(
  (select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001'),
  (select entry_hash from public.device_events
   where device_id = '94200000-0000-4000-8000-000000000001'
     and event_id = '94300000-0000-4000-8000-000000000004'),
  'devices.last_entry_hash tracks the final event of the multi-row batch');

select extensions.is(
  (public.verify_device_chain('94200000-0000-4000-8000-000000000001')) ->> 'broken',
  '0',
  'verify_device_chain reports zero breaks after multi-row batch');

-- Capture head hash before duplicate retries
create temp table head_before_retry as
select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001';

-- ---------------------------------------------------------------------------
-- 4. Duplicate ON CONFLICT DO NOTHING retries (pure, mixed, and intra-batch)
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000002', 'event_type', 'APP_FOREGROUND_STARTED', 'observed_at', now() - interval '9 minutes', 'payload', jsonb_build_object('package_name', 'com.example.a')),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000004', 'event_type', 'SCREEN_OFF',             'observed_at', now() - interval '7 minutes', 'payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '0',
  'pure duplicate retry batch accepts 0 events');

reset role;

select extensions.is(
  (select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001'),
  (select last_entry_hash from head_before_retry),
  'pure duplicate retry leaves devices.last_entry_hash unchanged');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000003', 'event_type', 'APP_FOREGROUND_ENDED',   'observed_at', now() - interval '8 minutes', 'payload', jsonb_build_object('package_name', 'com.example.a')),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000005', 'event_type', 'SCREEN_ON',              'observed_at', now() - interval '6 minutes', 'payload', '{}'::jsonb),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000004', 'event_type', 'SCREEN_OFF',             'observed_at', now() - interval '7 minutes', 'payload', '{}'::jsonb),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000006', 'event_type', 'HEARTBEAT_COMPLETED',    'observed_at', now() - interval '5 minutes', 'payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '2',
  'mixed retry batch accepts only the two new events');

reset role;

select extensions.is(
  (select last_entry_hash from public.devices where id = '94200000-0000-4000-8000-000000000001'),
  (select entry_hash from public.device_events
   where device_id = '94200000-0000-4000-8000-000000000001'
     and event_id = '94300000-0000-4000-8000-000000000006'),
  'devices.last_entry_hash equals the latest new event after mixed duplicate batch');

select extensions.is(
  (public.verify_device_chain('94200000-0000-4000-8000-000000000001')) ->> 'broken',
  '0',
  'verify_device_chain reports zero breaks after mixed duplicate and new batch');

-- Intra-batch duplicate: same new event_id repeated twice in one batch followed by another new event
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000007', 'event_type', 'SCREEN_ON',  'observed_at', now() - interval '4 minutes', 'payload', '{}'::jsonb),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000007', 'event_type', 'SCREEN_ON',  'observed_at', now() - interval '4 minutes', 'payload', '{}'::jsonb),
     jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000008', 'event_type', 'SCREEN_OFF', 'observed_at', now() - interval '3 minutes', 'payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '2',
  'intra-batch duplicate accepts each distinct event_id once');

reset role;

select extensions.is(
  (public.verify_device_chain('94200000-0000-4000-8000-000000000001')) ->> 'broken',
  '0',
  'verify_device_chain reports zero breaks after intra-batch duplicate');

-- ---------------------------------------------------------------------------
-- 5. Retention offload continuity
-- ---------------------------------------------------------------------------
delete from public.device_events
where device_id = '94200000-0000-4000-8000-000000000001'
  and event_id in (
    '94300000-0000-4000-8000-000000000001',
    '94300000-0000-4000-8000-000000000002'
  );

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

select public.rpc_ingest_events_v1(jsonb_build_array(
  jsonb_build_object('event_id', '94300000-0000-4000-8000-000000000009', 'event_type', 'HEARTBEAT_COMPLETED', 'observed_at', now() - interval '2 minutes', 'payload', '{}'::jsonb)
)) into temp table post_offload_res;

reset role;

select extensions.is(
  (public.verify_device_chain('94200000-0000-4000-8000-000000000001')) ->> 'broken',
  '0',
  'verify_device_chain reports zero breaks after retention offload and subsequent insert');

-- ---------------------------------------------------------------------------
-- 6. EXPLAIN (ANALYZE, BUFFERS) verification for 1-hour budget count query
-- ---------------------------------------------------------------------------
-- Seed 1,000 older events across device 2 so the planner chooses the narrow
-- (device_id, received_at DESC) index over a sequential scan.
insert into public.device_events (
  family_id, device_id, event_id, event_type, schema_version,
  observed_at, recorded_at, received_at, payload, retention_expires_at
)
select
  '94100000-0000-4000-8000-000000000001',
  '94200000-0000-4000-8000-000000000002',
  ('94400000-0000-4000-8000-' || lpad(g::text, 12, '0'))::uuid,
  'SCREEN_ON', 1,
  now() - interval '3 hours' - (g || ' seconds')::interval,
  now() - interval '3 hours' - (g || ' seconds')::interval,
  now() - interval '3 hours' - (g || ' seconds')::interval,
  '{}'::jsonb,
  now() + interval '72 hours'
from generate_series(1, 1000) g;

analyze public.device_events;

create or replace function pg_temp.budget_query_plan(p_device uuid)
returns jsonb
language plpgsql
as $$
declare
  v_plan jsonb;
begin
  execute format(
    $q$
      explain (analyze, buffers, format json)
      select count(*)
      from public.device_events
      where device_id = %L::uuid
        and received_at > now() - interval '1 hour'
    $q$,
    p_device
  ) into v_plan;
  return v_plan;
end;
$$;

select extensions.ok(
  pg_temp.budget_query_plan('94200000-0000-4000-8000-000000000002')::text
    like '%device_events_device_received_idx%',
  'EXPLAIN (ANALYZE, BUFFERS) for the 1-hour budget count uses device_events_device_received_idx');

select * from extensions.finish();

rollback;
