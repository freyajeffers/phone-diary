-- 04 — ingest: events, usage, heartbeat, sync envelope, per-device chain
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(13);

-- ---------------------------------------------------------------------------
-- fixtures: two families, each with a parent and an enrolled device
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('22222222-2222-2222-2222-222222222222', 'Parent B'),
  ('33333333-3333-3333-3333-333333333333', 'Device user A'),
  ('44444444-4444-4444-4444-444444444444', 'Device user B');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Family B', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active'),
  ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
   '44444444-4444-4444-4444-444444444444', 'Device B', 'key-b', 'fp-b', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- as device A
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

-- The ingest boundary judges observed_at against now() (refused outside a 30-day
-- floor and a 5-minute ceiling), so a fixed timestamp is a time bomb that fails the
-- suite a month after it was written. Build every event relative to the run instead.
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id','00000000-0000-0000-0000-000000000001','event_type','APP_FOREGROUND_STARTED','observed_at', now() - interval '61 minutes','payload', jsonb_build_object('package_name','com.example.one')),
     jsonb_build_object('event_id','00000000-0000-0000-0000-000000000002','event_type','APP_FOREGROUND_ENDED','observed_at', now() - interval '56 minutes','payload', jsonb_build_object('package_name','com.example.one')),
     jsonb_build_object('event_id','00000000-0000-0000-0000-000000000003','event_type','SCREEN_OFF','observed_at', now() - interval '55 minutes','payload', '{}'::jsonb)
   ))) ->> 'accepted',
  '3',
  'three events accepted');

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object('event_id','00000000-0000-0000-0000-000000000001','event_type','APP_FOREGROUND_STARTED','observed_at', now() - interval '61 minutes','payload', jsonb_build_object('package_name','com.example.one'))
   ))) ->> 'accepted',
  '0',
  'replaying an event id is a silent no-op');

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1((
      select jsonb_agg(jsonb_build_object(
        'event_id', gen_random_uuid(), 'event_type', 'SCREEN_ON',
        'observed_at', now(), 'payload', '{}'::jsonb))
      from generate_series(1, 501)))$$,
  'PT413',
  null,
  'a batch over 500 events is rejected');

select extensions.is(
  (public.rpc_ingest_usage_v1(jsonb_build_array(
     jsonb_build_object('local_date', to_char(now(), 'YYYY-MM-DD'), 'package_name','com.example.one','foreground_seconds',100,'completeness','partial')
   ))) ->> 'accepted',
  '1',
  'usage bucket accepted');

select extensions.is(
  (public.rpc_ingest_usage_v1(jsonb_build_array(
     jsonb_build_object('local_date', to_char(now(), 'YYYY-MM-DD'), 'package_name','com.example.one','foreground_seconds',250,'completeness','complete')
   ))) ->> 'accepted',
  '1',
  're-reporting a bucket updates rather than duplicates');

select extensions.is(
  (public.rpc_sync_v1(jsonb_build_object(
     'cycle_id', '00000000-0000-0000-0000-0000000000aa',
     'events', jsonb_build_array(jsonb_build_object('event_id','00000000-0000-0000-0000-000000000004','event_type','HEARTBEAT_COMPLETED','observed_at', now() - interval '20 minutes','payload', '{}'::jsonb)),
     'usage', jsonb_build_array(jsonb_build_object('local_date', to_char(now(), 'YYYY-MM-DD'), 'package_name','com.example.two','foreground_seconds',60)),
     'heartbeat', jsonb_build_object('app_version','0.1.1')
   ))) #>> '{events,accepted}',
  '1',
  'sync envelope ingests its event collection');

select extensions.is(
  (public.rpc_sync_v1(jsonb_build_object(
     'cycle_id', '00000000-0000-0000-0000-0000000000bb',
     'usage', jsonb_build_array(jsonb_build_object('local_date', to_char(now(), 'YYYY-MM-DD'), 'package_name','com.example.three','foreground_seconds',30))
   ))) #>> '{usage,accepted}',
  '1',
  'sync envelope ingests its usage collection');

select extensions.is(
  (public.rpc_sync_v1('{"cycle_id":"00000000-0000-0000-0000-0000000000cc"}'::jsonb))
    #>> '{policy,revision}',
  '0',
  'sync returns the current policy revision even when none is published');

-- ---------------------------------------------------------------------------
-- isolation and chain
-- ---------------------------------------------------------------------------
-- KB-S0-1A3 revoked the API role's direct SELECT on `device_events`, so isolation is no
-- longer *observed* through the table: it is enforced twice over. The view/table read is
-- refused outright (there is no direct read to leak through), and the audited reader the
-- portal actually uses refuses a device because it wants a parent. Both are pinned here
-- because a grant that came back would be invisible through the RPC alone.
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$ select count(*) from public.device_events $$,
  '42501', null,
  'device B has no direct read of the diary at all');

select extensions.throws_ok(
  $$ select public.rpc_read_export_v1('dddddddd-dddd-dddd-dddd-dddddddddddd') $$,
  'PT404', 'NOT_FOUND',
  'and the audited reader will not hand a device the family''s events');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(public.rpc_read_export_v1('dddddddd-dddd-dddd-dddd-dddddddddddd')),
  4,
  'the parent sees all four events for the device, through the audited reader');

reset role;

select extensions.is(
  (select (public.verify_device_chain('dddddddd-dddd-dddd-dddd-dddddddddddd')) ->> 'broken'),
  '0',
  'the per-device chain verifies with no breaks');

select extensions.is(
  (select (public.verify_device_chain('dddddddd-dddd-dddd-dddd-dddddddddddd')) ->> 'entries'),
  '4',
  'the chain covers every stored event');

select * from extensions.finish();

rollback;
