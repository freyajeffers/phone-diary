-- 48 — consent gates require the phone's current platform capability
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

insert into auth.users (id) values ('48484848-4848-4848-4848-484848484848');
insert into public.users (id, display_name)
values ('48484848-4848-4848-4848-484848484848', 'Capability gate parent');
insert into public.families (id, name, created_by)
values ('48484848-0000-0000-0000-484848484848', 'Capability gate family',
        '48484848-4848-4848-4848-484848484848');
insert into public.family_memberships (family_id, user_id, role, status)
values ('48484848-0000-0000-0000-484848484848',
        '48484848-4848-4848-4848-484848484848', 'owner', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('48484848-0000-0000-0000-000000000048',
   '48484848-0000-0000-0000-484848484848',
   '48484848-4848-4848-4848-484848484848', 'Capability gate device', 'k', 'fp-4848', 'active');

insert into public.policies
  (family_id, device_id, current_revision, status, created_by)
values
  ('48484848-0000-0000-0000-484848484848',
   '48484848-0000-0000-0000-000000000048', 1, 'published',
   '48484848-4848-4848-4848-484848484848');
update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
values ('gate-test-key', 'Ed25519', 'test-public-key', 'active');
insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, 1,
       '{"rules":{"collection":{"required":["usage","screen","screen_text","notifications","notification_text","location","location_precise"]},"apps":[]}}'::jsonb,
       '{}'::jsonb, repeat('b', 64), 'test-signature', 'gate-test-key', now(),
       '48484848-4848-4848-4848-484848484848', now()
from public.policies p
where p.device_id = '48484848-0000-0000-0000-000000000048';

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- No platform grant: enabling a supported collection category is refused.
set local role authenticated;
set local request.jwt.claims = '{"sub":"48484848-4848-4848-4848-484848484848","role":"authenticated","is_anonymous":true,"device_id":"48484848-0000-0000-0000-000000000048"}';
select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('not_a_collection_category', false, 1, 'settings')$$,
  'PT400', 'VALIDATION_FAILED',
  'consent RPC rejects categories outside the collection contract');
select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('usage', true, 1, 'onboarding')$$,
  'PT409', 'PERMISSION_REQUIRED',
  'consent cannot be enabled before usage access is granted');

-- Current grants are explicit and map policy categories to platform capabilities.
select public.rpc_report_capabilities_v1('[
  {"capability":"usage_access","state":"granted"},
  {"capability":"accessibility","state":"granted"},
  {"capability":"notification_access","state":"denied"},
  {"capability":"location","state":"granted"},
  {"capability":"location_precise","state":"granted"}
]'::jsonb);
select public.rpc_record_consent_v1('usage', true, 1, 'onboarding');
select public.rpc_record_consent_v1('screen', true, 1, 'onboarding');
select public.rpc_record_consent_v1('screen_text', true, 1, 'onboarding');
select public.rpc_record_consent_v1('location', true, 1, 'onboarding');
select public.rpc_record_consent_v1('location_precise', true, 1, 'onboarding');

set local request.jwt.claims = '{"sub":"48484848-4848-4848-4848-484848484848","role":"authenticated"}';
select extensions.is(
  public.device_collection_gaps('48484848-0000-0000-0000-000000000048') -> 'consent_gaps',
  '["notifications", "notification_text"]'::jsonb,
  'consent gaps identify only categories without latest enabled consent');
select extensions.is(
  public.device_collection_gaps('48484848-0000-0000-0000-000000000048') -> 'permission_gaps',
  '["notifications", "notification_text"]'::jsonb,
  'permission gaps identify denied capability for both notification categories');
select extensions.is(
  public.device_collection_gaps('48484848-0000-0000-0000-000000000048') -> 'unsatisfied',
  '["notifications", "notification_text"]'::jsonb,
  'unsatisfied is the union of consent and capability gaps');
select extensions.is(
  public.device_collection_gaps('48484848-0000-0000-0000-000000000048') -> 'awaiting',
  '["location", "location_precise", "screen", "screen_text", "usage"]'::jsonb,
  'awaiting contains only categories with consent and a current granted capability');

-- A stale grant is not current, even when the state remains granted.
reset role;
update public.device_capabilities
set checked_at = now() - interval '25 hours'
where device_id = '48484848-0000-0000-0000-000000000048'
  and capability = 'usage_access';
set local role authenticated;
select extensions.is(
  public.device_collection_gaps('48484848-0000-0000-0000-000000000048') -> 'permission_gaps',
  '["usage", "notifications", "notification_text"]'::jsonb,
  'a stale granted report does not satisfy the usage capability');

-- Consent is enable-only; Android permission loss is reported as a capability
-- gap rather than represented as a child-side consent withdrawal.
select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('usage', false, 1, 'settings')$$,
  'PT409', 'CONSENT_REVOCATION_NOT_ALLOWED',
  'consent cannot be revoked through the device RPC');

select * from extensions.finish();
rollback;
