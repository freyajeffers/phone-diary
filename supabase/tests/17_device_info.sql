-- 17 — device info and latest location: captured, whitelisted, readable
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(23);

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
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Info Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000071', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Info Device', 'k', 'fp-info', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

-- ---------------------------------------------------------------------------
-- what the device reports
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_update_device_info_v1('{
     "manufacturer": "Google", "model": "Pixel 7a", "sdk_int": "33",
     "release": "13", "locale": "en-US", "timezone": "America/Los_Angeles",
     "screen_width_px": "1080", "screen_height_px": "2400", "density_dpi": "420",
     "abi": "arm64-v8a", "app_version": "0.1.0", "device_owner": "true",
     "device_owner_hardening_profile": "strict",
     "device_owner_affiliation_verified": "true",
     "device_owner_restrictions": "no_debugging,no_factory_reset",
     "device_owner_update_outcome": "installed",
     "imei": "000000000000000"
   }'::jsonb)) ->> 'ok',
  'true',
  'the device can report its identity');

select extensions.is(
  (select info ->> 'model' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'Pixel 7a',
  'recognised fields are stored');

select extensions.is(
  (select info ->> 'device_owner' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'true',
  'device ownership is retained as auditable metadata');

select extensions.is(
  (select info ->> 'device_owner_hardening_profile' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'strict',
  'hardening profile is retained as bounded status evidence');

select extensions.is(
  (select info ->> 'device_owner_affiliation_verified' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'true',
  'affiliation verification is retained as bounded status evidence');

select extensions.is(
  (select info ->> 'device_owner_restrictions' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'no_debugging,no_factory_reset',
  'managed restrictions are retained as bounded status evidence');

select extensions.is(
  (select info ? 'imei' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  false,
  'an identifier nobody needs is dropped by the whitelist');

select extensions.is(
  (select info ->> 'device_owner_update_outcome' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'installed',
  'update outcome is retained as bounded status evidence');


select extensions.is(
  (select os_version from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  '13',
  'the columns the rest of the system reads stay in step');

-- ---------------------------------------------------------------------------
-- the form-factor snapshot (W10-02)
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_update_device_info_v1('{
     "form_factor": "tablet", "window_size_class": "expanded",
     "telephony_capabilities": "none", "fold_capable": "false",
     "freeform_windows": "true", "multi_user_posture": "primary_of_many",
     "attestation_posture": "tee", "fold_posture": "not_foldable",
     "fold_posture_at": "1796817025123"
   }'::jsonb)) ->> 'fields',
  '9',
  'a form-factor snapshot is recognised in full');

select extensions.is(
  (select info ->> 'form_factor' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'tablet',
  'the form factor is stored');

select extensions.is(
  (select info ->> 'telephony_capabilities' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'none',
  'a Wi-Fi-only tablet says it has no telephony, so silence is hardware and not permission');

select extensions.is(
  (select info ->> 'window_size_class' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'expanded',
  'the window bucket the layout was drawn for is stored');

select extensions.is(
  (select info ->> 'multi_user_posture' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'primary_of_many',
  'a shared tablet can say that more than one person can sign in');

select extensions.is(
  (select info ->> 'fold_posture' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'not_foldable',
  'the posture is stored, and a slab is not called folded');

select extensions.is(
  (select info ->> 'fold_posture_at' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  '1796817025123',
  'the posture keeps the instant it was observed, so a stale reading is visible as stale');

-- A typo in a closed vocabulary is dropped rather than stored: a dashboard must never be
-- asked to render a word nobody defined, and the rest of the report must still land.
select extensions.is(
  (public.rpc_update_device_info_v1('{"form_factor": "phablet", "fold_capable": "true"}'::jsonb)) ->> 'fields',
  '1',
  'an invented form factor is dropped while the rest of the report is kept');

select extensions.ok(
  (select info ->> 'form_factor' = 'tablet' from public.devices where id = 'dddddddd-0000-0000-0000-000000000071'),
  'the previous good value is not overwritten by a dropped one');

select extensions.throws_ok(
  $$select public.rpc_update_device_info_v1('{"fold_posture_at": "yesterday"}'::jsonb)$$,
  'PT400',
  null,
  'a posture time that is not digits is refused when it is the only field');

select extensions.throws_ok(
  $$select public.rpc_update_device_info_v1('"not an object"'::jsonb)$$,
  'PT400',
  null,
  'malformed info is refused');

-- ---------------------------------------------------------------------------
-- location, as the parent sees it
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_latest_location_v1('dddddddd-0000-0000-0000-000000000071') ->> 'available',
  'false',
  'with no samples, the portal is told there is nothing to show');

-- The event is seeded by the owner: clients have no INSERT grant on
-- device_events, which is the whole point of routing writes through RPCs.
reset role;

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000071',
   gen_random_uuid(),'LOCATION_SAMPLE', now() - interval '5 minutes', now(),
   'location',
   '{"latitude":39.53,"longitude":-119.81,"accuracy_m":12,"provider":"gps","precision":"coarse","is_mocked":false}',
   now() + interval '72 hours');

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_latest_location_v1('dddddddd-0000-0000-0000-000000000071') ->> 'precision',
  'coarse',
  'the latest sample is returned with its precision');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_latest_location_v1('dddddddd-0000-0000-0000-000000000071')$$,
  'PT404',
  null,
  'another family cannot see where this phone is');

select * from extensions.finish();

rollback;
