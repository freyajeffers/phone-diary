-- 13 — notification text is gated, and the gate is enforced server-side
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Consent Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000031', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Consent Device', 'k', 'fp-consent', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';
select public.rpc_report_capabilities_v1('[
  {"capability":"notification_access","state":"granted"}
]'::jsonb);

-- ---------------------------------------------------------------------------
-- without consent, text never lands
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '00000000-0000-0000-0000-000000000101',
      'event_type', 'NOTIFICATION_POSTED',
      -- built from now(): a literal timestamp drifts out of the ingest window
      'observed_at', now() - interval '1 minute',
      'payload', jsonb_build_object('package', 'com.example.chat',
                                    'title', 'Mum', 'text', 'dinner at 7',
                                    'big_text', 'dinner at 7', 'sub_text', 'home'))))
   ) ->> 'notification_text_allowed',
  'false',
  'the server reports that text is not allowed');

-- KB-S0-1A3: the API role has no direct SELECT on `device_events` any more, so "what got
-- stored" is read as the owner. The stripping this checks is a trigger, not a policy.
reset role;

select extensions.is(
  (select payload ? 'text' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000101'),
  false,
  'text is stripped from the stored event');

select extensions.is(
  (select payload ?| array['title', 'text', 'big_text', 'sub_text']
   from public.device_events
   where event_id = '00000000-0000-0000-0000-000000000101'),
  false,
  'all notification text fields are stripped without consent');

select extensions.is(
  (select payload ->> 'package' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000101'),
  'com.example.chat',
  'the rest of the event survives, so the record does not look empty');

-- ---------------------------------------------------------------------------
-- the device records consent; text then lands
-- ---------------------------------------------------------------------------
set local role authenticated;

select extensions.is(
  public.rpc_record_consent_v1('notification_text', true, 1, 'onboarding') ->> 'enabled',
  'true',
  'the device can record a consent grant');

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '00000000-0000-0000-0000-000000000102',
      'event_type', 'NOTIFICATION_POSTED',
      'observed_at', now() - interval '1 minute',
      'payload', jsonb_build_object('package', 'com.example.chat',
                                    'title', 'Mum', 'text', 'dinner at 7',
                                    'big_text', 'dinner at 7', 'sub_text', 'home'))))
   ) ->> 'notification_text_allowed',
  'true',
  'consent flips the gate');

reset role;

select extensions.is(
  (select payload ->> 'text' from public.device_events
    where event_id = '00000000-0000-0000-0000-000000000102'),
  'dinner at 7',
  'with consent, the text is stored');

set local role authenticated;

-- ---------------------------------------------------------------------------
-- consent is enable-only; native permission loss is handled as a capability gap
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('notification_text', false, 1, 'settings')$$,
  'PT409', 'CONSENT_REVOCATION_NOT_ALLOWED',
  'consent cannot be withdrawn through the device RPC');

select extensions.is(
  (select count(*)::int from public.permission_consents
    where device_id = 'dddddddd-0000-0000-0000-000000000031' and category = 'notification_text'),
  1,
  'a rejected withdrawal does not append a disabled consent row');

select * from extensions.finish();

rollback;
