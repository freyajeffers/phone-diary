-- 26 — statistics: the week as a parent reads it, in the child's timezone
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Other parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Stats Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, timezone)
values ('dddddddd-0000-0000-0000-0000000000d1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Stats Device', 'k', 'fp-stats', 'active',
        'America/Los_Angeles');

-- An inventory row names the device batch it arrived in (R7-02), so the fixture makes one.
insert into public.device_sync_proofs (family_id, device_id, batch_sha256)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        'dddddddd-0000-0000-0000-0000000000d1',
        encode(extensions.digest('stats-apps-fixture', 'sha256'), 'hex'));

insert into public.device_apps (device_id, package_name, label, sync_proof_id)
values ('dddddddd-0000-0000-0000-0000000000d1', 'com.example.chat', 'Chat',
        (select id from public.device_sync_proofs
          where device_id = 'dddddddd-0000-0000-0000-0000000000d1'));

insert into public.app_capture_blocks (device_id, package_name, blocked_by)
values ('dddddddd-0000-0000-0000-0000000000d1', 'com.example.bank', '11111111-1111-1111-1111-111111111111');

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '2 hours', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"dinner"}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
   gen_random_uuid(),'APP_FOREGROUND_STARTED', now() - interval '1 hour', now(), 'usage',
   '{"package_name":"com.example.chat","label":"Chat"}', now() + interval '72 hours'),
  -- yesterday, so there are two days in the window
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
   gen_random_uuid(),'APP_FOREGROUND_STARTED', now() - interval '26 hours', now(), 'usage',
   '{"package_name":"com.example.chat","label":"Chat"}', now() + interval '72 hours');

insert into public.usage_buckets (family_id, device_id, local_date, package_name, foreground_seconds)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
        (now() at time zone 'America/Los_Angeles')::date, 'com.example.chat', 1800),
       ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
        (now() at time zone 'America/Los_Angeles')::date - 1, 'com.example.chat', 900);

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) ->> 'timezone',
  'America/Los_Angeles',
  'the stats are reported in the child''s timezone, not the server''s');

select extensions.is(
  jsonb_array_length((public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) -> 'daily') >= 2,
  true,
  'each day with activity is its own row');

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) #>> '{mix,notifications}',
  '1',
  'the mix counts notifications');

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) #>> '{mix,app_opens}',
  '2',
  'the mix counts app opens');

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) #>> '{top_apps,0,label}',
  'Chat',
  'per-app time joins the device''s own label');

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) #>> '{top_apps,0,seconds}',
  '2700',
  'per-app time is summed across the window');

select extensions.is(
  (public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)) #>> '{health,blocked_apps}',
  '1',
  'health reports how many apps the parent excluded');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_device_stats_v1('dddddddd-0000-0000-0000-0000000000d1', 7)$$,
  'PT404',
  null,
  'another family cannot read these stats');

select * from extensions.finish();

rollback;
