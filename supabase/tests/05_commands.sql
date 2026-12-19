-- 05 — commands: issue, fetch, ack, cancel, expiry, cross-device denial
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('22222222-2222-2222-2222-222222222222', 'Parent B'),
  ('33333333-3333-3333-3333-333333333333', 'Device user A'),
  ('44444444-4444-4444-4444-444444444444', 'Device user B');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Family B', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active'),
  ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
   '44444444-4444-4444-4444-444444444444', 'Device B', 'key-b', 'fp-b', 'active');

-- a command that is already past its TTL, inserted directly by the owner
insert into public.commands (family_id, device_id, kind, expires_at, state)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-dddd-dddd-dddd-dddddddddddd',
        'policy_refresh', now() - interval '5 minutes', 'queued');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- parent issues, device fetches and acknowledges
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_issue_command_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', 'pause',
                              '{"reason":"bedtime"}'::jsonb, 3600) ->> 'state',
  'queued',
  'a parent can issue a pause command');

set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (select jsonb_array_length(public.rpc_fetch_commands_v1())),
  1,
  'the device fetches one pending command (the expired one is not handed over)');

select extensions.is(
  (public.rpc_ack_command_v1((select id from public.commands where kind = 'pause'),
                             'applied', null)) ->> 'state',
  'applied',
  'the device reports the command applied');

select extensions.throws_ok(
  $$select public.rpc_ack_command_v1((select id from public.commands where kind = 'pause'),
                                     'applied', null)$$,
  'PT410',
  null,
  'acknowledging an already-applied command is refused');

-- ---------------------------------------------------------------------------
-- cancellation and expiry
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_issue_command_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', 'resume') ->> 'state',
  'queued',
  'a second command is queued');

select extensions.is(
  public.rpc_cancel_command_v1((select id from public.commands where kind = 'resume')) ->> 'state',
  'cancelled',
  'the parent can cancel it while queued');

select extensions.throws_ok(
  $$select public.rpc_cancel_command_v1((select id from public.commands where kind = 'resume'))$$,
  'PT409',
  null,
  'cancelling twice is a state conflict');

reset role;

-- The fetch above already expired this suite's command. The sweep is global,
-- and a long-lived development database will always have some other expired
-- row, so drain first and then assert the property that actually matters:
-- running it again claims nothing.
select public.job_expire_commands();

select extensions.is(
  public.job_expire_commands(),
  0,
  'the expiry sweep is idempotent once nothing is pending');

select extensions.is(
  (select state from public.commands where kind = 'policy_refresh'),
  'expired',
  'the expired command is marked expired, not delivered');

-- ---------------------------------------------------------------------------
-- isolation and sync
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_ack_command_v1((select id from public.commands where kind = 'pause'),
                                     'applied', null)$$,
  'PT404',
  null,
  'device B cannot acknowledge device A''s command');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';
select public.rpc_issue_command_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', 'bonus_time',
                                   '{"minutes":15}'::jsonb, 600);

set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_sync_v1('{"cycle_id":"00000000-0000-0000-0000-0000000000dd"}'::jsonb))
    #> '{commands}' = '[]'::jsonb,
  false,
  'sync returns the pending command alongside the policy');

select * from extensions.finish();

rollback;
