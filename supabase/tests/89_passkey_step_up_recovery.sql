-- 89 — Passkey step-up recovery via co-signed enrol_passkey authorization
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

-- Fixtures: two parents in a latched household, plus a third parent in the same household
-- and an outsider, to test 2-of-2 approval, single-use consumption, replay, and cross-user isolation.
insert into auth.users (id, email) values
  ('c1000000-0000-0000-0000-000000000001', 'parent-a@example.test'),
  ('c1000000-0000-0000-0000-000000000002', 'parent-b@example.test'),
  ('c1000000-0000-0000-0000-000000000003', 'outsider@example.test');

insert into public.users (id, display_name) values
  ('c1000000-0000-0000-0000-000000000001', 'Parent A'),
  ('c1000000-0000-0000-0000-000000000002', 'Parent B'),
  ('c1000000-0000-0000-0000-000000000003', 'Outsider');

insert into public.families (id, name, created_by, split_custody_latched) values
  ('c2000000-0000-0000-0000-000000000001', 'Recovery household',
   'c1000000-0000-0000-0000-000000000001', true);

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002', 'parent', 'active');

insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem, status) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001',
   'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
   '-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==\n-----END PUBLIC KEY-----',
   'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002',
   'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
   '-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB==\n-----END PUBLIC KEY-----',
   'active');

-- 1. Grants and function presence
select extensions.has_function('public', 'rpc_has_passkey_recovery_v1',
  'rpc_has_passkey_recovery_v1 exists');
select extensions.has_function('public', 'rpc_consume_passkey_recovery_v1',
  'rpc_consume_passkey_recovery_v1 exists');
select extensions.ok(
  not has_function_privilege('public', 'public.rpc_has_passkey_recovery_v1()', 'execute'),
  'public cannot execute rpc_has_passkey_recovery_v1');
select extensions.ok(
  not has_function_privilege('public', 'public.rpc_consume_passkey_recovery_v1()', 'execute'),
  'public cannot execute rpc_consume_passkey_recovery_v1');
select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_has_passkey_recovery_v1()', 'execute'),
  'authenticated can execute rpc_has_passkey_recovery_v1');
select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_consume_passkey_recovery_v1()', 'execute'),
  'authenticated can execute rpc_consume_passkey_recovery_v1');

-- 2. Before approval, Parent A has no recovery authorization
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'false',
  'no recovery authorization before co-signing');
select extensions.is(
  public.rpc_account_custody_v1() ->> 'passkey_recovery_authorized',
  'false',
  'rpc_account_custody_v1 reports false before co-signing');
select extensions.is(
  public.rpc_consume_passkey_recovery_v1() ->> 'consumed',
  'false',
  'cannot consume when none exists');
reset role;

-- 3. Parent A approves enrol_passkey for Parent A (1 of 2: pending, not yet authorized)
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  public.rpc_authorize_family_action_v1(
    'c2000000-0000-0000-0000-000000000001',
    'enrol_passkey',
    'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
    repeat('s', 64),
    'c1000000-0000-0000-0000-000000000001'
  ) ->> 'state',
  'pending',
  'first parent approval leaves enrol_passkey pending');
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'false',
  'pending enrol_passkey is not yet authorized');
reset role;

-- 4. Parent B co-signs enrol_passkey for Parent A (2 of 2: approved)
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_authorize_family_action_v1(
    'c2000000-0000-0000-0000-000000000001',
    'enrol_passkey',
    'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    repeat('t', 64),
    'c1000000-0000-0000-0000-000000000001'
  ) ->> 'state',
  'approved',
  'second parent approval transitions enrol_passkey to approved');
-- Cross-user isolation: Parent B cannot see or consume Parent A's recovery authorization
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'false',
  'Parent B cannot use Parent A''s enrol_passkey authorization');
select extensions.is(
  public.rpc_consume_passkey_recovery_v1() ->> 'consumed',
  'false',
  'Parent B cannot consume Parent A''s enrol_passkey authorization');
reset role;

-- 5. Parent A sees it (read-only, repeatable) and then consumes it once
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'true',
  'Parent A sees approved enrol_passkey');
select extensions.is(
  public.rpc_account_custody_v1() ->> 'passkey_recovery_authorized',
  'true',
  'rpc_account_custody_v1 reports passkey_recovery_authorized = true');
-- Calling has_passkey_recovery again does not burn it
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'true',
  'read-only check does not consume the authorization');
-- Consume once
select extensions.is(
  public.rpc_consume_passkey_recovery_v1() ->> 'consumed',
  'true',
  'first consume succeeds');
-- Replay fails
select extensions.is(
  public.rpc_consume_passkey_recovery_v1() ->> 'consumed',
  'false',
  'second consume (replay) is refused');
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'false',
  'after consumption, authorized is false');
reset role;

-- 6. Expired enrol_passkey authorization is refused
insert into public.family_authorizations (
  family_id, action, target_user, state, approved_at, expires_at, created_by
) values (
  'c2000000-0000-0000-0000-000000000001',
  'enrol_passkey',
  'c1000000-0000-0000-0000-000000000001',
  'approved',
  now() - interval '20 minutes',
  now() - interval '5 minutes',
  'c1000000-0000-0000-0000-000000000001'
);

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  public.rpc_has_passkey_recovery_v1() ->> 'authorized',
  'false',
  'expired enrol_passkey is not authorized');
select extensions.is(
  public.rpc_consume_passkey_recovery_v1() ->> 'consumed',
  'false',
  'expired enrol_passkey cannot be consumed');
reset role;

select * from extensions.finish();
rollback;
