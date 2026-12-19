-- 15 — notification digest: grouped by conversation, latest content wins
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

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
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Digest Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000051', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Digest Device', 'k', 'fp-digest', 'active');

-- Three updates to one conversation, and one separate notification.
-- Text is consent-gated at the table; the fixture grants it as a device would.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000051', 'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000051',
   '00000000-0000-0000-0000-000000000201','NOTIFICATION_POSTED', now() - interval '30 minutes', now(),
   'notification_text',
   '{"package":"com.example.chat","notification_key":"k1","group_key":"chat","category":"msg","title":"Mum","text":"first"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000051',
   '00000000-0000-0000-0000-000000000202','NOTIFICATION_POSTED', now() - interval '20 minutes', now(),
   'notification_text',
   '{"package":"com.example.chat","notification_key":"k1","group_key":"chat","category":"msg","title":"Mum","text":"second"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000051',
   '00000000-0000-0000-0000-000000000203','NOTIFICATION_POSTED', now() - interval '10 minutes', now(),
   'notification_text',
   '{"package":"com.example.chat","notification_key":"k1","group_key":"chat","category":"msg","title":"Mum","text":"third"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000051',
   '00000000-0000-0000-0000-000000000204','NOTIFICATION_POSTED', now() - interval '5 minutes', now(),
   'notifications',
   '{"package":"com.example.mail","notification_key":"k2","group_key":null,"category":"email"}',
   now() + interval '72 hours');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
select extensions.is(
  jsonb_array_length(public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051')),
  2,
  'three updates to one conversation collapse into one entry');

select extensions.is(
  (select e ->> 'updates' from jsonb_array_elements(
     public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051')) e
   where e ->> 'notification_key' = 'k1'),
  '3',
  'the entry says how many times the notification changed');

select extensions.is(
  (select e #>> '{latest,text}' from jsonb_array_elements(
     public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051')) e
   where e ->> 'notification_key' = 'k1'),
  'third',
  'the newest payload is the one shown');

select extensions.is(
  (select e ->> 'notification_key' from jsonb_array_elements(
     public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051')) e
   limit 1),
  'k2',
  'entries are ordered by most recent activity');

select extensions.throws_ok(
  $$select public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051', 0)$$,
  'PT400',
  null,
  'a nonsense limit is refused');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_read_diary_v1('dddddddd-0000-0000-0000-000000000051')$$,
  'PT404',
  null,
  'another family gets a bare not-found');

select * from extensions.finish();

rollback;
