-- 31 — reset_device: a parent can wipe a phone and return it to setup
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Outsider'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Reset Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000131', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Reset Device', 'k', 'fp-reset', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_issue_command_v1('dddddddd-0000-0000-0000-000000000131', 'reset_device')) ->> 'state',
  'queued',
  'a parent can queue a reset');

select extensions.is(
  (select kind from public.commands
   where device_id = 'dddddddd-0000-0000-0000-000000000131'
   order by issued_at desc limit 1),
  'reset_device',
  'the command is recorded under its own kind');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('dddddddd-0000-0000-0000-000000000131', 'reset_device')$$,
  'PT404',
  null,
  'another family cannot wipe this phone');

set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_fetch_commands_v1()) -> 0 ->> 'kind',
  'reset_device',
  'the phone receives it on its next check-in');

select extensions.is(
  (select count(*) from public.commands
   where device_id = 'dddddddd-0000-0000-0000-000000000131' and kind = 'reset_device'),
  1::bigint,
  'exactly one reset was queued');

select * from extensions.finish();

rollback;
