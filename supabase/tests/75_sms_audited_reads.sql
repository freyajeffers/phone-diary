-- KB-SMS-01 — audited SMS and MMS capability and conversation readers.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(19);

insert into auth.users (id) values
  ('51515151-5151-5151-5151-515151515151'),
  ('52525252-5252-5252-5252-525252525252'),
  ('53535353-5353-5353-5353-535353535353');
insert into public.users (id, display_name) values
  ('51515151-5151-5151-5151-515151515151', 'SMS owner'),
  ('52525252-5252-5252-5252-525252525252', 'SMS parent'),
  ('53535353-5353-5353-5353-535353535353', 'SMS child');
insert into public.families (id, name, created_by) values
  ('51505050-5150-5150-5150-515050505050', 'SMS family', '51515151-5151-5151-5151-515151515151');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('51505050-5150-5150-5150-515050505050', '51515151-5151-5151-5151-515151515151', 'owner', 'active'),
  ('51505050-5150-5150-5150-515050505050', '52525252-5252-5252-5252-525252525252', 'parent', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('53505050-5350-5350-5350-535050505050', '51505050-5150-5150-5150-515050505050',
        '53535353-5353-5353-5353-535353535353', 'SMS phone', 'key-sms', 'fp-sms', 'active');

-- The device may report both the generic SMS capability and the metadata spelling used by
-- older clients. This call also proves the replacement retained its device authorization.
set local role authenticated;
set local request.jwt.claims = '{"sub":"53535353-5353-5353-5353-535353535353","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_report_capabilities_v1('[{"capability":"sms","state":"granted"},{"capability":"sms_metadata","state":"granted"}]'::jsonb) ->> 'reported'),
  '2', 'SMS capability names are accepted');
select extensions.is(
  (public.rpc_report_capabilities_v1('[{"capability":"call_log","state":"denied"},{"capability":"sms","state":"denied"}]'::jsonb) ->> 'reported'),
  '2', 'call_log remains valid in a report that also contains SMS capabilities');
-- Restore the device's real SMS grant for the fixtures below; the denied report above
-- is a capability-contract probe, not the device's persisted state.
select public.rpc_report_capabilities_v1('[{"capability":"sms","state":"granted"},{"capability":"sms_metadata","state":"granted"}]'::jsonb);

reset role;
-- SMS and MMS bodies require the sms_text consent; the capability rows reported above are
-- granted and fresh, so the helper falls through to consent and retains these
-- fixtures. Without this row the backstop strips text, body, and subject.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source)
values
  ('51505050-5150-5150-5150-515050505050',
   '53505050-5350-5350-5350-535050505050',
   'sms_text', 1, true, 'settings');
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at, payload, retention_expires_at)
values
  ('51505050-5150-5150-5150-515050505050', '53505050-5350-5350-5350-535050505050',
   '53500000-0000-0000-0000-000000000001', 'SMS_MESSAGE', '2026-12-16T10:00:00Z', '2026-12-16T10:00:01Z',
   '{"address":"+15550001","direction":"incoming","text":"first","message_kind":"sms","thread_id":"7"}', now() + interval '7 days'),
  ('51505050-5150-5150-5150-515050505050', '53505050-5350-5350-5350-535050505050',
   '53500000-0000-0000-0000-000000000002', 'SMS_METADATA', '2026-12-16T10:05:00Z', '2026-12-16T10:05:01Z',
   '{"address":"+15550001","direction":"outgoing"}', now() + interval '7 days'),
  ('51505050-5150-5150-5150-515050505050', '53505050-5350-5350-5350-535050505050',
   '53500000-0000-0000-0000-000000000003', 'SMS_MESSAGE', '2026-12-16T10:10:00Z', '2026-12-16T10:10:01Z',
   '{"address":"+15550001","direction":"incoming","text":"third"}', now() + interval '7 days'),
  ('51505050-5150-5150-5150-515050505050', '53505050-5350-5350-5350-535050505050',
   '53500000-0000-0000-0000-000000000005', 'MMS_MESSAGE', '2026-12-16T10:15:00Z', '2026-12-16T10:15:01Z',
   '{"address":"+15550001","direction":"incoming","message_kind":"mms","subject":"Weekend photos","text":"Check this out","from":"+15550001","to":["+15559999"],"attachments":[{"content_type":"image/jpeg","filename":"hike.jpg","size_bytes":42000}]}',
   now() + interval '7 days'),
  ('51505050-5150-5150-5150-515050505050', '53505050-5350-5350-5350-535050505050',
   '53500000-0000-0000-0000-000000000004', 'SMS_MESSAGE', '2026-12-16T09:00:00Z', '2026-12-16T09:00:01Z',
   '{"address":"+15550002","direction":"incoming","text":"other"}', now() + interval '7 days');

set local role authenticated;
set local request.jwt.claims = '{"sub":"52525252-5252-5252-5252-525252525252","role":"authenticated"}';

select extensions.is(
  (public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 50, 0) #>> '{0,peer_address}'),
  '+15550001', 'threads are ordered by latest observation');
select extensions.is(
  (public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 50, 0) #>> '{0,message_count}'),
  '4', 'thread aggregation counts both SMS and MMS messages');
select extensions.is(
  (public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 50, 0) #>> '{0,last_message_kind}'),
  'mms', 'thread summary surfaces latest message kind');
select extensions.is(
  (public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 50, 0) #>> '{0,has_attachments}'),
  'true', 'thread summary flags MMS attachments');
select extensions.is(
  (public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 1, 1) #>> '{0,peer_address}'),
  '+15550002', 'thread pagination applies offset');
select extensions.is(
  (public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 50, 0) #>> '{0,body}'),
  'first', 'messages are chronological');
select extensions.is(
  (public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 50, 0) #>> '{1,metadata_only}'),
  'true', 'uncaptured bodies are marked metadata-only');
select extensions.is(
  (public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 50, 0) #>> '{3,subject}'),
  'Weekend photos', 'MMS subject metadata is projected');
select extensions.is(
  (public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 50, 0) #>> '{3,attachment_count}'),
  '1', 'MMS attachment count is projected');
select extensions.is(
  (public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 1, 1) #>> '{0,body}'),
  null, 'message pagination selects the second row');
select extensions.is(
  (jsonb_array_length(public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '+15550001', 50, 0)))::text,
  '4', 'message result contains the selected conversation only');
select extensions.throws_ok(
  $$select public.rpc_sms_messages_v1('53505050-5350-5350-5350-535050505050', '', 50, 0)$$,
  'PT400', null, 'blank peer is rejected');
select extensions.throws_ok(
  $$select public.rpc_sms_threads_v1('53505050-5350-5350-5350-535050505050', 0, 0)$$,
  'PT400', null, 'invalid limit is rejected');

reset role;
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '51505050-5150-5150-5150-515050505050'
     and action = 'READ_SENSITIVE_DATA'
     and detail ->> 'category' = 'sms'),
  11, 'each SMS/MMS read appends a sensitive-read audit row');
select extensions.is(
  (select count(*)::int from public.device_capabilities
   where device_id = '53505050-5350-5350-5350-535050505050'
     and capability in ('sms', 'sms_metadata')),
  2, 'reported SMS capabilities persist');
select extensions.is(
  (has_function_privilege('anon', 'public.rpc_sms_threads_v1(uuid,integer,integer)', 'execute'))::text,
  'false', 'anonymous callers cannot execute thread reader');
select extensions.is(
  (has_function_privilege('authenticated', 'public.rpc_sms_messages_v1(uuid,text,integer,integer)', 'execute'))::text,
  'true', 'authenticated callers can execute message reader');

rollback;
