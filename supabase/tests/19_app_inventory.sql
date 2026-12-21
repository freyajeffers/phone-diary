-- 19 — app inventory: reported by the device, chosen by the parent
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(19);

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
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Apps Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000091', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Apps Device', 'k', 'fp-apps', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- A report is signed evidence: the phone signs the canonical digest of the list
-- it sends, so the fixture calls the RPC the same way a phone does.
\i lib/signed_inventory_fixtures.psql

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

-- ---------------------------------------------------------------------------
-- the device reports
-- ---------------------------------------------------------------------------
select extensions.is(
  (pg_temp.report_signed(
     '[
        {"package":"com.example.chat","label":"Chat","version_name":"1.2","is_system":false},
        {"package":"com.example.game","label":"Game","version_name":"3.0","is_system":false}
      ]'::jsonb)) ->> 'installed',
  '2',
  'two apps are reported');

select extensions.is(
  (pg_temp.report_signed(
     '[{"package":"com.example.chat","label":"Chat","version_name":"1.3","is_system":false}]'::jsonb)) ->> 'removed',
  '1',
  'an app missing from the next report is marked removed');

-- Inspecting the table needs the owner: clients get no SELECT on device_apps,
-- which is the point of only offering it through an RPC.
reset role;

select extensions.is(
  (select removed_at is not null from public.device_apps
    where device_id = 'dddddddd-0000-0000-0000-000000000091'
      and package_name = 'com.example.game'),
  true,
  'the removal is recorded rather than deleted');

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';


select extensions.is(
  (pg_temp.report_signed(
     '[
        {"package":"com.example.chat","label":"Chat","version_name":"1.3","is_system":false},
        {"package":"com.example.game","label":"Game","version_name":"3.1","is_system":false}
      ]'::jsonb)) ->> 'installed',
  '2',
  'a reinstalled app is present again');

reset role;

select extensions.is(
  (select removed_at is null from public.device_apps
    where device_id = 'dddddddd-0000-0000-0000-000000000091'
      and package_name = 'com.example.game'),
  true,
  'reinstalling clears the removal flag');

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';


-- ---------------------------------------------------------------------------
-- the parent reads
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(public.rpc_device_apps_v1('dddddddd-0000-0000-0000-000000000091')),
  2,
  'the parent sees the list to choose from');

select extensions.is(
  (public.rpc_device_apps_v1('dddddddd-0000-0000-0000-000000000091') -> 0 ->> 'label'),
  'Chat',
  'the label comes from the device, so a parent can recognise the app');

-- ---------------------------------------------------------------------------
-- quarantine: a new app waits for a parent's approval
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (pg_temp.report_signed(
     '[
        {"package":"com.example.chat","label":"Chat","version_name":"1.3","is_system":false},
        {"package":"com.example.game","label":"Game","version_name":"3.1","is_system":false},
        {"package":"com.example.new","label":"New","version_name":"0.1","is_system":false,"quarantined":true}
      ]'::jsonb)) ->> 'installed',
  '3',
  'a quarantined app is still part of the inventory');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (select app ->> 'quarantined'
     from jsonb_array_elements(public.rpc_device_apps_v1('dddddddd-0000-0000-0000-000000000091')) app
    where app ->> 'package' = 'com.example.new'),
  'true',
  'the parent is told which app is waiting for approval');

select extensions.is(
  (select app ->> 'quarantined'
     from jsonb_array_elements(public.rpc_device_apps_v1('dddddddd-0000-0000-0000-000000000091')) app
    where app ->> 'package' = 'com.example.chat'),
  'false',
  'an app that was never quarantined reads as not quarantined');

reset role;

create temp table quarantine_seen as
  select quarantined_at from public.device_apps
   where device_id = 'dddddddd-0000-0000-0000-000000000091'
     and package_name = 'com.example.new';

select extensions.isnt(
  (select quarantined_at from quarantine_seen),
  null,
  'the suspension time is recorded on the inventory row');

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select pg_temp.report_signed(
   '[
      {"package":"com.example.chat","label":"Chat","version_name":"1.3","is_system":false},
      {"package":"com.example.game","label":"Game","version_name":"3.1","is_system":false},
      {"package":"com.example.new","label":"New","version_name":"0.1","is_system":false,"quarantined":true}
    ]'::jsonb);

reset role;

select extensions.is(
  (select quarantined_at from public.device_apps
    where device_id = 'dddddddd-0000-0000-0000-000000000091'
      and package_name = 'com.example.new')
    = (select quarantined_at from quarantine_seen),
  true,
  'a repeated report does not restart the waiting clock');

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

-- Approval is the phone's next report saying so; it is also what an older client that
-- never heard of the column sends, which is why an absent flag clears the state.
select pg_temp.report_signed(
   '[
      {"package":"com.example.chat","label":"Chat","version_name":"1.3","is_system":false},
      {"package":"com.example.game","label":"Game","version_name":"3.1","is_system":false},
      {"package":"com.example.new","label":"New","version_name":"0.1","is_system":false}
    ]'::jsonb);

reset role;

select extensions.is(
  (select quarantined_at from public.device_apps
    where device_id = 'dddddddd-0000-0000-0000-000000000091'
      and package_name = 'com.example.new'),
  null::timestamptz,
  'an approved app is no longer waiting');

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- activity
-- ---------------------------------------------------------------------------
reset role;

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000091',
   gen_random_uuid(),'APP_FOREGROUND_STARTED', now() - interval '10 minutes', now(),
   'usage', '{"package_name":"com.example.chat","label":"Chat"}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000091',
   gen_random_uuid(),'APP_INSTALLED', now() - interval '8 minutes', now(),
   'usage', '{"package_name":"com.example.new","label":"New"}', now() + interval '72 hours');

set local role authenticated;

select extensions.is(
  (public.rpc_app_digest_v1('dddddddd-0000-0000-0000-000000000091', 7) -> 0 ->> 'opens'),
  '1',
  'opens are counted per app');

select extensions.is(
  jsonb_array_length(public.rpc_activity_v1('dddddddd-0000-0000-0000-000000000091', 10)),
  2,
  'the timeline interleaves app events');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_device_apps_v1('dddddddd-0000-0000-0000-000000000091')$$,
  'PT404',
  null,
  'another family cannot enumerate this phone');

-- ---------------------------------------------------------------------------
-- the signature is what admits a row: the guard is not bypassed by omitting it
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';
reset role;

-- A direct write with no batch proof: the older state-machine guard refuses it.
select extensions.throws_ok(
  $$insert into public.device_apps (device_id, package_name, label)
    values ('dddddddd-0000-0000-0000-000000000091', 'com.example.unsigned', 'Unsigned')$$,
  'PT403', 'DEVICE_SIGNED_ONLY',
  'an inventory row cannot be written without naming a device batch');

-- A direct write that names a proof but carries no signature material.
select extensions.throws_ok(
  $$insert into public.device_apps (device_id, package_name, label, sync_proof_id)
    values ('dddddddd-0000-0000-0000-000000000091', 'com.example.unsigned', 'Unsigned',
            (select id from public.device_sync_proofs
              where device_id = 'dddddddd-0000-0000-0000-000000000091'
              order by received_at desc limit 1))$$,
  'PT422', 'INVALID_RECORD_SIGNATURE',
  'and naming a batch without its signature is refused too');

-- A report whose proof digest does not cover the list it sent: the server
-- recomputes the digest, so a signature over a different list cannot be replayed.
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_report_apps_v1(
      '[{"package":"com.example.replay","label":"Replay","version_name":"1.0","is_system":false}]'::jsonb,
      jsonb_build_object(
        'proof_signature', repeat('s', 64),
        'device_key_fingerprint', (select key_fingerprint from public.devices where id = 'dddddddd-0000-0000-0000-000000000091'),
        'signed_payload_sha256', repeat('0', 64),
        'signed_row_count', 1))$$,
  'PT400', 'PROOF_MISMATCH',
  'a proof that does not cover the batch is refused before a row is written');

select * from extensions.finish();

rollback;