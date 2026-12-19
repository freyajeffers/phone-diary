-- 27 — device rhythm: screen, lock, boot, and session length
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
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Rhythm Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000f1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Rhythm Device', 'k', 'fp-rhy', 'active');

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000f1',
   gen_random_uuid(),'UNLOCK', now() - interval '8 hours', now(), 'screen', '{}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000f1',
   gen_random_uuid(),'SCREEN_ON', now() - interval '2 hours', now(), 'screen', '{}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000f1',
   gen_random_uuid(),'SCREEN_OFF', now() - interval '90 minutes', now(), 'screen', '{}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000f1',
   gen_random_uuid(),'BOOT', now() - interval '9 hours', now(), 'usage', '{}', now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000f1',
   gen_random_uuid(),'APP_FOREGROUND_ENDED', now() - interval '1 hour', now(), 'usage',
   '{"package_name":"com.example.chat","label":"Chat","duration_seconds":3600}', now() + interval '72 hours');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_device_rhythm_v1('dddddddd-0000-0000-0000-0000000000f1', 7)) ->> 'unlocks',
  '1',
  'unlocks are counted');

select extensions.is(
  (public.rpc_device_rhythm_v1('dddddddd-0000-0000-0000-0000000000f1', 7)) ->> 'boots',
  '1',
  'a restart is counted, because it explains the gap after it');

select extensions.is(
  (public.rpc_device_rhythm_v1('dddddddd-0000-0000-0000-0000000000f1', 7))
    #>> '{longest_sessions,0,seconds}',
  '3600',
  'session length comes from the foreground-ended event');

select extensions.is(
  (public.rpc_device_rhythm_v1('dddddddd-0000-0000-0000-0000000000f1', 7))
    #>> '{longest_sessions,0,label}',
  'Chat',
  'the session names the app a parent recognises');

select extensions.is(
  (select count(*)
   from jsonb_array_elements(public.rpc_activity_v1('dddddddd-0000-0000-0000-0000000000f1', 50)) e
   where e ->> 'event_type' in ('UNLOCK', 'SCREEN_ON', 'SCREEN_OFF', 'BOOT')),
  4::bigint,
  'screen and lock events appear in the timeline');

select * from extensions.finish();

rollback;
