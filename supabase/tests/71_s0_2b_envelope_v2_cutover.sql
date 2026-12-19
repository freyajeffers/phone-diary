-- 71 — Wave S0-2B: the fleet cutover that retires envelope_version = 1
-- pgTAP: run with `npx supabase test db`
--
-- The signer stops emitting v1 in this wave. The gate that makes that safe is
-- not in the signer: it is this schema. `fleet_envelope_v2_readiness()` says
-- whether every active phone advertises `envelope_v2`, and
-- `rpc_record_envelope_v2_cutover_v1()` refuses to record the cutover while it
-- does not — so a deploy cannot get ahead of the fleet without an error that
-- names the phones standing in the way.
--
-- Two properties are pinned here that a code review cannot check:
--   * an active phone with no capability row, or a denied one, blocks the gate
--     (and a revoked phone does not — it is not waiting for a policy);
--   * the record is append-only, and re-running the gate after the fleet
--     regresses is refused rather than treated as already-done.
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- The gate is a fleet-wide answer, so this file's fixtures are added to
-- whatever phones the database already holds. Every pre-existing active phone
-- is made capable first: the assertions below then describe the *delta* this
-- file introduces, which is the same property on an empty clean-room database
-- and on a seeded developer one.
insert into public.device_capabilities as c (device_id, capability, state, checked_at)
select d.id, 'envelope_v2', 'granted', now()
  from public.devices d
 where d.enrollment_state = 'active'
on conflict (device_id, capability)
do update set state = 'granted', checked_at = now();

-- ---------------------------------------------------------------------------
-- fixtures: one household and four phones — capable, never-reported, denied,
-- and revoked-but-capable (which must not count)
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('e5000000-0000-0000-0000-000000000001'),
  ('e5000000-0000-0000-0000-000000000002');

insert into public.users (id, display_name) values
  ('e5000000-0000-0000-0000-000000000001', 'Parent S0-2B'),
  ('e5000000-0000-0000-0000-000000000002', 'Phone S0-2B');

insert into public.families (id, name, created_by, timezone) values
  ('e6000000-0000-0000-0000-00000000000a', 'House S0-2B',
   'e5000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e6000000-0000-0000-0000-00000000000a', 'e5000000-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  -- never reported the capability: the older build the cutover has to wait for
  ('e7000000-0000-0000-0000-000000000001', 'e6000000-0000-0000-0000-00000000000a',
   'e5000000-0000-0000-0000-000000000002', 'Old build', 'key-old', 'fp-old', 'active'),
  -- reported it
  ('e7000000-0000-0000-0000-000000000002', 'e6000000-0000-0000-0000-00000000000a',
   null, 'New build', 'key-new', 'fp-new', 'active'),
  -- reported, but not as granted
  ('e7000000-0000-0000-0000-000000000003', 'e6000000-0000-0000-0000-00000000000a',
   null, 'Denied build', 'key-denied', 'fp-denied', 'active'),
  -- revoked: not waiting for a policy, so it must not hold the fleet back
  ('e7000000-0000-0000-0000-000000000004', 'e6000000-0000-0000-0000-00000000000a',
   null, 'Retired phone', 'key-gone', 'fp-gone', 'revoked');

insert into public.device_capabilities (device_id, capability, state) values
  ('e7000000-0000-0000-0000-000000000002', 'envelope_v2', 'granted'),
  ('e7000000-0000-0000-0000-000000000003', 'envelope_v2', 'denied'),
  ('e7000000-0000-0000-0000-000000000004', 'envelope_v2', 'granted');

-- The whole fleet as it stands before this file's blocked phones are fixed.
create function pg_temp.fleet() returns jsonb
language sql stable as $$select public.fleet_envelope_v2_readiness()$$;

create function pg_temp.blocked(p_fleet jsonb, p_device uuid) returns jsonb
language sql immutable as $$
  select coalesce(
    (select b from jsonb_array_elements(p_fleet -> 'blocked_devices') b
      where b ->> 'device_id' = p_device::text),
    '{}'::jsonb)
$$;

select extensions.plan(31);

-- ---------------------------------------------------------------------------
-- the shape of the gate
-- ---------------------------------------------------------------------------
select extensions.has_table(
  'public', 'fleet_cutover_events',
  'the cutover is recorded, because "v2 only" is a decision with a moment and a count');

select extensions.has_function(
  'public', 'fleet_envelope_v2_readiness',
  'and the readiness question has one answer');

select extensions.has_function(
  'public', 'rpc_record_envelope_v2_cutover_v1', array['text'],
  'written by one entry point that checks before it writes');

-- ---------------------------------------------------------------------------
-- the fleet as it stands: two of three active phones block the cutover
-- ---------------------------------------------------------------------------
select extensions.is(
  (pg_temp.fleet() ->> 'ready')::boolean, false,
  'a phone that never reported envelope_v2 blocks the cutover');

select extensions.is(
  (pg_temp.fleet() ->> 'active_devices')::int
    - (select count(*)::int from public.devices d
        where d.enrollment_state = 'active'
          and d.id not in ('e7000000-0000-0000-0000-000000000001',
                           'e7000000-0000-0000-0000-000000000002',
                           'e7000000-0000-0000-0000-000000000003')),
  3,
  'every active phone is counted, including the two that block it');

select extensions.is(
  (pg_temp.fleet() ->> 'capable_devices')::int
    - (select count(*)::int from public.devices d
        where d.enrollment_state = 'active'
          and d.id not in ('e7000000-0000-0000-0000-000000000001',
                           'e7000000-0000-0000-0000-000000000002',
                           'e7000000-0000-0000-0000-000000000003')),
  1,
  'and only the phone that reported the capability counts as able to verify v2');

select extensions.is(
  pg_temp.blocked(pg_temp.fleet(), 'e7000000-0000-0000-0000-000000000001') ->> 'state',
  'missing',
  'a phone with no capability row is blocked for the honest reason: it never said');

select extensions.is(
  pg_temp.blocked(pg_temp.fleet(), 'e7000000-0000-0000-0000-000000000003') ->> 'state',
  'denied',
  'and a phone that said no is blocked with the state it reported');

select extensions.ok(
  pg_temp.blocked(pg_temp.fleet(), 'e7000000-0000-0000-0000-000000000004') = '{}'::jsonb,
  'a revoked phone is not waiting for a policy, so it is not in the way');

select extensions.ok(
  pg_temp.blocked(pg_temp.fleet(), 'e7000000-0000-0000-0000-000000000002') = '{}'::jsonb,
  'a capable phone is not in the list either');

-- ---------------------------------------------------------------------------
-- the record cannot be written while the fleet is not ready
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_record_envelope_v2_cutover_v1('operator:pg-tap')$$,
  'PT409', 'CONFLICT_STATE',
  'the cutover is refused while an active phone cannot verify v2');

select extensions.throws_ok(
  $$select public.rpc_record_envelope_v2_cutover_v1('   ')$$,
  'PT400', 'VALIDATION_FAILED',
  'and an unattributed cutover is refused before the fleet is even consulted');

select extensions.is(
  (select count(*)::int from public.fleet_cutover_events where cutover = 'envelope_v2_only'),
  0,
  'nothing was recorded by either refusal');

-- ---------------------------------------------------------------------------
-- once every active phone reports the capability, the gate opens
-- ---------------------------------------------------------------------------
insert into public.device_capabilities as c (device_id, capability, state, checked_at)
values
  ('e7000000-0000-0000-0000-000000000001', 'envelope_v2', 'granted', now()),
  ('e7000000-0000-0000-0000-000000000003', 'envelope_v2', 'granted', now())
on conflict (device_id, capability)
do update set state = 'granted', checked_at = now();

select extensions.is(
  (pg_temp.fleet() ->> 'ready')::boolean, true,
  'the fleet is ready when every active phone advertises envelope_v2');

select extensions.is(
  jsonb_array_length(pg_temp.fleet() -> 'blocked_devices'), 0,
  'and the blocked list is empty');

create function pg_temp.cutover() returns jsonb
language sql volatile as $$
  select public.rpc_record_envelope_v2_cutover_v1('operator:pg-tap')
$$;

select extensions.is(
  pg_temp.cutover() ->> 'cutover', 'envelope_v2_only',
  'the cutover is recorded by name');

select extensions.is(
  (pg_temp.cutover() ->> 'active_devices')::int,
  (pg_temp.fleet() ->> 'active_devices')::int,
  'with the active fleet count the gate was decided on');

select extensions.is(
  (pg_temp.cutover() ->> 'capable_devices')::int,
  (pg_temp.fleet() ->> 'capable_devices')::int,
  'and the capable count beside it');

select extensions.is(
  pg_temp.cutover() ->> 'recorded_by', 'operator:pg-tap',
  'attributed to whoever ran the gate');

select extensions.ok(
  (pg_temp.cutover() ->> 'recorded_at')::timestamptz <= now(),
  'recorded at a real instant, not a future promise');

select extensions.is(
  (select count(*)::int from public.fleet_cutover_events where cutover = 'envelope_v2_only'),
  1,
  'one row, because the cutover happened once');

-- A second call is the same fact, not a second one — and it re-runs the gate,
-- so a fleet that regressed cannot hide behind the first record.
select extensions.is(
  (select count(*)::int from public.fleet_cutover_events where cutover = 'envelope_v2_only'),
  1,
  're-running the gate does not duplicate the record');

-- ---------------------------------------------------------------------------
-- append-only, and a regression still closes the gate
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$update public.fleet_cutover_events set recorded_by = 'someone-else'
     where cutover = 'envelope_v2_only'$$,
  'PT403', 'APPEND_ONLY',
  'a recorded cutover cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.fleet_cutover_events where cutover = 'envelope_v2_only'$$,
  'PT403', 'APPEND_ONLY',
  'or deleted');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('e7000000-0000-0000-0000-000000000005', 'e6000000-0000-0000-0000-00000000000a',
        null, 'Late arrival', 'key-late', 'fp-late', 'active');

select extensions.is(
  (pg_temp.fleet() ->> 'ready')::boolean, false,
  'a phone enrolled after the cutover without the capability is a regression, not a rounding error');

select extensions.throws_ok(
  $$select public.rpc_record_envelope_v2_cutover_v1('operator:pg-tap')$$,
  'PT409', 'CONFLICT_STATE',
  'and the gate refuses to re-confirm itself over it');

-- ---------------------------------------------------------------------------
-- the fleet answer is not something a family session may ask for
-- ---------------------------------------------------------------------------
select extensions.is(
  has_function_privilege('authenticated', 'public.fleet_envelope_v2_readiness()', 'EXECUTE'),
  false,
  'no parent session can read another household‘s device list through the gate');

select extensions.is(
  has_function_privilege('authenticated',
    'public.rpc_record_envelope_v2_cutover_v1(text)', 'EXECUTE'),
  false,
  'and none can record a cutover');

select extensions.is(
  has_table_privilege('authenticated', 'public.fleet_cutover_events', 'SELECT'),
  false,
  'the record itself is operator-only');

select extensions.is(
  has_function_privilege('service_role', 'public.fleet_envelope_v2_readiness()', 'EXECUTE'),
  true,
  'the operator role the migration runs as can ask, which is what makes the gate usable');

select extensions.is(
  (select count(*)::int from pg_proc p
     join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.proname = 'rpc_record_envelope_v2_cutover_v1'
      and p.prosecdef),
  1,
  'the recorder is security definer, so the operator needs no table grants of its own');

select * from extensions.finish();

rollback;
