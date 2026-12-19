-- 64 — a parent's one-tap snow day / sick day is a real queued command.
--
-- The phone resolves a local override ahead of the imported calendar; this test covers
-- the transport that presses it: the two words the backend accepts, the refusals that keep
-- a malformed or over-long command out of the queue, the role check it inherits, the audit
-- entry it writes, and what the device actually receives.
--
-- pgTAP: run with `npx supabase test db`.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('60606060-6060-6060-6060-606060606060'),
  ('61616161-6161-6161-6161-616161616161'),
  ('62626262-6262-6262-6262-626262626262'),
  ('63636363-6363-6363-6363-636363636363');

insert into public.users (id, display_name) values
  ('60606060-6060-6060-6060-606060606060', 'Owner'),
  ('61616161-6161-6161-6161-616161616161', 'Viewer'),
  ('62626262-6262-6262-6262-626262626262', 'Device user'),
  ('63636363-6363-6363-6363-636363636363', 'Other device user');

insert into public.families (id, name, created_by) values
  ('c0c0c0c0-c0c0-c0c0-c0c0-c0c0c0c0c0c0', 'Snow Day Family', '60606060-6060-6060-6060-606060606060');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c0c0c0c0-c0c0-c0c0-c0c0-c0c0c0c0c0c0', '60606060-6060-6060-6060-606060606060', 'owner', 'active'),
  ('c0c0c0c0-c0c0-c0c0-c0c0-c0c0c0c0c0c0', '61616161-6161-6161-6161-616161616161', 'viewer', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'c0c0c0c0-c0c0-c0c0-c0c0-c0c0c0c0c0c0',
   '62626262-6262-6262-6262-626262626262', 'School Phone', 'key-s', 'fp-s', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the two days a parent can press
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"60606060-6060-6060-6060-606060606060","role":"authenticated"}';

select extensions.is(
  public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                              '{"day":"snow_day"}'::jsonb, 43200) ->> 'state',
  'queued',
  'an owner can press a snow day');

select extensions.is(
  (select payload ->> 'day' from public.commands
    where device_id = 'd0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0' and kind = 'day_override'),
  'snow_day',
  'the queued command carries only the word for the day');

select extensions.is(
  public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                              '{"day":"sick_day"}'::jsonb, 43200) ->> 'state',
  'queued',
  'a sick day is the second accepted word');

-- The audit chain is the only record that a parent pressed this, so the command's own
-- kind has to appear there — not just in the queue row.
select extensions.is(
  (select action || ':' || coalesce(detail ->> 'kind', '') from public.audit_log
    where family_id = 'c0c0c0c0-c0c0-c0c0-c0c0-c0c0c0c0c0c0' and action = 'ISSUE_COMMAND'
    order by created_at desc limit 1),
  'ISSUE_COMMAND:day_override',
  'pressing a day writes an audited command entry');

-- ---------------------------------------------------------------------------
-- refusals: what must never reach the phone
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                                       '{"day":"holiday"}'::jsonb, 43200)$$,
  'PT400',
  null,
  'a third kind of day is refused rather than queued');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                                       '{}'::jsonb, 43200)$$,
  'PT400',
  null,
  'a day override with no day is refused');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                                       '{"day":"snow_day"}'::jsonb, 90000)$$,
  'PT400',
  null,
  'a day override longer than the queue allows is refused');

set local request.jwt.claims = '{"sub":"61616161-6161-6161-6161-616161616161","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-d0d0-d0d0-d0d0-d0d0d0d0d0d0', 'day_override',
                                       '{"day":"snow_day"}'::jsonb, 43200)$$,
  'PT403',
  null,
  'a viewer cannot press a day for someone else''s child');

-- ---------------------------------------------------------------------------
-- what the phone receives
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"62626262-6262-6262-6262-626262626262","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (select jsonb_array_length(public.rpc_fetch_commands_v1())),
  2,
  'the phone fetches both day overrides it was sent');

select extensions.is(
  (select element -> 'payload' ->> 'day'
     from jsonb_array_elements(public.rpc_fetch_commands_v1()) as element
    where element ->> 'kind' = 'day_override'
      and element -> 'payload' ->> 'day' = 'sick_day'),
  'sick_day',
  'the payload the device reads is the day it must apply');

select * from extensions.finish();
rollback;
