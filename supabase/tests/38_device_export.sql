-- 38 — the child's own copy of the diary
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

-- ---------------------------------------------------------------------------
-- fixtures: one family, two phones, one parent
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),   -- parent
  ('77777777-7777-7777-7777-777777777777'),   -- child A's account (device A, viewer role)
  ('88888888-8888-8888-8888-888888888888');   -- child B's account (device B)

insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent'),
  ('77777777-7777-7777-7777-777777777777', 'Child A'),
  ('88888888-8888-8888-8888-888888888888', 'Child B');

insert into public.families (id, name, created_by, timezone) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Export Family',
   '66666666-6666-6666-6666-666666666666', 'America/Los_Angeles');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666', 'owner', 'active'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '77777777-7777-7777-7777-777777777777', 'viewer', 'active'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '88888888-8888-8888-8888-888888888888', 'viewer', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id) values
  ('dddddddd-0000-0000-0000-0000000000a1', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '77777777-7777-7777-7777-777777777777', 'Phone A', 'k', 'fp-a', 'active',
   'install-a'),
  ('dddddddd-0000-0000-0000-0000000000b1', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '88888888-8888-8888-8888-888888888888', 'Phone B', 'k', 'fp-b', 'active',
   'install-b');

-- Inside the window, plus one row deliberately outside it.
insert into public.device_events
  (id, family_id, device_id, event_id, event_type, observed_at, recorded_at, status,
   consent_category, retention_expires_at, payload) values
  ('e0000000-0000-0000-0000-00000000000a', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   'dddddddd-0000-0000-0000-0000000000a1', 'e1111111-1111-1111-1111-111111111111', 'NOTIFICATION_POSTED', now() - interval '2 hours',
   now() - interval '2 hours', 'observed', 'notification_text',
   now() + interval '30 days',
   '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"home by six"}'),
  ('e0000000-0000-0000-0000-00000000000b', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   'dddddddd-0000-0000-0000-0000000000a1', 'e2222222-2222-2222-2222-222222222222', 'LOCATION_SAMPLE', now() - interval '1 hour',
   now() - interval '1 hour', 'observed', 'location',
   now() + interval '30 days',
   '{"latitude":39.5,"longitude":-119.8,"precision":"coarse"}'),
  ('e0000000-0000-0000-0000-00000000000c', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   'dddddddd-0000-0000-0000-0000000000a1', 'e3333333-3333-3333-3333-333333333333', 'APP_FOREGROUND_STARTED',
   now() - interval '30 days', now() - interval '30 days', 'observed', null,
   now() + interval '30 days',
   '{"package_name":"com.example.chat"}'),
  ('e0000000-0000-0000-0000-00000000000d', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   'dddddddd-0000-0000-0000-0000000000b1', 'e4444444-4444-4444-4444-444444444444', 'NOTIFICATION_POSTED', now() - interval '1 hour',
   now() - interval '1 hour', 'observed', 'notification_text',
   now() + interval '30 days',
   '{"package_name":"com.other.app","label":"Other","title":"Nobody","text":"not yours"}');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- phone A exports: its own events, and only those
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.is(
  (public.rpc_export_device_events_v1() ->> 'count'),
  '2',
  'the default window returns the phone''s two recent events');

select extensions.is(
  (public.rpc_export_device_events_v1() ->> 'device_id'),
  'dddddddd-0000-0000-0000-0000000000a1',
  'the export is scoped to the caller''s own phone');

select extensions.is(
  (select bool_and(r ->> 'event_id' in ('e1111111-1111-1111-1111-111111111111','e2222222-2222-2222-2222-222222222222'))
   from jsonb_array_elements(public.rpc_export_device_events_v1() -> 'rows') r),
  true,
  'another phone''s events are not in the file');

select extensions.is(
  (public.rpc_export_device_events_v1() -> 'rows' -> 0 ->> 'package'),
  'com.example.chat',
  'payload fields are flattened into the same columns the parent''s export uses');

select extensions.is(
  (public.rpc_export_device_events_v1(p_limit => 1) ->> 'count'),
  '1',
  'the limit is honoured');

select extensions.is(
  (public.rpc_export_device_events_v1(now() - interval '90 days', now()) ->> 'count'),
  '3',
  'a wider window reaches back further — the old row is theirs too');

-- ---------------------------------------------------------------------------
-- refusals
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_export_device_events_v1(now(), now() - interval '1 hour')$$,
  'PT400', 'VALIDATION_FAILED',
  'a window that ends before it starts is refused, not silently empty');

select extensions.throws_ok(
  $$select public.rpc_export_device_events_v1(now() - interval '1 day', now(), 0)$$,
  'PT400', 'VALIDATION_FAILED',
  'a zero limit is refused');

set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_export_device_events_v1()$$,
  'PT403', 'FORBIDDEN',
  'a parent token cannot use the device export, even for their own family');

select * from extensions.finish();
rollback;
