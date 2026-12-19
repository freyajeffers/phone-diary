-- 80 — consent/capability redaction and device export audit.
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
select extensions.plan(20);

insert into auth.users (id) values
  ('80000000-0000-0000-0000-000000000001'),
  ('80000000-0000-0000-0000-000000000002'),
  ('80000000-0000-0000-0000-000000000003'),
  ('80000000-0000-0000-0000-000000000004'),
  ('80000000-0000-0000-0000-000000000005'),
  ('80000000-0000-0000-0000-000000000006'),
  ('80000000-0000-0000-0000-000000000007'),
  ('80000000-0000-0000-0000-000000000008'),
  ('80000000-0000-0000-0000-000000000009');
insert into public.users (id, display_name) values
  ('80000000-0000-0000-0000-000000000001', 'CONSENT Owner'),
  ('80000000-0000-0000-0000-000000000002', 'CONSENT Parent'),
  ('80000000-0000-0000-0000-000000000003', 'CONSENT Child'),
  ('80000000-0000-0000-0000-000000000004', 'CONSENT Stranger'),
  ('80000000-0000-0000-0000-000000000005', 'CONSENT SMS Owner'),
  ('80000000-0000-0000-0000-000000000006', 'CONSENT 11'),
  ('80000000-0000-0000-0000-000000000007', 'CONSENT 12'),
  ('80000000-0000-0000-0000-000000000008', 'CONSENT 13'),
  ('80000000-0000-0000-0000-000000000009', 'CONSENT 15');
insert into public.families (id, name, created_by, timezone)
values ('80000000-0000-0000-0000-000000000010', 'CONSENT Family',
        '80000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000002', 'parent', 'active');

-- 11: screen_text consent on, accessibility denied -> must strip.
-- 12: screen_text consent on, accessibility granted -> must retain.
-- 13: notification_text on, sms_text off -> SMS stripped, notification retained.
-- 14: sms_text on, sms granted -> SMS retained.
-- 15: sms_text on, sms denied -> SMS stripped.
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('80000000-0000-0000-0000-000000000011', '80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000006', 'CONSENT 11', 'key-11', 'fp-11', 'active'),
  ('80000000-0000-0000-0000-000000000012', '80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000007', 'CONSENT 12', 'key-12', 'fp-12', 'active'),
  ('80000000-0000-0000-0000-000000000013', '80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000008', 'CONSENT 13', 'key-13', 'fp-13', 'active'),
  ('80000000-0000-0000-0000-000000000014', '80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000005', 'CONSENT 14', 'key-14', 'fp-14', 'active'),
  ('80000000-0000-0000-0000-000000000015', '80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000009', 'CONSENT 15', 'key-15', 'fp-15', 'active');

insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source)
values
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000011',
   'screen_text', 1, true, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000012',
   'screen_text', 1, true, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000013',
   'notification_text', 1, true, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000013',
   'sms_text', 1, false, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000014',
   'sms_text', 1, true, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000014',
   'notification_text', 1, true, 'settings'),
  ('80000000-0000-0000-0000-000000000010', '80000000-0000-0000-0000-000000000015',
   'sms_text', 1, true, 'settings');

insert into public.device_capabilities (device_id, capability, state, checked_at) values
  ('80000000-0000-0000-0000-000000000011', 'accessibility', 'denied', now()),
  ('80000000-0000-0000-0000-000000000012', 'accessibility', 'granted', now()),
  ('80000000-0000-0000-0000-000000000013', 'notification_access', 'granted', now()),
  ('80000000-0000-0000-0000-000000000014', 'sms', 'granted', now()),
  ('80000000-0000-0000-0000-000000000015', 'sms', 'denied', now());

-- Direct helper checks, including the missing-capability fallback.
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000011', 'SCREEN_TEXT',
    '{"screen_text":"secret","snapshot":{"v":"pd.screen_snapshot.v1"}}'::jsonb, null),
  true, 'denied accessibility strips screen text even with consent on');
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000012', 'SCREEN_TEXT',
    '{"screen_text":"secret","snapshot":{"v":"pd.screen_snapshot.v1"}}'::jsonb, null),
  false, 'granted accessibility retains screen text');
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000013', 'SMS_MESSAGE',
    '{"address":"+155****0001","text":"sms body"}'::jsonb, null),
  true, 'sms_text off strips SMS body even with notification_text on');
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000014', 'SMS_MESSAGE',
    '{"address":"+155****0001","text":"sms body"}'::jsonb, null),
  false, 'sms_text on and sms granted retains SMS body');
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000015', 'SMS_MESSAGE',
    '{"address":"+155****0001","text":"sms body"}'::jsonb, null),
  true, 'denied sms capability strips SMS body despite consent');
select extensions.is(
  public.pd_content_should_strip(
    '80000000-0000-0000-0000-000000000013', 'NOTIFICATION_POSTED',
    '{"title":"New mail","text":"notification body"}'::jsonb, null),
  false, 'notification_text on and notification_access granted retains notification text');

-- Batch ingest path.
select public.ingest_events_for_device('80000000-0000-0000-0000-000000000011', '[
  {"event_id":"80000000-0000-0000-0000-000000000101","event_type":"SCREEN_TEXT",
   "schema_version":1,"observed_at":"2026-12-18T00:00:00Z",
   "payload":{"package_name":"com.test","screen_text":"secret",
              "snapshot":{"v":"pd.screen_snapshot.v1","x":1}}}
]'::jsonb);
select public.ingest_events_for_device('80000000-0000-0000-0000-000000000012', '[
  {"event_id":"80000000-0000-0000-0000-000000000102","event_type":"SCREEN_TEXT",
   "schema_version":1,"observed_at":"2026-12-18T00:01:00Z",
   "payload":{"package_name":"com.test","screen_text":"kept",
              "snapshot":{"v":"pd.screen_snapshot.v1","x":2}}}
]'::jsonb);
select public.ingest_events_for_device('80000000-0000-0000-0000-000000000013', '[
  {"event_id":"80000000-0000-0000-0000-000000000103","event_type":"SMS_MESSAGE",
   "schema_version":1,"observed_at":"2026-12-18T00:02:00Z",
   "payload":{"package_name":"com.test","address":"+155****0001","text":"sms body"}},
  {"event_id":"80000000-0000-0000-0000-000000000104","event_type":"NOTIFICATION_POSTED",
   "schema_version":1,"observed_at":"2026-12-18T00:03:00Z",
   "payload":{"package_name":"com.test","title":"New mail","text":"notification body"}}
]'::jsonb);
select public.ingest_events_for_device('80000000-0000-0000-0000-000000000014', '[
  {"event_id":"80000000-0000-0000-0000-000000000105","event_type":"SMS_MESSAGE",
   "schema_version":1,"observed_at":"2026-12-18T00:04:00Z",
   "payload":{"package_name":"com.test","address":"+155****0001","text":"kept sms"}}
]'::jsonb);
select public.ingest_events_for_device('80000000-0000-0000-0000-000000000015', '[
  {"event_id":"80000000-0000-0000-0000-000000000106","event_type":"SMS_MESSAGE",
   "schema_version":1,"observed_at":"2026-12-18T00:05:00Z",
   "payload":{"package_name":"com.test","address":"+155****0001","text":"denied sms"}}
]'::jsonb);

select extensions.is(
  (select payload ->> 'screen_text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000101'),
  null, 'ingest strips screen text when accessibility is denied');
select extensions.is(
  (select payload ->> 'snapshot' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000101'),
  null, 'ingest strips the snapshot when accessibility is denied');
select extensions.is(
  (select payload ->> 'screen_text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000102'),
  'kept', 'ingest retains screen text when accessibility is granted');
select extensions.is(
  (select payload ->> 'text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000103'),
  null, 'ingest strips SMS text when sms_text is off');
select extensions.is(
  (select payload ->> 'text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000104'),
  'notification body', 'ingest retains notification text when notification_text is on');
select extensions.is(
  (select payload ->> 'text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000105'),
  'kept sms', 'ingest retains SMS text when sms_text and sms are granted');
select extensions.is(
  (select payload ->> 'text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000106'),
  null, 'ingest strips SMS text when sms capability is denied');

-- Direct INSERT bypasses ingest but still hits the trigger.
insert into public.device_events
  (family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, status, source, payload, retention_expires_at)
values
  ('80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000011',
   '80000000-0000-0000-0000-000000000107', 'SCREEN_TEXT', 1,
   '2026-12-18T00:06:00Z', now(), 'observed', 'test',
   '{"package_name":"com.test","screen_text":"direct secret",
     "snapshot":{"v":"pd.screen_snapshot.v1","x":3}}'::jsonb,
   now() + interval '7 days'),
  ('80000000-0000-0000-0000-000000000010',
   '80000000-0000-0000-0000-000000000012',
   '80000000-0000-0000-0000-000000000108', 'SCREEN_TEXT', 1,
   '2026-12-18T00:07:00Z', now(), 'observed', 'test',
   '{"package_name":"com.test","screen_text":"direct kept",
     "snapshot":{"v":"pd.screen_snapshot.v1","x":4}}'::jsonb,
   now() + interval '7 days');
select extensions.is(
  (select payload ->> 'screen_text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000107'),
  null, 'direct insert strips screen text when accessibility is denied');
select extensions.is(
  (select payload ->> 'screen_text' from public.device_events
   where event_id = '80000000-0000-0000-0000-000000000108'),
  'direct kept', 'direct insert retains screen text when accessibility is granted');

-- Device export writes a device-actor audit entry, including an empty window.
set local role authenticated;
set local request.jwt.claims = '{"sub":"80000000-0000-0000-0000-000000000005","role":"authenticated"}';
select extensions.is(
  (public.rpc_export_device_events_v1(
     '2026-12-18T00:00:00Z', '2026-12-18T01:00:00Z', 1000) ->> 'count'),
  '1', 'device export returns the inserted events');
select extensions.is(
  (public.rpc_export_device_events_v1(
     '2020-01-01T00:00:00Z', '2020-01-02T00:00:00Z', 1000) ->> 'count'),
  '0', 'device export handles an empty window');
reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '80000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and detail ->> 'category' = 'export'
     and actor_type = 'device'
     and target_id = '80000000-0000-0000-0000-000000000014'
     and detail ->> 'rows' = '1'),
  1, 'device export appends a device-actor export audit entry');
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '80000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and detail ->> 'category' = 'export'
     and actor_type = 'device'
     and detail ->> 'rows' = '0'),
  1, 'empty device export still audits rows=0');
select extensions.is(
  (public.verify_audit_chain('80000000-0000-0000-0000-000000000010') ->> 'broken'),
  '0', 'device export entry keeps the audit chain intact');

rollback;
