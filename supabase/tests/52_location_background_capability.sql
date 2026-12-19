-- 52 — location_background is a capability, not a consent gate
-- pgTAP: run with `supabase db test`
--
-- The phone reports three location answers: the permission, the phone's Location switch
-- (as `unavailable` on the location rows), and whether the grant covers a sync that runs
-- with the app closed. The third is the new `location_background` capability, and the
-- property that matters is what it must NOT do: it has no policy category, so it must not
-- appear in permission_gaps and must not stop a family enabling location collection. A
-- family whose grant is "while using the app" still collects while the app is open, and
-- the portal explains the limitation from the capability row itself.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

insert into auth.users (id) values ('52525252-5252-5252-5252-525252525252');
insert into public.users (id, display_name)
values ('52525252-5252-5252-5252-525252525252', 'Background location parent');
insert into public.families (id, name, created_by)
values ('52525252-0000-0000-0000-525252525252', 'Background location family',
        '52525252-5252-5252-5252-525252525252');
insert into public.family_memberships (family_id, user_id, role, status)
values ('52525252-0000-0000-0000-525252525252',
        '52525252-5252-5252-5252-525252525252', 'owner', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('52525252-0000-0000-0000-000000000052',
   '52525252-0000-0000-0000-525252525252',
   '52525252-5252-5252-5252-525252525252', 'Background location device', 'k', 'fp-5252', 'active');

insert into public.policies
  (family_id, device_id, current_revision, status, created_by)
values
  ('52525252-0000-0000-0000-525252525252',
   '52525252-0000-0000-0000-000000000052', 1, 'published',
   '52525252-5252-5252-5252-525252525252');
update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
values ('background-location-test-key', 'Ed25519', 'test-public-key', 'active');
insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, 1,
       '{"rules":{"collection":{"required":["location","location_precise"]},"apps":[]}}'::jsonb,
       '{}'::jsonb, repeat('c', 64), 'test-signature', 'background-location-test-key', now(),
       '52525252-5252-5252-5252-525252525252', now()
from public.policies p
where p.device_id = '52525252-0000-0000-0000-000000000052';

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"52525252-5252-5252-5252-525252525252","role":"authenticated","is_anonymous":true,"device_id":"52525252-0000-0000-0000-000000000052"}';

-- A phone with location permitted, the switch on, and a foreground-only grant.
select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"location","state":"granted"},
     {"capability":"location_precise","state":"granted"},
     {"capability":"location_background","state":"denied"}
   ]'::jsonb)) ->> 'reported',
  '3',
  'location_background is accepted as a capability the phone may report');

-- The name is added to a closed list, not to an open one: an invented neighbour is still
-- refused, so the report cannot grow rows nothing renders.
select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"location_foreground","state":"granted"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'the capability list stays closed around the new name');

reset role;
select extensions.is(
  (select state from public.device_capabilities
    where device_id = '52525252-0000-0000-0000-000000000052'
      and capability = 'location_background'),
  'denied',
  'the foreground-only grant is stored so the portal can explain it');

set local role authenticated;
set local request.jwt.claims = '{"sub":"52525252-5252-5252-5252-525252525252","role":"authenticated","is_anonymous":true,"device_id":"52525252-0000-0000-0000-000000000052"}';

-- The whole point of reporting it separately: it is not one of the policy's categories,
-- so it cannot turn into a permission gap for location.
set local request.jwt.claims = '{"sub":"52525252-5252-5252-5252-525252525252","role":"authenticated"}';
select extensions.is(
  public.device_collection_gaps('52525252-0000-0000-0000-000000000052') -> 'permission_gaps',
  '[]'::jsonb,
  'a foreground-only location grant is not a permission gap');

-- And it cannot stop the family enabling collection: the consent gate reads `location`.
set local request.jwt.claims = '{"sub":"52525252-5252-5252-5252-525252525252","role":"authenticated","is_anonymous":true,"device_id":"52525252-0000-0000-0000-000000000052"}';
select extensions.lives_ok(
  $$select public.rpc_record_consent_v1('location', true, 1, 'settings')$$,
  'location consent can be enabled while location_background is denied');

select * from extensions.finish();
rollback;
