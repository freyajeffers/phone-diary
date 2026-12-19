-- 11 — policy delivery: the device must receive bytes it can actually verify
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Delivery Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000011', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Delivery Device', 'k', 'fp-delivery', 'active');

update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, public_key_pem, status)
values ('delivery-key-1', '-----BEGIN PUBLIC KEY-----deliverytestkeymaterial-----END PUBLIC KEY-----', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- publish as the parent
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select public.rpc_publish_policy_v1(
  'dddddddd-0000-0000-0000-000000000011', 0,
  '{"rules":{"apps":[{"package":"com.example.blocked","daily_budget_seconds":3600}],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
  'delivery-signature-aaaaaaaaaaaaaaaaaaaaaa', 'delivery-key-1');

-- ---------------------------------------------------------------------------
-- fetch as the device
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'revision'),
  '1',
  'the device sees the published revision');

select extensions.isnt(
  (public.rpc_fetch_policy_v1() ->> 'canonical'),
  null,
  'the fetch now includes the canonical bytes');

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'sha256'),
  encode(extensions.digest(public.rpc_fetch_policy_v1() ->> 'canonical', 'sha256'), 'hex'),
  'the reported sha256 matches the canonical bytes the device received');

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'key_id'),
  'delivery-key-1',
  'the device is told which key signed it');

select extensions.matches(
  (public.rpc_fetch_policy_v1() ->> 'signing_key'),
  '^-----BEGIN PUBLIC KEY-----',
  'the public key travels with the policy so the device can verify offline');

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'canonical'),
  (select body::text from public.policy_revisions
    where device_id = 'dddddddd-0000-0000-0000-000000000011' and revision = 1),
  'the delivered bytes are exactly the stored body text that was hashed');

select * from extensions.finish();

rollback;
