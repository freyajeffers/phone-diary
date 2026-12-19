-- 82 — KB-FILTER-01: the diary readers narrow by canonical event type.
-- pgTAP: run with `npx supabase test db`
--
-- The portal resolves `?type=` words through its alias map and sends canonical names
-- only, so the database is asked exactly one question: which of these types, and (for
-- snapshots) must the row still carry one. Defaults preserve the unfiltered readers.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(17);

insert into auth.users (id) values
  ('82000000-0000-0000-0000-000000000001'),
  ('82000000-0000-0000-0000-000000000002'),
  ('82000000-0000-0000-0000-000000000003');
insert into public.users (id, display_name) values
  ('82000000-0000-0000-0000-000000000001', 'FILTER82 Owner'),
  ('82000000-0000-0000-0000-000000000002', 'FILTER82 Parent'),
  ('82000000-0000-0000-0000-000000000003', 'FILTER82 Child');
insert into public.families (id, name, created_by, timezone)
values ('82000000-0000-0000-0000-000000000010', 'FILTER82 Family',
        '82000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000002', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('82000000-0000-0000-0000-000000000011', '82000000-0000-0000-0000-000000000010',
   '82000000-0000-0000-0000-000000000003', 'FILTER82 Phone', 'key-f82', 'fp-f82', 'active');

-- The events a filtered diary has to separate: two calls, one lock-state of each of
-- the four, three screen texts (one with a live snapshot, one with an expired
-- snapshot, one with none), and two notifications for the digest.
insert into public.device_events
  (family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, status, source, payload, retention_expires_at)
values
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000101', 'CALL_LOG', 1, '2026-12-18T10:00:00Z', now(),
   'observed', 'test', '{"call_type":"incoming","duration_seconds":42}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000102', 'CALL_LOG', 1, '2026-12-18T11:00:00Z', now(),
   'observed', 'test', '{"call_type":"missed","duration_seconds":0}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000103', 'SCREEN_ON', 1, '2026-12-18T12:00:00Z', now(),
   'observed', 'test', '{}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000104', 'SCREEN_OFF', 1, '2026-12-18T13:00:00Z', now(),
   'observed', 'test', '{}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000105', 'UNLOCK', 1, '2026-12-18T14:00:00Z', now(),
   'observed', 'test', '{}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000106', 'LOCK', 1, '2026-12-18T15:00:00Z', now(),
   'observed', 'test', '{}'::jsonb, now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000107', 'SCREEN_TEXT', 1, '2026-12-18T16:00:00Z', now(),
   'observed', 'test', '{"package_name":"com.example.chat","text":"hello with snapshot"}'::jsonb,
   now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000108', 'SCREEN_TEXT', 1, '2026-12-18T17:00:00Z', now(),
   'observed', 'test', '{"package_name":"com.example.chat","text":"hello expired"}'::jsonb,
   now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000109', 'SCREEN_TEXT', 1, '2026-12-18T18:00:00Z', now(),
   'observed', 'test', '{"package_name":"com.example.chat","text":"hello no snapshot"}'::jsonb,
   now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-00000000010a', 'NOTIFICATION_POSTED', 1, '2026-12-18T19:00:00Z', now(),
   'observed', 'test', '{"package_name":"com.example.chat","title":"Mum","notification_key":"k1","text":"homework"}'::jsonb,
   now() + interval '7 days'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-00000000010b', 'NOTIFICATION_POSTED', 1, '2026-12-18T20:00:00Z', now(),
   'observed', 'test', '{"package_name":"com.example.shop","title":"Delivery","notification_key":"k2","text":"parcel"}'::jsonb,
   now() + interval '7 days');

-- One live snapshot, one expired, on two of the three screen texts.
insert into public.screen_snapshots (family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at)
values
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000107', '2026-12-18T16:00:00Z', now(),
   '{"v":"pd.screen_snapshot.v1","root":{}}'::jsonb, now() + interval '72 hours'),
  ('82000000-0000-0000-0000-000000000010', '82000000-0000-0000-0000-000000000011',
   '82000000-0000-0000-0000-000000000108', '2026-12-18T17:00:00Z', now() - interval '8 days',
   '{"v":"pd.screen_snapshot.v1","root":{}}'::jsonb, (now() - interval '8 days') + interval '7 days');

-- Every reader is gated by require_family_role, which reads auth.uid() from the JWT
-- claims, exactly as a parent's portal request arrives.
set local role authenticated;
set local request.jwt.claims = '{"sub":"82000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- The digest reader
-- ---------------------------------------------------------------------------

select extensions.is(
  jsonb_array_length(public.rpc_read_diary_v1('82000000-0000-0000-0000-000000000011', 50)),
  2,
  'without a type list the digest is the notification list it always was');

select extensions.is(
  jsonb_array_length(
    public.rpc_read_diary_v1('82000000-0000-0000-0000-000000000011', 50,
                             array['NOTIFICATION_POSTED'])),
  2,
  'a notification type list keeps every notification group');

select extensions.is(
  jsonb_array_length(
    public.rpc_read_diary_v1('82000000-0000-0000-0000-000000000011', 50,
                             array['CALL_LOG'])),
  0,
  'a call filter yields no notification groups, honestly rather than wrongly');

-- ---------------------------------------------------------------------------
-- The timeline reader
-- ---------------------------------------------------------------------------

select extensions.is(
  (select count(*)::int
   from jsonb_array_elements(
     public.rpc_activity_v1('82000000-0000-0000-0000-000000000011', 50)) e
   where e ->> 'event_type' = 'CALL_LOG'),
  0,
  'the unfiltered timeline keeps its whitelist: calls were never on it');

select extensions.is(
  jsonb_array_length(
    public.rpc_activity_v1('82000000-0000-0000-0000-000000000011', 50,
                           array['CALL_LOG'])),
  2,
  'a call filter narrows the timeline to exactly the two calls');

select extensions.is(
  jsonb_array_length(
    public.rpc_activity_v1('82000000-0000-0000-0000-000000000011', 50,
                           array['SCREEN_OFF', 'SCREEN_ON', 'UNLOCK', 'LOCK'])),
  4,
  'the four lock/screen states answer one filter');

select extensions.is(
  jsonb_array_length(
    public.rpc_activity_v1('82000000-0000-0000-0000-000000000011', 50,
                           array['SCREEN_TEXT'], true)),
  1,
  'snapshot-bearing narrows three screen texts to the one with a live snapshot');

select extensions.is(
  jsonb_array_length(
    public.rpc_activity_v1('82000000-0000-0000-0000-000000000011', 50,
                           array['SCREEN_TEXT'], false)),
  2,
  'the expired and the never-captured screen texts answer has_snapshot=false');

-- ---------------------------------------------------------------------------
-- The search reader: list and total share the filter
-- ---------------------------------------------------------------------------

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '82000000-0000-0000-0000-000000000011',
     p_types => array['CALL_LOG'])) ->> 'total',
  '2',
  'a call filter searches calls only');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '82000000-0000-0000-0000-000000000011',
     p_types => array['SCREEN_TEXT'],
     p_has_snapshot => true)) ->> 'total',
  '1',
  'snapshot-bearing search finds the one live capture');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '82000000-0000-0000-0000-000000000011',
     p_types => array['SCREEN_OFF', 'SCREEN_ON', 'UNLOCK', 'LOCK'],
     p_query => 'parcel')) ->> 'total',
  '0',
  'a lock filter and a word the lock rows do not contain is an honest zero, not the unfiltered answer');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '82000000-0000-0000-0000-000000000011',
     p_types => array['CALL_LOG', 'SCREEN_TEXT'],
     p_has_snapshot => true)) ->> 'total',
  '1',
  'a multi-type filter still respects the snapshot narrowing');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '82000000-0000-0000-0000-000000000011',
     p_types => null)) ->> 'total',
  '11',
  'a null type list is the search every caller had before');

select extensions.is(
  jsonb_array_length(
    (select coalesce(jsonb_agg(e ->> 'event_type'), '[]'::jsonb)
     from jsonb_array_elements(
       (public.rpc_search_events_v2(
          p_device => '82000000-0000-0000-0000-000000000011',
          p_types => array['CALL_LOG'])) -> 'results') e)),
  2,
  'the results list carries the filtered rows, not just the count');

-- ---------------------------------------------------------------------------
-- Grants and audit
-- ---------------------------------------------------------------------------

select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_read_diary_v1(uuid, integer, text[])', 'execute'),
  'the filtered digest reader keeps anon out');

select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_activity_v1(uuid, integer, text[], boolean)', 'execute'),
  'authenticated keeps its timeline grant on the new signature');

select extensions.ok(
  (select count(*)::int > 0
   from public.audit_log
   where family_id = '82000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and detail ->> 'category' = 'diary'),
  'a filtered read is recorded like every diary read');

select * from extensions.finish();

rollback;
