-- 23 — retention keeps what a blocked app already recorded
--
-- The block is about what happens next. Purging that app's history on a schedule
-- would make "stop recording this" quietly mean "forget what you saw", which is a
-- different and much larger promise than the one the parent made.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Retention Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000d1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Retention Device', 'k', 'fp-ret', 'active');

insert into public.app_capture_blocks (device_id, package_name, blocked_by)
values ('dddddddd-0000-0000-0000-0000000000d1', 'com.example.blocked',
        '11111111-1111-1111-1111-111111111111');

-- Both are past their expiry.
-- Text is consent-gated at the table; grant it as a device would.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000d1', 'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '30 days', now(), 'notification_text',
   '{"package_name":"com.example.blocked","text":"something already recorded"}',
   now() - interval '1 day'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000d1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '30 days', now(), 'notification_text',
   '{"package_name":"com.example.normal","text":"something that should expire"}',
   now() - interval '1 day');

reset role;

select extensions.is(
  (public.job_retention_v1()) ->> 'retained_for_blocked_apps',
  '1',
  'the job reports what it kept instead of deleting');

select extensions.is(
  (select count(*) from public.device_events
    where device_id = 'dddddddd-0000-0000-0000-0000000000d1'
      and payload ->> 'package_name' = 'com.example.blocked'),
  '1'::bigint,
  'an expired event from a blocked app is retained');

select extensions.is(
  (select count(*) from public.device_events
    where device_id = 'dddddddd-0000-0000-0000-0000000000d1'
      and payload ->> 'package_name' = 'com.example.normal'),
  '0'::bigint,
  'an expired event from any other app is still purged');

-- Lifting the block lets retention catch up on the next run.
delete from public.app_capture_blocks
 where device_id = 'dddddddd-0000-0000-0000-0000000000d1';

select extensions.is(
  ((public.job_retention_v1()) ->> 'device_events_offloaded')::int,
  1,
  'once the block is lifted, the next run offloads what it had been holding');

-- The point of offloading rather than deleting: the archive is the same diary.
set role authenticated;
set request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000d1', p_query => 'already')) ->> 'total',
  '1',
  'an offloaded event is still found by the same search');

select * from extensions.finish();

rollback;
