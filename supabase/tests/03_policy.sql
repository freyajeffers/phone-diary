-- 03 — policy slice: validation, canonical hash, publish, ack, audit, immutability
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('11111111-1111-1111-1111-111111111111', 'parent@example.test'),
  ('33333333-3333-3333-3333-333333333333', null);

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active');

-- publish refuses keys it has never registered (see 06_signing_keys)
-- Take the single-active-key slot first: a local development session may have
-- left an active key behind, and a test must not depend on ambient state.
-- This runs inside the test transaction, so it is rolled back.
update public.signing_keys set status = 'retired' where status = 'active';

insert into public.signing_keys (key_id, public_key_pem, status)
values ('server-key-1', '-----BEGIN PUBLIC KEY-----placeholder-----END PUBLIC KEY-----', 'active');

-- pgTAP reachable by the caller (rolled back with the transaction)
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- as the parent
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-dddd-dddd-dddd-dddddddddddd',
     '{"rules":{"apps":[{"package":"com.example.app","daily_budget_seconds":3600}],"exceptions":[]}}'::jsonb
   )) ->> 'valid',
  'false',
  'policy without an emergency exception is rejected');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-dddd-dddd-dddd-dddddddddddd',
     '{"rules":{"apps":[{"package":"com.example.app","daily_budget_seconds":3600}],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
   )) ->> 'valid',
  'true',
  'policy with an emergency exception validates');

select extensions.is(
  (public.rpc_policy_canonical_v1(
     'dddddddd-dddd-dddd-dddd-dddddddddddd',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
   )) ->> 'sha256',
  encode(extensions.digest(
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb::text, 'sha256'), 'hex'),
  'canonical sha256 matches pgcrypto over the canonical text');

select extensions.is(
  (public.rpc_publish_policy_v1(
     'dddddddd-dddd-dddd-dddd-dddddddddddd', 0,
     '{"rules":{"apps":[{"package":"com.example.app","daily_budget_seconds":3600}],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
     'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'server-key-1'
   )) ->> 'revision',
  '1',
  'first publish creates revision 1');

select extensions.throws_ok(
  $$select public.rpc_publish_policy_v1(
      'dddddddd-dddd-dddd-dddd-dddddddddddd', 0,
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
      'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'server-key-1')$$,
  'PT412',
  null,
  'stale expected_revision is rejected');

select extensions.throws_ok(
  $$select public.rpc_publish_policy_v1(
      'dddddddd-dddd-dddd-dddd-dddddddddddd', 1,
      '{"rules":{"apps":[],"exceptions":[]}}'::jsonb,
      'signature-cccccccccccccccccccccccccccccccc', 'server-key-1')$$,
  'PT422',
  null,
  'invalid policy is rejected before it is stored');

-- ---------------------------------------------------------------------------
-- as the device
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_fetch_policy_v1()) ->> 'revision',
  '1',
  'device fetches the published revision');

select extensions.is(
  (public.rpc_ack_policy_v1(1, 'applied', null)) ->> 'ok',
  'true',
  'device acknowledges the revision');

-- ---------------------------------------------------------------------------
-- as the owner again
-- ---------------------------------------------------------------------------
reset role;

select extensions.is(
  (select policy_state from public.devices where id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  'active',
  'acknowledgement moved the device to policy_state=active');

select extensions.is(
  (public.verify_audit_chain('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'broken',
  '0',
  'audit chain verifies with no breaks');

select extensions.is(
  (public.verify_audit_chain('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'entries',
  '1',
  'exactly one audit entry: the successful publish, not the rejected attempts');

select extensions.throws_ok(
  $$update public.policy_revisions set body = '{"tampered":true}'::jsonb$$,
  'PT403',
  null,
  'published revisions cannot be edited, even by the owner');

select * from extensions.finish();

rollback;
