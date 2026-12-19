-- 78 — KB-CALL-01 call-log capability, parent RPC, pagination and audit.
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
select extensions.plan(20);

insert into auth.users (id) values
  ('78000000-0000-0000-0000-000000000001'),
  ('78000000-0000-0000-0000-000000000002'),
  ('78000000-0000-0000-0000-000000000003'),
  ('78000000-0000-0000-0000-000000000004');
insert into public.users (id, display_name) values
  ('78000000-0000-0000-0000-000000000001', 'CALL78 Owner'),
  ('78000000-0000-0000-0000-000000000002', 'CALL78 Parent'),
  ('78000000-0000-0000-0000-000000000003', 'CALL78 Child'),
  ('78000000-0000-0000-0000-000000000004', 'CALL78 Stranger');
insert into public.families (id, name, created_by, timezone)
values ('78000000-0000-0000-0000-000000000010', 'CALL78 Family',
        '78000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000002', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('78000000-0000-0000-0000-000000000011', '78000000-0000-0000-0000-000000000010',
   '78000000-0000-0000-0000-000000000003', 'CALL78 Phone', 'key-call78', 'fp-call78', 'active');

-- The capability list is closed, but call_log is now a supported member.
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_report_capabilities_v1('[{"capability":"call_log","state":"granted"}]'::jsonb) ->> 'reported'),
  '1', 'the device can report call_log');
reset role;
select extensions.is(
  (select state from public.device_capabilities
   where device_id = '78000000-0000-0000-0000-000000000011' and capability = 'call_log'),
  'granted', 'call_log capability is persisted');
set local role authenticated;
select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"not_a_capability","state":"granted"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED', 'unknown capabilities remain rejected');
reset role;

-- Three rows exercise newest-first ordering, a redacted raw number, and a peer hash.
insert into public.device_events
  (family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, status, source, payload, retention_expires_at)
values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000101', 'CALL_LOG', 1, '2026-12-16T10:00:00Z', now(),
   'observed', 'test', '{"call_type":"incoming","number":"5551234","duration_seconds":42}'::jsonb, now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000102', 'CALL_LOG', 1, '2026-12-16T11:00:00Z', now(),
   'observed', 'test', '{"call_type":"missed","peer_hash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","duration_seconds":0}'::jsonb, now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000103', 'CALL_LOG', 1, '2026-12-16T12:00:00Z', now(),
   'observed', 'test', '{"call_type":"rejected","redacted_peer":"blocked-peer","duration_seconds":null}'::jsonb, now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000104', 'CALL_LOG', 1, '2026-12-16T09:00:00Z', now(),
   'observed', 'test', '{"call_type":"incoming","duration_seconds":"999999999999999999999"}'::jsonb, now() + interval '7 days');

-- A direct table read remains closed to the API role.
select extensions.ok(
  not has_table_privilege('authenticated', 'public.device_events', 'select'),
  'authenticated cannot read device_events directly');
select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute')
  and not has_function_privilege('anon', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'only authenticated can execute the call-log RPC');

set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  jsonb_array_length(public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) -> 'results'),
  2, 'parent receives the first page');
select extensions.is(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) ->> 'total'),
  '4', 'parent receives the total count');
select extensions.is(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) -> 'results' -> 0 ->> 'call_type'),
  'rejected', 'page is ordered newest first');
select extensions.is(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) -> 'results' -> 1 ->> 'number'),
  'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
  'peer hash is returned through the number response key');
select extensions.is(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) -> 'results' -> 1 ->> 'duration_seconds'),
  '0', 'duration is returned in seconds');
select extensions.ok(
  not exists (
    select 1 from jsonb_array_elements(public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 0) -> 'results') item
    where item ->> 'number' = '5551234'
  ), 'raw phone numbers are never returned');
select extensions.is(
  jsonb_array_length(public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 2) -> 'results'),
  1, 'offset returns the final page');
select extensions.is(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 2) -> 'results' -> 0 ->> 'call_type'),
  'incoming', 'offset pagination reaches the oldest valid row');
select extensions.ok(
  (public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 2, 2) -> 'results' -> 1 ->> 'duration_seconds') is null,
  'out-of-range duration is returned as null rather than failing the RPC');
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '78000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and target_id = '78000000-0000-0000-0000-000000000011'
     and detail ->> 'category' = 'calls'),
  9, 'each call-log read appends an audited calls entry');
select extensions.is(
  jsonb_array_length(public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 999) -> 'results'),
  0, 'an empty page still returns results');
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 1000001)$$,
  'PT400', 'VALIDATION_FAILED', 'deep offsets are bounded');
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '78000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and target_id = '78000000-0000-0000-0000-000000000011'
     and detail ->> 'category' = 'calls'),
  10, 'and audits the empty page like any other read');
reset role;

-- A child and a stranger cannot use the parent-facing reader.
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'the child cannot use the parent call-log reader');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000004","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'a stranger cannot cross the family boundary');
reset role;

select * from extensions.finish();
rollback;
