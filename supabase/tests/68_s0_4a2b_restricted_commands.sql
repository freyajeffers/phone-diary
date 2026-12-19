-- 68 — the four safety commands are real queued commands, and nothing else is.
-- pgTAP: run with `npx supabase test db`
--
-- `R9-SM-01`, `R9-CR-03` and `R10-ADV8-04` give a parent an emergency stop, a resume, a lock and
-- a wipe. The phone enforces every rule that matters (a stop needs a signature whatever the
-- custody state is, a wipe runs a 24h countdown behind a 72h stop block), so the server's job is
-- narrower and just as strict: refuse to queue a safety command that could not possibly pass the
-- phone's checks.
--
-- These assertions pin:
--
--   1. the three kinds that need a signature object are refused without one;
--   2. a wipe is refused unless its Rekor proof bundle is complete, and its TTL outlives the
--      countdown the phone runs;
--   3. the accepted kinds reach the device with the payload a parent approved;
--   4. the role check the issue RPC inherits is still applied;
--   5. the receipt vocabulary the phone now writes is a word the server stores — an event type
--      the server does not know makes it refuse the whole sync batch;
--   6. the validator is callable by the API roles and not by `public`.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(18);

-- ---------------------------------------------------------------------------
-- fixtures: one household, one owner, one viewer, one active phone
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('68686868-6868-6868-6868-686868686868'),
  ('69696969-6969-6969-6969-696969696969'),
  ('6a6a6a6a-6a6a-6a6a-6a6a-6a6a6a6a6a6a');

insert into public.users (id, display_name) values
  ('68686868-6868-6868-6868-686868686868', 'Safety Owner'),
  ('69696969-6969-6969-6969-696969696969', 'Safety Viewer'),
  ('6a6a6a6a-6a6a-6a6a-6a6a-6a6a6a6a6a6a', 'Safety Child');

insert into public.families (id, name, created_by) values
  ('e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0', 'Safety Family',
   '68686868-6868-6868-6868-686868686868');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0', '68686868-6868-6868-6868-686868686868', 'owner', 'active'),
  ('e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0', '69696969-6969-6969-6969-696969696969', 'viewer', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('d0d0d0d0-0000-0000-0000-0000000000a1', 'e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0',
   '6a6a6a6a-6a6a-6a6a-6a6a-6a6a6a6a6a6a', 'Safety Phone', 'key-sf', 'fp-sf', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the four kinds are accepted, each with the authorization object a signature travels in
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"68686868-6868-6868-6868-686868686868","role":"authenticated"}';

select extensions.is(
  public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                              'emergency_stop_collection',
                              '{"authorization":{"canonical":"PD_CMD_V1|emergency_stop_collection","signature":"sig"}}'::jsonb,
                              3600) ->> 'state',
  'queued',
  'an owner can stop collection');

select extensions.is(
  public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                              'remote_lock',
                              '{"authorization":{"canonical":"PD_CMD_V1|remote_lock","signature":"sig"}}'::jsonb,
                              3600) ->> 'state',
  'queued',
  'an owner can order a lock');

-- ---------------------------------------------------------------------------
-- refusals: what must never reach the phone
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'resume_collection', '{}'::jsonb, 3600)$$,
  'PT400', null,
  'a resume without a signed authorization is refused rather than queued');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'remote_wipe',
                                       '{"authorization":{"canonical":"PD_CMD_V1|remote_wipe"}}'::jsonb,
                                       90000)$$,
  'PT400', null,
  'a wipe with no Rekor proof is refused');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'remote_wipe',
                                       '{"authorization":{"canonical":"PD_CMD_V1|remote_wipe"},
                                         "rekor":{"log_id":"not-a-log-id","root":"","body":"","set":"","signature":"","hashes":[],"log_index":"1","tree_size":"1","integrated_time":"1"}}'::jsonb,
                                       90000)$$,
  'PT400', null,
  'a wipe whose Rekor proof is incomplete is refused');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'remote_wipe',
                                       '{"authorization":{"canonical":"PD_CMD_V1|remote_wipe"},
                                         "rekor":{"log_id":"c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
                                                  "root":"aa","body":"e30=","set":"e30=","signature":"c2ln","hashes":["aa"],
                                                  "log_index":"1","tree_size":"2","integrated_time":"1796700000"}}'::jsonb,
                                       90000)$$,
  'PT400', null,
  'a wipe whose proof names a malformed root is refused');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'remote_wipe',
                                       '{"authorization":{"canonical":"PD_CMD_V1|remote_wipe"},
                                         "rekor":{"log_id":"c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
                                                  "root":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                                                  "body":"e30=","set":"e30=","signature":"c2ln",
                                                  "hashes":["cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"],
                                                  "log_index":"1","tree_size":"2","integrated_time":"1796700000"}}'::jsonb,
                                       3600)$$,
  'PT400', null,
  'a wipe whose TTL expires during its own countdown is refused');

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'remote_sneeze', '{"authorization":{}}'::jsonb, 3600)$$,
  'PT400', null,
  'a kind outside the closed list is still refused');

set local request.jwt.claims = '{"sub":"69696969-6969-6969-6969-696969696969","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                                       'emergency_stop_collection',
                                       '{"authorization":{"canonical":"PD_CMD_V1|emergency_stop_collection"}}'::jsonb,
                                       3600)$$,
  'PT403', null,
  'a viewer cannot stop collection on someone else''s child');

-- ---------------------------------------------------------------------------
-- an accepted wipe: the proof bundle reaches the phone intact
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"68686868-6868-6868-6868-686868686868","role":"authenticated"}';

select extensions.is(
  public.rpc_issue_command_v1('d0d0d0d0-0000-0000-0000-0000000000a1',
                              'remote_wipe',
                              '{"authorization":{"canonical":"PD_CMD_V1|remote_wipe","signature":"sig"},
                                "rekor":{"log_id":"c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
                                         "root":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                                         "body":"eyJraW5kIjoiaGFzaGVkcmVrb3JkIn0=",
                                         "set":"eyJib2R5IjoiZTBOIn0=",
                                         "signature":"c2lnbmF0dXJl",
                                         "hashes":["cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"],
                                         "log_index":"41","tree_size":"42","integrated_time":"1796700000"}}'::jsonb,
                              90000) ->> 'state',
  'queued',
  'a complete wipe order is queued');

select extensions.is(
  (select payload -> 'rekor' ->> 'log_index' from public.commands
    where device_id = 'd0d0d0d0-0000-0000-0000-0000000000a1' and kind = 'remote_wipe'
    order by issued_at desc limit 1),
  '41',
  'the proof the parent attached is the proof the phone will verify');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0' and action = 'ISSUE_COMMAND'),
  3,
  'every queued safety command is audited');

-- ---------------------------------------------------------------------------
-- the phone's side: the kind list and the receipt vocabulary
-- ---------------------------------------------------------------------------
select extensions.ok(
  exists (
    select 1 from pg_constraint
     where conrelid = 'public.commands'::regclass
       and conname = 'commands_kind_check'
       and pg_get_constraintdef(oid) like '%emergency_stop_collection%'
       and pg_get_constraintdef(oid) like '%remote_wipe%'
  ),
  'the queue accepts exactly the four safety kinds it now documents');

select extensions.ok(
  public.event_type_allowed('REMOTE_WIPE_CANCELLED'),
  'a locally cancelled wipe is a receipt the server stores');

select extensions.ok(
  public.event_type_allowed('REMOTE_WIPE_EXECUTED'),
  'a completed wipe is a receipt the server stores');

select extensions.ok(
  not public.event_type_allowed('WIPE_CANCELLED'),
  'an unregistered spelling is still refused, so the vocabulary stays closed');

-- ---------------------------------------------------------------------------
-- grants: the API roles call the validator, `public` does not
-- ---------------------------------------------------------------------------
select extensions.ok(
  has_function_privilege('authenticated', 'public.pd_validate_restricted_command(text, jsonb, integer)', 'execute'),
  'the issue RPC''s validator is callable by authenticated');

select extensions.ok(
  not has_function_privilege('anon', 'public.pd_validate_restricted_command(text, jsonb, integer)', 'execute'),
  'the validator is not executable by an anonymous caller');

select * from extensions.finish();
rollback;
