-- Manual sync request: parent-visible, idempotent wake over the existing policy_refresh command.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

insert into auth.users (id) values
  ('aaaaaaaa-0000-0000-0000-000000000001'),
  ('aaaaaaaa-0000-0000-0000-000000000002'),
  ('aaaaaaaa-0000-0000-0000-000000000003'),
  ('bbbbbbbb-0000-0000-0000-000000000001');

insert into public.users (id, display_name) values
  ('aaaaaaaa-0000-0000-0000-000000000001', 'Manual sync owner'),
  ('aaaaaaaa-0000-0000-0000-000000000002', 'Manual sync child'),
  ('aaaaaaaa-0000-0000-0000-000000000003', 'Manual sync outsider'),
  ('bbbbbbbb-0000-0000-0000-000000000001', 'Manual sync other owner');

insert into public.families (id, name, created_by) values
  ('cccccccc-0000-0000-0000-000000000001', 'Manual sync family', 'aaaaaaaa-0000-0000-0000-000000000001'),
  ('cccccccc-0000-0000-0000-000000000002', 'Other family', 'bbbbbbbb-0000-0000-0000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-0000-0000-0000-000000000001', 'aaaaaaaa-0000-0000-0000-000000000001', 'owner', 'active'),
  ('cccccccc-0000-0000-0000-000000000001', 'aaaaaaaa-0000-0000-0000-000000000002', 'viewer', 'active'),
  ('cccccccc-0000-0000-0000-000000000002', 'bbbbbbbb-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-0000-0000-0000-000000000001', 'cccccccc-0000-0000-0000-000000000001',
   'aaaaaaaa-0000-0000-0000-000000000002', 'Manual sync phone', 'manual-key', 'manual-fp', 'active'),
  ('dddddddd-0000-0000-0000-000000000002', 'cccccccc-0000-0000-0000-000000000002',
   'bbbbbbbb-0000-0000-0000-000000000001', 'Other phone', 'other-key', 'other-fp', 'active');

set local role authenticated;
set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000001') ->> 'state',
  'queued',
  'an owner can request a sync');

select extensions.is(
  (public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000001') ->> 'deduplicated')::boolean,
  true,
  'a repeated request is deduplicated');

select extensions.is(
  (select count(*) from public.commands
   where device_id = 'dddddddd-0000-0000-0000-000000000001'
     and kind = 'policy_refresh' and state in ('queued', 'delivered')),
  1::bigint,
  'deduplication leaves one live wake command');

select extensions.is(
  (select payload from public.commands
   where device_id = 'dddddddd-0000-0000-0000-000000000001'
     and kind = 'policy_refresh' and state = 'queued'
   order by issued_at desc limit 1),
  '{}'::jsonb,
  'the wake command carries no child data');

select extensions.ok(
  (select expires_at > now() and expires_at <= now() + interval '6 minutes'
   from public.commands
   where device_id = 'dddddddd-0000-0000-0000-000000000001'
     and kind = 'policy_refresh' and state = 'queued'
   order by issued_at desc limit 1),
  'the wake command has a short expiry');

set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';
select extensions.throws_ok(
  $$select public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000001')$$,
  'PT403',
  null,
  'the child cannot request a parent sync');

set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000001')$$,
  'PT404',
  null,
  'an outsider cannot request a sync and is not told the device exists');

set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000002')$$,
  'PT404',
  null,
  'a parent cannot target another family and is not told the device exists');

set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';
select extensions.is(
  jsonb_array_length(public.rpc_fetch_commands_v1()),
  1,
  'the enrolled device receives the wake command');

select extensions.is(
  public.rpc_ack_command_v1(
    (select id from public.commands
     where device_id = 'dddddddd-0000-0000-0000-000000000001'
       and kind = 'policy_refresh' order by issued_at desc limit 1),
    'applied', null
  ) ->> 'state',
  'applied',
  'the device can acknowledge the wake command');

set local request.jwt.claims = '{"sub":"aaaaaaaa-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_request_sync_v1('dddddddd-0000-0000-0000-000000000001') ->> 'deduplicated')::boolean,
  false,
  'a new request is allowed after the previous wake was applied');

select * from extensions.finish();
rollback;
