-- 51 — revoked devices cannot receive new commands or push wake-ups
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(7);

insert into auth.users (id) values
  ('b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1'),
  ('b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2'),
  ('b3b3b3b3-b3b3-b3b3-b3b3-b3b3b3b3b3b3');
insert into public.users (id, display_name) values
  ('b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1', 'Command parent'),
  ('b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2', 'Revoked device'),
  ('b3b3b3b3-b3b3-b3b3-b3b3-b3b3b3b3b3b3', 'Active device');
insert into public.families (id, name, created_by)
values ('b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4', 'Command family',
        'b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1');
insert into public.family_memberships (family_id, user_id, role, status)
values ('b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
        'b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1', 'owner', 'active');
insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5',
   'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
   'b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2',
   'Revoked device', 'key-revoked', 'fp-revoked', 'revoked'),
  ('b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6',
   'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
   'b3b3b3b3-b3b3-b3b3-b3b3-b3b3b3b3b3b3',
   'Active device', 'key-active', 'fp-active', 'active');
insert into public.push_endpoints (device_id, family_id, distributor, endpoint, auth_secret)
values
  ('b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5',
   'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4', 'ntfy',
   'https://ntfy.sh/revoked-device', 'revoked-secret'),
  ('b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6',
   'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4', 'ntfy',
   'https://ntfy.sh/active-device', 'active-secret');
insert into public.commands (family_id, device_id, kind, expires_at, state)
values
  ('b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
   'b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5', 'check_update', now() + interval '1 hour', 'queued'),
  ('b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
   'b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6', 'check_update', now() + interval '1 hour', 'queued');
insert into public.time_requests (id, family_id, device_id, package_name, minutes_requested, note)
values ('b7b7b7b7-b7b7-b7b7-b7b7-b7b7b7b7b7b7',
        'b4b4b4b4-b4b4-b4b4-b4b4-b4b4b4b4b4b4',
        'b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5', 'com.example.video', 15, 'one more');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1(
    'b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5', 'check_update', '{}'::jsonb, 600)$$,
  'PT409', 'CONFLICT_STATE',
  'the portal cannot issue a command to a revoked device');

select extensions.is(
  (public.rpc_issue_command_v1(
    'b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6', 'check_update', '{}'::jsonb, 600))->>'state',
  'queued',
  'an active device accepts the portal app-update command');

select extensions.is(
  (select kind from public.commands
   where device_id = 'b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6'
     and kind = 'check_update' order by issued_at desc limit 1),
  'check_update',
  'the queued command keeps the update kind');

set local request.jwt.claims = '{"sub":"b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_fetch_commands_v1()$$,
  'PT403', 'FORBIDDEN',
  'a revoked device cannot fetch commands');

set local request.jwt.claims = '{"sub":"b1b1b1b1-b1b1-b1b1-b1b1-b1b1b1b1b1b1","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1(
    'b7b7b7b7-b7b7-b7b7-b7b7-b7b7b7b7b7b7', true, 15)$$,
  'PT409', 'CONFLICT_STATE',
  'a parent cannot approve a time request from a revoked device');

reset role;
select extensions.is(
  (select count(*)::int from jsonb_array_elements(public.job_push_due_v1()) e
   where e ->> 'device_id' = 'b5b5b5b5-b5b5-b5b5-b5b5-b5b5b5b5b5b5'),
  0,
  'a revoked device is excluded from the push due set');
select extensions.is(
  (select count(*)::int from jsonb_array_elements(public.job_push_due_v1()) e
   where e ->> 'device_id' = 'b6b6b6b6-b6b6-b6b6-b6b6-b6b6b6b6b6b6'),
  1,
  'an active device with a queued command remains pushable');

select * from extensions.finish();
rollback;