-- 20 — activity search: prefix, filters, windows, and an honest total
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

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
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Search Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000a1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Search Device', 'k', 'fp-search', 'active');

-- Screen and notification text is consent-gated at the table, so the
-- fixture has to grant it, exactly as a real device does.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000a1', 'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000a1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '2 hours', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"homework is due tomorrow"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000a1',
   gen_random_uuid(),'NOTIFICATION_POSTED', now() - interval '30 hours', now(), 'notification_text',
   '{"package_name":"com.example.shop","label":"Shop","title":"Delivery","text":"tracking number 12345"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000a1',
   gen_random_uuid(),'APP_FOREGROUND_STARTED', now() - interval '1 hour', now(), 'usage',
   '{"package_name":"com.example.chat","label":"Chat"}',
   now() + interval '72 hours');

-- 60 more, so a page smaller than the match count has to report the real total
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
select 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000a1',
       gen_random_uuid(),'NOTIFICATION_POSTED', now() - (i || ' minutes')::interval, now(),
       'notification_text', jsonb_build_object('package_name','com.bulk.app','text','revision notes ' || i),
       now() + interval '72 hours'
from generate_series(1, 60) i;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- search
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_search_events_v1('dddddddd-0000-0000-0000-0000000000a1', 'homew')) #>> '{results,0,title}',
  'Mum',
  'a prefix finds the word it starts');

select extensions.is(
  (public.rpc_search_events_v1('dddddddd-0000-0000-0000-0000000000a1', 'tracking number')) #>> '{results,0,label}',
  'Shop',
  'two words are both required');

select extensions.is(
  (public.rpc_search_events_v1(
     p_device => 'dddddddd-0000-0000-0000-0000000000a1', p_query => 'revision',
     p_limit => 10)) ->> 'total',
  '60',
  'the total counts every match, not just the page');

select extensions.is(
  jsonb_array_length(
    (public.rpc_search_events_v1(
       p_device => 'dddddddd-0000-0000-0000-0000000000a1', p_query => 'revision',
       p_limit => 10)) -> 'results'),
  10,
  'the page is limited to what was asked for');

select extensions.is(
  (public.rpc_search_events_v1(
     p_device => 'dddddddd-0000-0000-0000-0000000000a1', p_package => 'com.example.chat',
     p_type => 'APP_FOREGROUND_STARTED')) ->> 'total',
  '1',
  'filters combine, and find the app event rather than its notifications');

-- The chat app has two events: one an hour ago and one two hours ago. A
-- 90-minute window must return only the first.
select extensions.is(
  (public.rpc_search_events_v1(
     p_device => 'dddddddd-0000-0000-0000-0000000000a1',
     p_package => 'com.example.chat',
     p_from => now() - interval '90 minutes')) ->> 'total',
  '1',
  'a time window narrows to what happened inside it');

select extensions.ok(
  (public.rpc_search_events_v1('dddddddd-0000-0000-0000-0000000000a1', 'tracking') #>> '{results,0,snippet}')
    like '%<mark>tracking</mark>%',
  'the snippet marks the match, so a parent sees why it was returned');

-- A search box is not a place to be careful; punctuation must not be a 500.
select extensions.is(
  (public.rpc_search_events_v1('dddddddd-0000-0000-0000-0000000000a1', 'track(ing) & !stuff')) ->> 'total',
  '0',
  'punctuation is stripped rather than becoming a query syntax error');

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_search_events_v1('dddddddd-0000-0000-0000-0000000000a1', 'homework')$$,
  'PT404',
  null,
  'another family cannot search this phone');

select * from extensions.finish();

rollback;
