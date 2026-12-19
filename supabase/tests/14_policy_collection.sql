-- 14 — policies can require collection categories, and gaps are visible
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Other parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Collection Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000041', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Collection Device', 'k', 'fp-coll', 'active');

update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, public_key_pem, status)
values ('collection-key-1', '-----BEGIN PUBLIC KEY-----collectiontestkey-----END PUBLIC KEY-----', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- validation
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000041',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["usage","screen"]}}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy may require known categories');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000041',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["usage","soul"]}}}'::jsonb
   )) ->> 'valid',
  'false',
  'an unknown category is an error, not something ignored');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000041',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":"usage"}}}'::jsonb
   )) ->> 'valid',
  'false',
  'a requirement that is not an array is an error');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000041',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy without requirements is still valid');

-- ---------------------------------------------------------------------------
-- publishing a policy that requires collection
-- ---------------------------------------------------------------------------
select public.rpc_publish_policy_v1(
  'dddddddd-0000-0000-0000-000000000041', 0,
  '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["usage","notifications"]}}}'::jsonb,
  'collection-signature-aaaaaaaaaaaaaaaaaaaa', 'collection-key-1');

select extensions.is(
  (public.device_collection_gaps('dddddddd-0000-0000-0000-000000000041') -> 'required'),
  '["usage", "notifications"]'::jsonb,
  'the required categories are reported back');

select extensions.is(
  jsonb_array_length(public.device_collection_gaps('dddddddd-0000-0000-0000-000000000041') -> 'unsatisfied'),
  2,
  'with no consent recorded, every requirement is a gap');

-- ---------------------------------------------------------------------------
-- consent closes the gap it covers
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';
select public.rpc_report_capabilities_v1('[
  {"capability":"usage_access","state":"granted"}
]'::jsonb);

select public.rpc_record_consent_v1('usage', true, 1, 'onboarding');

select extensions.throws_ok(
  $$select public.device_collection_gaps('dddddddd-0000-0000-0000-000000000041')$$,
  'PT404',
  null,
  'a device cannot read the gap report, even for itself');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.device_collection_gaps('dddddddd-0000-0000-0000-000000000041') -> 'unsatisfied',
  '["notifications"]'::jsonb,
  'consenting to usage removes it from the gap list');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.device_collection_gaps('dddddddd-0000-0000-0000-000000000041')$$,
  'PT404',
  null,
  'another family gets a bare not-found, not a gap report');

select * from extensions.finish();

rollback;
