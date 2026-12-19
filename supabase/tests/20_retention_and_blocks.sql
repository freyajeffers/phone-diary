-- 20 — retention, capture blocks, and screen text as a policy category
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Capture Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000a1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Capture Device', 'k', 'fp-capture', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- retention is bounded, the default is the promise
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_set_retention_v1('dddddddd-0000-0000-0000-0000000000a1', 30) ->> 'days',
  '30',
  'a parent may choose 30 days');

select extensions.throws_ok(
  $$select public.rpc_set_retention_v1('dddddddd-0000-0000-0000-0000000000a1', 91)$$,
  'PT422',
  null,
  'ninety days is the ceiling');

select extensions.throws_ok(
  $$select public.rpc_set_retention_v1('dddddddd-0000-0000-0000-0000000000a1', 0)$$,
  'PT422',
  null,
  'zero days is not a retention policy');

-- ---------------------------------------------------------------------------
-- screen text is an ordinary category
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-0000000000a1',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["screen_text"]}}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy may require screen text like any other category');

-- ---------------------------------------------------------------------------
-- a block is retrospective as well as prospective
-- ---------------------------------------------------------------------------
reset role;

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000a1',
   gen_random_uuid(),'SCREEN_TEXT', now() - interval '5 minutes', now(),
   'screen_text', '{"package_name":"com.example.secret","label":"Secret","screen_text":"something private"}',
   now() + interval '7 days');

set local role authenticated;

-- KB-S0-1A3: no direct SELECT on the diary for the API role any more; the row is read as
-- the owner. What this checks is the consent trigger, not the policy.
reset role;

select extensions.is(
  (select payload ? 'screen_text'
   from public.device_events
   where device_id = 'dddddddd-0000-0000-0000-0000000000a1'
     and event_type = 'SCREEN_TEXT'
   order by received_at desc
   limit 1),
  false,
  'screen text is removed when the device has no screen-text consent');

set local role authenticated;

-- Blocking is forward-only. The first version deleted the app's history, which was
-- wrong twice: it is not what a block means, and deleting rows out of a hash-chained
-- table leaves the chain unverifiable.
select extensions.is(
  (public.rpc_block_app_v1('dddddddd-0000-0000-0000-0000000000a1', 'com.example.secret')) ->> 'deleted_events',
  '0',
  'blocking deletes nothing');

select extensions.is(
  (public.rpc_block_app_v1('dddddddd-0000-0000-0000-0000000000a1', 'com.example.secret')) ->> 'retained_events',
  '1',
  'what was already recorded is retained, and counted so the parent can see it');

select extensions.is(
  (public.rpc_capture_policy_v1('dddddddd-0000-0000-0000-0000000000a1') -> 'blocked') -> 0,
  to_jsonb('com.example.secret'::text),
  'the parent can read the block list back');

select extensions.is(
  jsonb_array_length(public.rpc_activity_v1('dddddddd-0000-0000-0000-0000000000a1', 10)),
  1,
  'the retained event is still in the diary, because a block is about the future');

-- ---------------------------------------------------------------------------
-- the device reads the same policy without arguments
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_my_capture_policy_v1() ->> 'retention_days',
  '30',
  'the child sees the retention the parent chose');

select * from extensions.finish();

rollback;
