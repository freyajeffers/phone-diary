-- 37 — the phone reports what it can actually collect
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

-- ---------------------------------------------------------------------------
-- fixtures: two families, one device each
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777'),
  ('88888888-8888-8888-8888-888888888888');

insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent'),
  ('77777777-7777-7777-7777-777777777777', 'Other parent'),
  ('88888888-8888-8888-8888-888888888888', 'Device user');

insert into public.families (id, name, created_by) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Capability Family', '66666666-6666-6666-6666-666666666666'),
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'Other Family', '77777777-7777-7777-7777-777777777777');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666', 'owner', 'active'),
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', '77777777-7777-7777-7777-777777777777', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('eeeeeeee-0000-0000-0000-0000000000c1', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '88888888-8888-8888-8888-888888888888', 'Capability Device', 'k', 'fp-cap', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the device reports
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"88888888-8888-8888-8888-888888888888","role":"authenticated","device_id":"eeeeeeee-0000-0000-0000-0000000000c1"}';

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"location","state":"denied"},
     {"capability":"usage_access","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '2',
  'a phone reports two capabilities');

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"location","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '1',
  're-reporting one capability is accepted');

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"sms","state":"granted"},
     {"capability":"sms_metadata","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '2',
  'SMS and sms_metadata are accepted together');

reset role;
select extensions.is(
  (select count(*)::int from public.device_capabilities
    where device_id = 'eeeeeeee-0000-0000-0000-0000000000c1'
      and capability in ('location', 'usage_access')),
  2,
  'adding SMS capabilities leaves unrelated capability rows intact');

select extensions.is(
  (select count(*)::int from public.device_capabilities
    where device_id = 'eeeeeeee-0000-0000-0000-0000000000c1'
      and capability in ('sms', 'sms_metadata')),
  2,
  'both SMS capability rows are persisted');

select extensions.is(
  (select state from public.device_capabilities
    where device_id = 'eeeeeeee-0000-0000-0000-0000000000c1' and capability = 'location'),
  'granted',
  'the second report replaces the first rather than adding a row');

select extensions.is(
  (select count(*)::int from public.device_capabilities
    where device_id = 'eeeeeeee-0000-0000-0000-0000000000c1'),
  4,
  'the phone holds one row per capability');

-- ---------------------------------------------------------------------------
-- failures
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"88888888-8888-8888-8888-888888888888","role":"authenticated","device_id":"eeeeeeee-0000-0000-0000-0000000000c1"}';

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"telepathy","state":"granted"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an invented capability is refused, not stored as a row nothing can render');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"location","state":"probably"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an invented state is refused');

-- ---------------------------------------------------------------------------
-- the parent can read them, and only their own family's
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.device_capabilities
    where device_id = 'eeeeeeee-0000-0000-0000-0000000000c1'),
  4,
  'the parent sees all capability rows for their own phone');

select extensions.finish();
rollback;
