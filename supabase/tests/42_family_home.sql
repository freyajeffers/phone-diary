-- 42 — a home the parent declared, and where the phone is relative to it
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(13);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333331'),
  ('33333333-3333-3333-3333-333333333332'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Stranger'),
  ('33333333-3333-3333-3333-333333333331', 'Near child'),
  ('33333333-3333-3333-3333-333333333332', 'Far child'),
  ('33333333-3333-3333-3333-333333333333', 'Quiet child');

insert into public.families (id, name, created_by, timezone) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Home Family',
   '11111111-1111-1111-1111-111111111111', 'America/Los_Angeles');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111',
   'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('dddddddd-0000-0000-0000-0000000000a1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333331', 'Near phone', 'k', 'fp-near', 'active'),
  ('dddddddd-0000-0000-0000-0000000000a2', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333332', 'Far phone', 'k', 'fp-far', 'active'),
  ('dddddddd-0000-0000-0000-0000000000a3', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333333', 'Quiet phone', 'k', 'fp-quiet', 'active');

-- devices.user_id is unique: one phone per child account, so each device needs its own.
-- Home is declared at 39.5296 N, 119.8138 W (Reno, for the arithmetic).
-- Near phone sits on it; far phone is ~300 m east — 0.0035 degrees of longitude at
-- this latitude is about 300 m, which is what makes the radius meaningful.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000a1',
   '00000000-0000-0000-0000-0000000000a1', 'LOCATION_SAMPLE', now() - interval '4 minutes',
   now() - interval '4 minutes', 'location',
   '{"latitude":39.5296,"longitude":-119.8138,"accuracy_m":12,"provider":"gps","precision":"exact"}',
   now() + interval '30 days'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000a2',
   '00000000-0000-0000-0000-0000000000a2', 'LOCATION_SAMPLE', now() - interval '2 minutes',
   now() - interval '2 minutes', 'location',
   '{"latitude":39.5296,"longitude":-119.8103,"accuracy_m":20,"provider":"gps","precision":"exact"}',
   now() + interval '30 days');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- declaring home
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_set_home_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 39.5296, -119.8138, 150)) ->> 'radius_m',
  '150',
  'a parent can declare home, and the radius comes back');

select extensions.is(
  (public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') -> 'home' ->> 'latitude')::numeric,
  39.5296,
  'the status reads the declared point back');

-- ---------------------------------------------------------------------------
-- where the phones are
-- ---------------------------------------------------------------------------
-- Look devices up by name: the array is ordered by nickname, so an index is a
-- statement about alphabetical order, not about the phone being asserted.
create temp table status as
  select public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') as j;

select extensions.ok(
  (select (d ->> 'distance_m')::int from jsonb_array_elements(
     (select j -> 'devices' from status)) d
    where d ->> 'nickname' = 'Near phone') <= 20,
  'the phone at home measures as at home');

select extensions.ok(
  (select (d ->> 'distance_m')::int from jsonb_array_elements(
     (select j -> 'devices' from status)) d
    where d ->> 'nickname' = 'Far phone') between 200 and 400,
  'the phone down the road measures ~300 m away, not "home"');

select extensions.ok(
  (select jsonb_typeof(d -> 'distance_m') from jsonb_array_elements(
     (select j -> 'devices' from status)) d
    where d ->> 'nickname' = 'Quiet phone') = 'null',
  'a phone that has never reported a location has no distance rather than zero');

-- ---------------------------------------------------------------------------
-- the family boundary
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_set_home_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 39.5, -119.8, 150)$$,
  'PT404', 'NOT_FOUND',
  'someone outside the family cannot declare its home — and is not told it exists');

select extensions.throws_ok(
  $$select public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')$$,
  'PT404', 'NOT_FOUND',
  'someone outside the family cannot read where the phones are');

-- ---------------------------------------------------------------------------
-- validation
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_set_home_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 91, -119.8, 150)$$,
  'PT400', 'VALIDATION_FAILED',
  'a latitude outside the planet is refused');

select extensions.throws_ok(
  $$select public.rpc_set_home_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 39.5, -119.8, 5)$$,
  'PT400', 'VALIDATION_FAILED',
  'a radius too small to mean anything is refused');

-- ---------------------------------------------------------------------------
-- clearing it
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_clear_home_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'cleared',
  'true',
  'home can be withdrawn');

select extensions.ok(
  jsonb_typeof(public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') -> 'home') = 'null',
  'with home cleared the status says so instead of inventing one');

-- The card cannot decide without knowing how precise the fix was and how old it is: a
-- coarsened position is a ~1 km grid, and an accuracy wider than the circle is not
-- evidence of being inside it. Both used to be missing, and the portal compensated by
-- adding the accuracy to the radius, which made every coarse fix read "at home".
select extensions.ok(
  public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')
    -> 'devices' -> 0 ? 'precision',
  'the status carries the precision the device reported');

select extensions.ok(
  public.rpc_home_status_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')
    -> 'devices' -> 0 ? 'sample_age_seconds',
  'and how old the position is, so the page cannot imply a live fix');

select * from extensions.finish();
rollback;
