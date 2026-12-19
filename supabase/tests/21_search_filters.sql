-- 21 — search filters and fuzzy matching
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Other parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Filter Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000b1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Filter Device', 'k', 'fp-filter', 'active');

-- Screen and notification text is consent-gated at the table, so the
-- fixture has to grant it, exactly as a real device does.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000b1', 'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000b1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '1 hour', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","channel_id":"messages","title":"Mum","text":"homework is due tomorrow"}',
   now() + interval '72 hours'),
  -- no text: consent was not granted for this one
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000b1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '3 hours', now(), 'notifications',
   '{"package_name":"com.example.shop","label":"Shop","channel_id":"orders","title":"Parcel","actions":["Track"]}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000b1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '5 days', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","channel_id":"messages","title":"Mum","text":"dentist appointment"}',
   now() + interval '72 hours');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'homework dentist', p_mode => 'any')) ->> 'total',
  '2',
  'any: one matching word is enough');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'homework dentist', p_mode => 'all')) ->> 'total',
  '0',
  'all: every word must appear, so the default is stricter than any');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'homework', p_negate => array['dentist'])) ->> 'total',
  '1',
  'a negated word excludes rather than requires');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_channel => 'orders')) ->> 'total',
  '1',
  'a channel narrows to notifications on that channel');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_has_text => false)) ->> 'total',
  '1',
  'only the notification without consented text matches has_text=false');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'homewrk', p_mode => 'fuzzy')) ->> 'total',
  '1',
  'fuzzy finds the row from a misspelling');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'homewrk', p_mode => 'fuzzy',
     p_package => 'com.example.shop')) ->> 'total',
  '0',
  'fuzzy still respects the app filter, so it is not a full scan of the diary');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000b1',
     p_query => 'parcel', p_mode => 'any')) ->> 'mode',
  'any',
  'the response says which mode was used');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_search_events_v2('dddddddd-0000-0000-0000-0000000000b1', 'homework')$$,
  'PT404',
  null,
  'another family cannot search this phone');

select * from extensions.finish();

rollback;
