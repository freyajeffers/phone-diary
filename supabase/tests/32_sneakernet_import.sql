-- 32 — sneakernet import (§16, W07-01)
-- pgTAP: run with `npx supabase test db`
--
-- The file path must not be a way around the rules the network path enforces, so most of
-- these assertions are about a parent's import behaving exactly like the phone's own
-- upload: same consent gate, same capture blocks, same location coarsening, same budget.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(15);

-- ---------------------------------------------------------------------------
-- fixtures: two families, each with a parent and an enrolled device
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('a1111111-1111-1111-1111-111111111111'),
  ('b2222222-2222-2222-2222-222222222222'),
  ('c3333333-3333-3333-3333-333333333333'),
  ('d4444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('a1111111-1111-1111-1111-111111111111', 'Parent A'),
  ('b2222222-2222-2222-2222-222222222222', 'Parent B'),
  ('c3333333-3333-3333-3333-333333333333', 'Device user A'),
  ('d4444444-4444-4444-4444-444444444444', 'Device user B');

insert into public.families (id, name, created_by) values
  ('faaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', 'a1111111-1111-1111-1111-111111111111'),
  ('fbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Family B', 'b2222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('faaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'a1111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('fbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'b2222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'faaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   'c3333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active'),
  ('dbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'fbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
   'd4444444-4444-4444-4444-444444444444', 'Device B', 'key-b', 'fp-b', 'active');

grant usage on schema extensions to authenticated;
grant execute on all functions in schema extensions to authenticated;

-- ---------------------------------------------------------------------------
-- the device's own upload still goes through the extracted core
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c3333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1('[
     {"event_id":"00000000-0000-0000-0000-000000000101","event_type":"SCREEN_ON","observed_at":"2026-12-06T10:00:00Z","payload":{}},
     {"event_id":"00000000-0000-0000-0000-000000000102","event_type":"SCREEN_OFF","observed_at":"2026-12-06T10:05:00Z","payload":{}}
   ]'::jsonb)) ->> 'accepted',
  '2',
  'the phone uploads through the same core as before');

-- The core itself takes a device id on trust, so no client may call it.
select extensions.throws_ok(
  $$select public.ingest_events_for_device('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '[]'::jsonb)$$,
  '42501',
  null,
  'the device-parameterised core is not executable by a client session');

-- ---------------------------------------------------------------------------
-- a parent carries the queue in
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_import_sneakernet_events_v1(
     'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
     '[
       {"event_id":"00000000-0000-0000-0000-000000000201","event_type":"NOTIFICATION_POSTED","observed_at":"2026-12-06T11:00:00Z","consent_category":"notifications","payload":{"package_name":"com.example.chat","text":"dinner at 7"}},
       {"event_id":"00000000-0000-0000-0000-000000000202","event_type":"LOCATION_SAMPLE","observed_at":"2026-12-06T11:05:00Z","consent_category":"location","payload":{"latitude":39.529632,"longitude":-119.813802}},
       {"event_id":"00000000-0000-0000-0000-000000000203","event_type":"APP_FOREGROUND_STARTED","observed_at":"2026-12-06T11:10:00Z","payload":{"package_name":"com.example.blocked"}}
     ]'::jsonb)) ->> 'accepted',
  '3',
  'a parent imports the events carried off an offline phone');

select extensions.is(
  (public.rpc_import_sneakernet_events_v1(
     'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
     '[{"event_id":"00000000-0000-0000-0000-000000000201","event_type":"NOTIFICATION_POSTED","observed_at":"2026-12-06T11:00:00Z","payload":{"package_name":"com.example.chat"}}]'::jsonb)) ->> 'accepted',
  '0',
  'importing the same bundle twice stores nothing twice');

-- Consent is not something a carrier can vouch for: without it the text is dropped.
-- KB-S0-1A3: read as the owner, because the API role has no direct SELECT on the diary.
reset role;

select extensions.is(
  (select payload ->> 'text'
     from public.device_events
    where device_id = 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and event_id = '00000000-0000-0000-0000-000000000201'),
  null,
  'notification text is not stored without consent, however it arrived');

select extensions.is(
  (select payload ->> 'precision'
     from public.device_events
    where device_id = 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and event_id = '00000000-0000-0000-0000-000000000202'),
  'coarse',
  'a position without precise consent is stored coarsened');

-- ---------------------------------------------------------------------------
-- a parent's own family is the whole authority they have
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"b2222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_import_sneakernet_events_v1(
      'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
      '[{"event_id":"00000000-0000-0000-0000-000000000301","event_type":"SCREEN_ON","observed_at":"2026-12-06T12:00:00Z","payload":{}}]'::jsonb)$$,
  'PT404',
  null,
  'another family''s device is refused as missing, not as forbidden');

select extensions.lives_ok(
  $$select public.rpc_import_sneakernet_events_v1(
      'dbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
      '[{"event_id":"00000000-0000-0000-0000-000000000302","event_type":"SCREEN_ON","observed_at":"2026-12-06T12:00:00Z","payload":{"package_name":"com.example.chat","text":"kept"}}]'::jsonb)$$,
  'a parent may import for their own device');

-- ---------------------------------------------------------------------------
-- the capture block list applies to the file path too
-- ---------------------------------------------------------------------------
reset role;
-- Written as the owner: the portal sets a block through an RPC, and this test is about
-- what the ingest does with one, not about how it is created.
insert into public.app_capture_blocks (device_id, package_name, blocked_by)
values ('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'com.example.blocked',
        'a1111111-1111-1111-1111-111111111111');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a1111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_import_sneakernet_events_v1(
     'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
     '[{"event_id":"00000000-0000-0000-0000-000000000401","event_type":"APP_FOREGROUND_STARTED","observed_at":"2026-12-06T13:00:00Z","payload":{"package_name":"com.example.blocked"}}]'::jsonb)) ->> 'blocked',
  '1',
  'a capture-blocked app is counted as blocked, not accepted');

-- KB-S0-1A3: read as the owner; the API role has no direct SELECT on the diary.
reset role;

select extensions.is(
  (select count(*)::int
     from public.device_events
    where device_id = 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and event_id = '00000000-0000-0000-0000-000000000401'),
  0,
  'a blocked app''s event is never written');

-- ---------------------------------------------------------------------------
-- malformed input is refused rather than half-imported
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_import_sneakernet_events_v1('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '{"not":"an array"}'::jsonb)$$,
  'PT400',
  null,
  'a batch that is not an array is refused');

select extensions.throws_ok(
  $$select public.rpc_import_sneakernet_events_v1(
      'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
      (select jsonb_agg(jsonb_build_object('event_id', gen_random_uuid(), 'event_type', 'SCREEN_ON', 'observed_at', now(), 'payload', '{}'::jsonb))
         from generate_series(1, 501)))$$,
  'PT413',
  null,
  'a bundle over the batch ceiling is refused');

-- ---------------------------------------------------------------------------
-- the policy that travels the other way
-- ---------------------------------------------------------------------------
reset role;

-- A revision to carry. The active key is reused when the database already has one, since
-- signing_keys allows exactly one active key at a time.
insert into public.signing_keys (key_id, public_key_pem, status)
select 'test-bundle-key', '-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n', 'active'
where not exists (select 1 from public.signing_keys where status = 'active');

insert into public.policies (family_id, device_id, created_by)
values ('faaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        'a1111111-1111-1111-1111-111111111111');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope,
  body_sha256, signature, signing_key_id, published_by)
select p.id, 'faaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
       1,
       '{"rules": {"apps": []}}'::jsonb,
       jsonb_build_object('signature', 'c2lnbmF0dXJl'),
       encode(extensions.digest('{"rules": {"apps": []}}'::jsonb::text, 'sha256'), 'hex'),
       'c2lnbmF0dXJl',
       (select key_id from public.signing_keys where status = 'active' limit 1),
       'a1111111-1111-1111-1111-111111111111'
from public.policies p
where p.device_id = 'daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

set local role authenticated;
set local request.jwt.claims = '{"sub":"a1111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_sneakernet_policy_v1('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'revision',
  '1',
  'a parent reads the revision a phone can carry home');

-- The point of computing the canonical text in SQL: it is the string the hash covers, so
-- a bundle built from it verifies on the phone instead of failing for invisible reasons.
select extensions.is(
  (public.rpc_sneakernet_policy_v1('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'sha256',
  encode(extensions.digest(
    (public.rpc_sneakernet_policy_v1('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'canonical',
    'sha256'), 'hex'),
  'the canonical text in the bundle is the text its hash covers');

select extensions.is(
  (public.rpc_sneakernet_policy_v1('daaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'signature',
  'c2lnbmF0dXJl',
  'the signature travels with the policy it signs');

reset role;
select * from extensions.finish();

rollback;
