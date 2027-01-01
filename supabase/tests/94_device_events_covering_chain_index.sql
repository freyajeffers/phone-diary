-- 94 — covering composite index on device_events for ingest chain & budget queries
-- pgTAP: run with `npx supabase test db` or `./tools/migrate/run.sh`
--
-- Verifies that `device_events_device_received_chain_idx` exists with the
-- expected key + INCLUDE columns, is chosen by the planner (Index Only Scan or
-- Index Scan, zero Seq Scan) for both `chain_device_events()` and the 1-hour
-- budget count in `ingest_events_for_device()` at 2,000 retained rows, and
-- preserves `verify_device_chain()` integrity across batched + duplicate ingest.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

-- ---------------------------------------------------------------------------
-- 1. Index catalog contract
-- ---------------------------------------------------------------------------
select extensions.ok(
  to_regclass('public.device_events_device_received_chain_idx') is not null,
  'device_events_device_received_chain_idx exists');

select extensions.ok(
  position(
    '(device_id, received_at desc, event_id desc) include (entry_hash)'
    in lower(coalesce(
      pg_get_indexdef(to_regclass('public.device_events_device_received_chain_idx')),
      ''
    ))
  ) > 0,
  'index covers (device_id, received_at DESC, event_id DESC) INCLUDE (entry_hash)');

-- ---------------------------------------------------------------------------
-- 2. Fixtures: two devices, 2,000 retained rows each (4,000 rows total)
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('94000000-0000-0000-0000-000000000001'),
  ('94000000-0000-0000-0000-000000000002'),
  ('94000000-0000-0000-0000-000000000003');

insert into public.users (id, display_name) values
  ('94000000-0000-0000-0000-000000000001', 'Parent 94'),
  ('94000000-0000-0000-0000-000000000002', 'Device 94A'),
  ('94000000-0000-0000-0000-000000000003', 'Device 94B');

insert into public.families (id, name, created_by) values
  ('94100000-0000-0000-0000-000000000001', 'Family 94',
   '94000000-0000-0000-0000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('94100000-0000-0000-0000-000000000001',
   '94000000-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('94200000-0000-0000-0000-000000000001', '94100000-0000-0000-0000-000000000001',
   '94000000-0000-0000-0000-000000000002', 'Device 94A', 'key-94a', 'fp-94a', 'active'),
  ('94200000-0000-0000-0000-000000000002', '94100000-0000-0000-0000-000000000001',
   '94000000-0000-0000-0000-000000000003', 'Device 94B', 'key-94b', 'fp-94b', 'active');

-- Populate 2,000 retained events for Device 94A in strictly ascending received_at
-- order (1,950 older than 1 hour, 50 within the last hour) so the BEFORE INSERT
-- trigger builds a valid hash chain and leaves ample hourly budget for ingest tests.
insert into public.device_events (
  family_id, device_id, event_id, event_type,
  observed_at, recorded_at, received_at, payload, retention_expires_at
)
select
  '94100000-0000-0000-0000-000000000001'::uuid,
  '94200000-0000-0000-0000-000000000001'::uuid,
  gen_random_uuid(),
  'HEARTBEAT_COMPLETED',
  ts,
  ts,
  ts,
  jsonb_build_object('seq', g),
  now() + interval '72 hours'
from generate_series(1, 2000) as g
cross join lateral (
  select case
    when g <= 1950 then now() - interval '70 hours' + (g * interval '2 minutes')
    else now() - interval '55 minutes' + ((g - 1950) * interval '1 minute')
  end as ts
) t
order by g asc;

-- Populate 2,000 retained events for Device 94B so per-device selectivity is realistic.
insert into public.device_events (
  family_id, device_id, event_id, event_type,
  observed_at, recorded_at, received_at, payload, retention_expires_at
)
select
  '94100000-0000-0000-0000-000000000001'::uuid,
  '94200000-0000-0000-0000-000000000002'::uuid,
  gen_random_uuid(),
  'HEARTBEAT_COMPLETED',
  now() - interval '70 hours' + (g * interval '2 minutes'),
  now() - interval '70 hours' + (g * interval '2 minutes'),
  now() - interval '70 hours' + (g * interval '2 minutes'),
  jsonb_build_object('seq', g),
  now() + interval '72 hours'
from generate_series(1, 2000) as g
order by g asc;

analyze public.device_events;

-- ---------------------------------------------------------------------------
-- 3. Planner verification: both ingest queries must use the covering index
-- ---------------------------------------------------------------------------
create function pg_temp.explain_json(p_sql text)
returns jsonb
language plpgsql
as $$
declare
  v_plan jsonb;
begin
  execute 'explain (format json) ' || p_sql into v_plan;
  return v_plan;
end;
$$;

create temporary table plan_checks as
select
  pg_temp.explain_json($q$
    select entry_hash
    from public.device_events
    where device_id = '94200000-0000-0000-0000-000000000001'::uuid
    order by received_at desc, event_id desc
    limit 1
  $q$)::text as chain_plan,
  pg_temp.explain_json($q$
    select count(*)
    from public.device_events
    where device_id = '94200000-0000-0000-0000-000000000001'::uuid
      and received_at > now() - interval '1 hour'
  $q$)::text as budget_plan;

select extensions.ok(
  (select chain_plan like '%"Index Name": "device_events_device_received_chain_idx"%'
   from plan_checks),
  'chain_device_events() lookup uses device_events_device_received_chain_idx');

select extensions.ok(
  (select chain_plan like '%"Node Type": "Index Only Scan"%'
       or chain_plan like '%"Node Type": "Index Scan"%'
   from plan_checks),
  'chain_device_events() lookup uses an Index Only Scan or Index Scan');

select extensions.ok(
  (select chain_plan not like '%"Node Type": "Seq Scan"%'
   from plan_checks),
  'chain_device_events() lookup performs zero Seq Scan on device_events');

select extensions.ok(
  (select budget_plan like '%"Index Name": "device_events_device_received_chain_idx"%'
   from plan_checks),
  'ingest hourly budget count uses device_events_device_received_chain_idx');

select extensions.ok(
  (select budget_plan like '%"Node Type": "Index Only Scan"%'
       or budget_plan like '%"Node Type": "Index Scan"%'
   from plan_checks),
  'ingest hourly budget count uses an Index Only Scan or Index Scan');

select extensions.ok(
  (select budget_plan not like '%"Node Type": "Seq Scan"%'
   from plan_checks),
  'ingest hourly budget count performs zero Seq Scan on device_events');

-- ---------------------------------------------------------------------------
-- 4. Functional ingest + duplicate handling + hash-chain integrity
-- ---------------------------------------------------------------------------
grant usage on schema extensions to authenticated;

set local role authenticated;
set local request.jwt.claims = '{"sub":"94000000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
    jsonb_build_object('event_id', '94300000-0000-0000-0000-000000000001', 'event_type', 'SCREEN_ON', 'observed_at', now() - interval '30 seconds', 'payload', '{}'::jsonb),
    jsonb_build_object('event_id', '94300000-0000-0000-0000-000000000002', 'event_type', 'SCREEN_OFF', 'observed_at', now() - interval '20 seconds', 'payload', '{}'::jsonb),
    jsonb_build_object('event_id', '94300000-0000-0000-0000-000000000003', 'event_type', 'HEARTBEAT_COMPLETED', 'observed_at', now() - interval '10 seconds', 'payload', '{}'::jsonb)
  ))) ->> 'accepted',
  '3',
  'new batch of 3 events is accepted on top of 2,000 retained rows');

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
    jsonb_build_object('event_id', '94300000-0000-0000-0000-000000000001', 'event_type', 'SCREEN_ON', 'observed_at', now() - interval '30 seconds', 'payload', '{}'::jsonb)
  ))) ->> 'accepted',
  '0',
  'replaying an event_id remains a silent no-op via ON CONFLICT DO NOTHING');

reset role;

select extensions.is(
  (public.verify_device_chain('94200000-0000-0000-0000-000000000001')) ->> 'broken',
  '0',
  'verify_device_chain() reports zero breaks across all 2,003 chained events');

select extensions.is(
  (public.verify_device_chain('94200000-0000-0000-0000-000000000001')) ->> 'entries',
  '2003',
  'verify_device_chain() accounts for all 2,003 retained + newly ingested events');

select * from extensions.finish();
rollback;
