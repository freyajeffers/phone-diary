-- 06 — signing keys: publish refuses unknown/retired keys, material immutable
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(7);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('33333333-3333-3333-3333-333333333333', 'Device user A');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active');

-- Take the single-active-key slot first: a local development session may have
-- left an active key behind. Runs inside the test transaction, so it rolls back.
update public.signing_keys set status = 'retired' where status = 'active';

insert into public.signing_keys (key_id, public_key_pem, status)
values ('test-key-1', '-----BEGIN PUBLIC KEY-----placeholder-----END PUBLIC KEY-----', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- publish gating
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_publish_policy_v1(
      'dddddddd-dddd-dddd-dddd-dddddddddddd', 0,
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
      'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'never-registered')$$,
  'PT400',
  null,
  'publishing with an unregistered key is refused');

select extensions.is(
  (public.rpc_publish_policy_v1(
     'dddddddd-dddd-dddd-dddd-dddddddddddd', 0,
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
     'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'test-key-1'
   )) ->> 'revision',
  '1',
  'publishing with the active key succeeds');

reset role;

-- ---------------------------------------------------------------------------
-- rotation rules
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$insert into public.signing_keys (key_id, public_key_pem, status)
    values ('test-key-2', 'second', 'active')$$,
  '23505',
  null,
  'only one key may be active at a time');

update public.signing_keys set status = 'retired' where key_id = 'test-key-1';

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_publish_policy_v1(
      'dddddddd-dddd-dddd-dddd-dddddddddddd', 1,
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
      'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'test-key-1')$$,
  'PT400',
  null,
  'a retired key can no longer be used to publish');

reset role;

select extensions.is(
  public.rpc_signing_key_v1(),
  '{}'::jsonb,
  'no active key means devices get an empty object, not a stale key');

select extensions.throws_ok(
  $$update public.signing_keys set public_key_pem = 'replaced' where key_id = 'test-key-1'$$,
  'PT403',
  null,
  'key material cannot be edited in place');

select extensions.throws_ok(
  $$update public.signing_keys set status = 'revoked' where key_id = 'test-key-1'$$,
  'PT409',
  null,
  'retired is terminal');

select * from extensions.finish();

rollback;
