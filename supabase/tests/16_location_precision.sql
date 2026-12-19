-- 16 — location: exact coordinates need their own consent, or they are coarsened
-- pgTAP: run with `supabase test db`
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
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Location Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000061', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Location Device', 'k', 'fp-loc', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

-- ---------------------------------------------------------------------------
-- without precise consent, coordinates are rounded
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', '00000000-0000-0000-0000-000000000301',
     'event_type', 'LOCATION_SAMPLE',
     'observed_at', now() - interval '1 minute',
     'payload', jsonb_build_object(
        'latitude', 39.529633, 'longitude', -119.813803,
        'accuracy_m', 12, 'provider', 'gps'))))
  ) ->> 'location_precise_allowed',
  'false',
  'the server reports that precise location is not allowed');

-- KB-S0-1A3: the API role has no direct SELECT on the diary any more, so "what got stored"
-- is read as the owner. Coarsening is a trigger, not a policy.
reset role;

select extensions.is(
  (select payload ->> 'latitude' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000301'),
  '39.53',
  'latitude is rounded to two decimals (~1 km) without consent');

select extensions.is(
  (select payload ->> 'longitude' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000301'),
  '-119.81',
  'longitude is rounded too');

select extensions.is(
  (select payload ->> 'precision' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000301'),
  'coarse',
  'the stored row says the position is coarse, not exact');

select extensions.is(
  (select payload ->> 'accuracy_m' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000301'),
  '12',
  'the rest of the sample survives, so the event is still useful');

-- ---------------------------------------------------------------------------
-- with precise consent, coordinates are kept
-- ---------------------------------------------------------------------------
set local role authenticated;

select public.rpc_report_capabilities_v1('[
  {"capability":"location_precise","state":"granted"}
]'::jsonb);
select public.rpc_record_consent_v1('location_precise', true, 1, 'onboarding');

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', '00000000-0000-0000-0000-000000000302',
     'event_type', 'LOCATION_SAMPLE',
     'observed_at', now() - interval '1 minute',
     'payload', jsonb_build_object(
        'latitude', 39.529633, 'longitude', -119.813803, 'accuracy_m', 12))))
  ) ->> 'location_precise_allowed',
  'true',
  'consent flips the gate');

reset role;

select extensions.is(
  (select payload ->> 'precision' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000302'),
  'exact',
  'with consent the coordinates are kept and marked exact');

select * from extensions.finish();

rollback;
