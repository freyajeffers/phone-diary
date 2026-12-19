-- 12 — time requests: a child can ask, a parent can answer
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Other parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Request Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000021', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Request Device', 'k', 'fp-req', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the device asks
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_request_time_v1('com.android.settings', 15, 'one more video') ->> 'state',
  'pending',
  'a device can ask for more time');

select extensions.throws_ok(
  $$select public.rpc_request_time_v1('com.android.settings', 15, 'again')$$,
  'PT409',
  null,
  'a second request for the same app is refused while one is pending');

select extensions.throws_ok(
  $$select public.rpc_request_time_v1('com.android.settings', 900, null)$$,
  'PT400',
  null,
  'an unbounded request is refused');

select extensions.throws_ok(
  $$select public.rpc_request_time_v1('', 15, null)$$,
  'PT400',
  null,
  'a request without an app is refused');

-- ---------------------------------------------------------------------------
-- the parent answers
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1(
      (select id from public.time_requests where device_id='dddddddd-0000-0000-0000-000000000021'), true, null)$$,
  'PT404',
  null,
  'a parent from another family cannot answer, and is not told the request exists');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_resolve_time_request_v1(
    (select id from public.time_requests where device_id='dddddddd-0000-0000-0000-000000000021'),
    true, 30) ->> 'state',
  'approved',
  'the parent approves, granting a different number of minutes than asked');

select extensions.is(
  (select kind from public.commands where device_id='dddddddd-0000-0000-0000-000000000021'
     order by issued_at desc limit 1),
  'bonus_time',
  'approval becomes a bonus_time command the device can act on');

select extensions.is(
  (select payload ->> 'minutes' from public.commands
    where device_id='dddddddd-0000-0000-0000-000000000021' order by issued_at desc limit 1),
  '30',
  'the granted minutes, not the requested ones, are what the device is told');

select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1(
      (select id from public.time_requests where device_id='dddddddd-0000-0000-0000-000000000021'), true, null)$$,
  'PT409',
  null,
  'an answered request cannot be answered again');

-- the device can ask again once the first is resolved
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_request_time_v1('com.android.settings', 10, null) ->> 'state',
  'pending',
  'a resolved request frees the app for a new ask');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_resolve_time_request_v1(
    (select id from public.time_requests where device_id='dddddddd-0000-0000-0000-000000000021'
       and state='pending'), false, null) ->> 'state',
  'denied',
  'the parent can refuse');

select * from extensions.finish();

rollback;
