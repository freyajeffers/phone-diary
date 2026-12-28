-- 91 — COLLECTION_ACCESS_REVOKED event type allowlist and device ingest
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

-- ---------------------------------------------------------------------------
-- fixtures: one family and one active child device
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('f9900000-0000-0000-0000-000000000001'),  -- household owner
  ('f9900000-0000-0000-0000-000000000002');  -- child device account
insert into public.users (id, display_name) values
  ('f9900000-0000-0000-0000-000000000001', 'Revoke test owner'),
  ('f9900000-0000-0000-0000-000000000002', 'Revoke test phone');
insert into public.families (id, name, created_by) values
  ('f9910000-0000-0000-0000-000000000001', 'Revoke test family',
   'f9900000-0000-0000-0000-000000000001');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('f9910000-0000-0000-0000-000000000001', 'f9900000-0000-0000-0000-000000000001', 'owner', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('f9920000-0000-0000-0000-000000000001', 'f9910000-0000-0000-0000-000000000001',
   'f9900000-0000-0000-0000-000000000002', 'Revoke test handset',
   'key-revoke-a', 'fp-revoke-a', 'active');

-- ---------------------------------------------------------------------------
-- §1 closed vocabulary: COLLECTION_ACCESS_REVOKED admitted, near-miss rejected
-- ---------------------------------------------------------------------------
select extensions.ok(
  public.event_type_allowed('COLLECTION_ACCESS_REVOKED'),
  'COLLECTION_ACCESS_REVOKED is an admitted device event type');

select extensions.ok(
  not public.event_type_allowed('COLLECTION_ACCESS_REVOKED_ISH'),
  'event_type_allowed remains closed to near-misses');

-- ---------------------------------------------------------------------------
-- §2 device ingest accepts usage_access and notification_access revocations
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9900000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object(
       'event_id', 'f9930000-0000-0000-0000-000000000001',
       'event_type', 'COLLECTION_ACCESS_REVOKED',
       'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'recorded_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'local_seq', 2,
       'payload', jsonb_build_object(
         'capability', 'usage_access',
         'capture_monotonic', jsonb_build_object('elapsed_realtime_ms', 42550772, 'boot_count', 15))),
     jsonb_build_object(
       'event_id', 'f9930000-0000-0000-0000-000000000002',
       'event_type', 'COLLECTION_ACCESS_REVOKED',
       'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'recorded_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'local_seq', 5,
       'payload', jsonb_build_object(
         'capability', 'notification_access',
         'capture_monotonic', jsonb_build_object('elapsed_realtime_ms', 43055894, 'boot_count', 15)))
   )) ->> 'accepted'),
  '2', 'rpc_ingest_events_v1 accepts COLLECTION_ACCESS_REVOKED events');

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', 'f9930000-0000-0000-0000-000000000003',
      'event_type', 'COLLECTION_ACCESS_UNKNOWN',
      'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', '{}'::jsonb)))$$,
  'VALIDATION_FAILED',
  'unknown event types are still refused with VALIDATION_FAILED');

reset role;

-- ---------------------------------------------------------------------------
-- §3 stored payload retains capability and capture_monotonic without redaction
-- ---------------------------------------------------------------------------
select extensions.is(
  (select payload ->> 'capability'
     from public.device_events
    where event_id = 'f9930000-0000-0000-0000-000000000001'),
  'usage_access',
  'stored COLLECTION_ACCESS_REVOKED payload preserves capability');

select extensions.is(
  (select (payload -> 'capture_monotonic' ->> 'boot_count')::int
     from public.device_events
    where event_id = 'f9930000-0000-0000-0000-000000000002'),
  15,
  'stored COLLECTION_ACCESS_REVOKED payload preserves capture_monotonic');

select * from extensions.finish();
rollback;
