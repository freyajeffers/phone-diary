-- 77 — SS-06 screen-snapshot reads, redaction, parity, and audit coverage.
-- pgTAP: run with `npx supabase test db`
--
-- The fixture is intentionally self-contained.  Every write is rolled back so this file is
-- safe to run against a seeded database as well as a clean reset.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
grant execute on all functions in schema extensions to authenticated;
select extensions.plan(28);

-- ---------------------------------------------------------------------------
-- Isolated household and consented/unconsented phone fixtures.
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('77000000-0000-0000-0000-000000000001'),
  ('77000000-0000-0000-0000-000000000002'),
  ('77000000-0000-0000-0000-000000000003'),
  ('77000000-0000-0000-0000-000000000004');
insert into public.users (id, display_name) values
  ('77000000-0000-0000-0000-000000000001', 'SS77 Owner'),
  ('77000000-0000-0000-0000-000000000002', 'SS77 Parent'),
  ('77000000-0000-0000-0000-000000000003', 'SS77 Child'),
  ('77000000-0000-0000-0000-000000000004', 'SS77 Other Child');
insert into public.families (id, name, created_by, timezone)
values ('77000000-0000-0000-0000-000000000010', 'SS77 Family',
        '77000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('77000000-0000-0000-0000-000000000010', '77000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('77000000-0000-0000-0000-000000000010', '77000000-0000-0000-0000-000000000002', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('77000000-0000-0000-0000-000000000011', '77000000-0000-0000-0000-000000000010',
   '77000000-0000-0000-0000-000000000003', 'SS77 Phone', 'key-ss77', 'fp-ss77', 'active'),
  ('77000000-0000-0000-0000-000000000012', '77000000-0000-0000-0000-000000000010',
   '77000000-0000-0000-0000-000000000004', 'SS77 Other Phone', 'key-ss77b', 'fp-ss77b', 'active');

-- ---------------------------------------------------------------------------
-- Catalogue and storage invariants.
-- ---------------------------------------------------------------------------
select extensions.ok(
  to_regclass('public.screen_snapshots') is not null,
  'SS77 creates the screen_snapshots table');
select extensions.ok(
  exists (select 1 from pg_constraint where conname = 'screen_snapshots_version'),
  'snapshots require the pd.screen_snapshot.v1 version');
select extensions.ok(
  exists (select 1 from pg_constraint where conname = 'screen_snapshots_size'),
  'snapshots have a 32768-byte limit');
select extensions.ok(
  not has_table_privilege('authenticated', 'public.screen_snapshots', 'select'),
  'API roles cannot read snapshot storage directly');
create temp table ss77_expected_snapshot (body jsonb) on commit drop;
grant insert, select on ss77_expected_snapshot to authenticated;

-- The trigger is the direct-insert backstop.  No screen-text consent exists yet.
insert into public.device_events
  (family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, status, source, payload, retention_expires_at)
values
  ('77000000-0000-0000-0000-000000000010', '77000000-0000-0000-0000-000000000011',
   '77000000-0000-0000-0000-000000000101', 'SCREEN_TEXT', 1, now(), now(),
   'observed', 'direct', '{"package_name":"com.ss77.direct","screen_text":"secret", "snapshot":{"v":"pd.screen_snapshot.v1","root":{}}}'::jsonb,
   now() + interval '7 days');
select extensions.ok(
  not exists (select 1 from public.device_events
             where event_id = '77000000-0000-0000-0000-000000000101'
               and (payload ? 'screen_text' or payload ? 'snapshot')),
  'direct inserts strip both screen_text and snapshot without consent');

-- Ingest uses the same trigger and must not retain the inline snapshot either.
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1('[{"event_id":"77000000-0000-0000-0000-000000000102","event_type":"SCREEN_TEXT","observed_at":"2026-12-15T18:00:00Z","payload":{"package_name":"com.ss77.ingest","screen_text":"secret","snapshot":{"v":"pd.screen_snapshot.v1","root":{}}}}]'::jsonb) ->> 'accepted'),
  '1', 'ingest accepts the redacted screen event');
reset role;
select extensions.ok(
  not exists (select 1 from public.device_events
             where event_id = '77000000-0000-0000-0000-000000000102'
               and (payload ? 'screen_text' or payload ? 'snapshot')),
  'ingest strips both screen_text and snapshot without consent');

-- Consent is installed directly as a fixture, then a fully populated event is ingested.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, native_state, granted_at, created_at)
values
  ('77000000-0000-0000-0000-000000000010', '77000000-0000-0000-0000-000000000011',
   'screen_text', 1, true, 'settings', 'granted', now(), now());
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1('[{"event_id":"77000000-0000-0000-0000-000000000103","event_type":"SCREEN_TEXT","observed_at":"2026-12-15T18:01:00Z","schema_version":1,"payload":{"package_name":"com.ss77","label":"SS77","screen_text":"visible","has_snapshot":true,"truncated":false}}]'::jsonb) ->> 'accepted'),
  '1', 'consented screen event is accepted');
reset role;
insert into public.screen_snapshots (family_id, device_id, event_id, observed_at, snapshot, expires_at)
values
  ('77000000-0000-0000-0000-000000000010', '77000000-0000-0000-0000-000000000011',
   '77000000-0000-0000-0000-000000000103', '2026-12-15T18:01:00Z',
   '{"v":"pd.screen_snapshot.v1","root":{"text":"visible"}}'::jsonb,
   now() + interval '6 days');

-- ---------------------------------------------------------------------------
-- Ingest validation, block, retention, and size guards.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1('[{"event_id":"77000000-0000-0000-0000-000000000104","event_type":"SCREEN_TEXT","schema_version":99,"observed_at":"2026-12-15T18:02:00Z","payload":{}}]'::jsonb) ->> 'accepted'),
  '0', 'wrong-version events are rejected');
select extensions.is(
  (public.rpc_ingest_events_v1('[{"event_id":"77000000-0000-0000-0000-000000000105","event_type":"SCREEN_TEXT","observed_at":"2026-01-01T00:00:00Z","payload":{}}]'::jsonb) ->> 'accepted'),
  '0', 'events outside retention are rejected');
select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1((select jsonb_agg(jsonb_build_object('event_id', gen_random_uuid(), 'event_type', 'SCREEN_TEXT', 'observed_at', now(), 'payload', '{}'::jsonb)) from generate_series(1,501)))$$,
  'PT413', 'PAYLOAD_TOO_LARGE', 'oversized event batches are refused');
reset role;
insert into public.app_capture_blocks (device_id, package_name)
values ('77000000-0000-0000-0000-000000000011', 'com.ss77.blocked');
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1('[{"event_id":"77000000-0000-0000-0000-000000000106","event_type":"SCREEN_TEXT","observed_at":"2026-12-15T18:03:00Z","payload":{"package_name":"com.ss77.blocked","screen_text":"blocked"}}]'::jsonb) ->> 'blocked'),
  '1', 'blocked packages are counted and not stored');
reset role;

-- ---------------------------------------------------------------------------
-- Parent activity, peeling, audit, and verification chain.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  ((select item from jsonb_array_elements(public.rpc_activity_v1('77000000-0000-0000-0000-000000000011', 20)) item
    where item ->> 'event_id' = '77000000-0000-0000-0000-000000000103') ->> 'event_id'),
  '77000000-0000-0000-0000-000000000103', 'activity exposes the event_id');
select extensions.is(
  ((select item from jsonb_array_elements(public.rpc_activity_v1('77000000-0000-0000-0000-000000000011', 20)) item
    where item ->> 'event_id' = '77000000-0000-0000-0000-000000000103') ->> 'had_snapshot'),
  'true', 'activity peels had_snapshot from the event');
select extensions.is(
  ((select item from jsonb_array_elements(public.rpc_activity_v1('77000000-0000-0000-0000-000000000011', 20)) item
    where item ->> 'event_id' = '77000000-0000-0000-0000-000000000103') ->> 'has_snapshot'),
  'true', 'activity reports an active snapshot');
select extensions.ok(
  not exists (select 1 from jsonb_array_elements(public.rpc_activity_v1('77000000-0000-0000-0000-000000000011', 20)) item
             where item ? 'snapshot'),
  'activity never embeds snapshot JSON');
select extensions.is(
  (public.rpc_read_screen_snapshot_v1('77000000-0000-0000-0000-000000000011','77000000-0000-0000-0000-000000000103') ->> 'event_id'),
  '77000000-0000-0000-0000-000000000103', 'parent snapshot read carries the event_id');
insert into ss77_expected_snapshot
select public.rpc_read_screen_snapshot_v1('77000000-0000-0000-0000-000000000011','77000000-0000-0000-0000-000000000103');
select extensions.is(
  exists (select 1 from public.audit_log
          where family_id = '77000000-0000-0000-0000-000000000010'
            and action = 'READ_SENSITIVE_DATA'
            and target_id = '77000000-0000-0000-0000-000000000011'),
  true, 'parent snapshot read appends a READ_SENSITIVE_DATA audit row');
reset role;
select extensions.is(
  (public.verify_device_chain('77000000-0000-0000-0000-000000000011') ->> 'broken')::int,
  0, 'the verification chain remains intact after redaction');

-- Expiry removes active existence and refuses the sensitive read.
update public.screen_snapshots set expires_at = now() - interval '1 second'
where event_id = '77000000-0000-0000-0000-000000000103';
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_read_screen_snapshot_v1('77000000-0000-0000-0000-000000000011','77000000-0000-0000-0000-000000000103')$$,
  'PT404', 'NOT_FOUND', 'expired snapshots are unavailable');
select extensions.is(
  (public.rpc_activity_v1('77000000-0000-0000-0000-000000000011', 20) -> 0 ->> 'has_snapshot'),
  'false', 'activity marks an expired snapshot inactive');
reset role;

-- ---------------------------------------------------------------------------
-- Child current-device parity and refusal paths.
-- ---------------------------------------------------------------------------
update public.screen_snapshots set expires_at = now() + interval '6 days'
where event_id = '77000000-0000-0000-0000-000000000103';
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  public.rpc_my_screen_snapshot_v1('77000000-0000-0000-0000-000000000103'),
  (select body from ss77_expected_snapshot),
  'child and parent snapshot JSON are byte-identical');
select extensions.is(
  jsonb_array_length(public.rpc_my_screen_snapshots_v1(10)), 1,
  'child list returns only active snapshots for the current device');
select extensions.throws_ok(
  $$select public.rpc_my_screen_snapshot_v1('77000000-0000-0000-0000-000000000999')$$,
  'PT404', 'NOT_FOUND', 'child reads refuse missing events');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"77000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_my_screen_snapshot_v1('77000000-0000-0000-0000-000000000103')$$,
  'PT403', 'FORBIDDEN', 'a parent has no current-device child read');
reset role;
select extensions.throws_ok(
  $$select public.rpc_my_screen_snapshot_v1('77000000-0000-0000-0000-000000000103')$$,
  'PT403', 'FORBIDDEN', 'an unauthenticated caller has no current device');

-- The breaker accepts deterministic simulated sizes and never mutates archive rows.
set local role service_role;
select extensions.is(
  public.job_storage_circuit_breaker_v1(425 * 1024 * 1024) ->> 'band',
  'high', 'the 85 percent breaker band is high');
select extensions.is(
  public.job_storage_circuit_breaker_v1(475 * 1024 * 1024) ->> 'band',
  'critical', 'the 95 percent breaker band is critical');
reset role;

select * from extensions.finish();
rollback;
