-- Screen snapshot ingest contract: both payload keys, precedence, and reads.
-- pgTAP: run with `npx supabase test db`
--
-- The fixture is transactional so this regression suite is safe against a seeded database.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin.
select extensions.plan(19);

insert into auth.users (id) values
  ('79000000-0000-0000-0000-000000000001'),
  ('79000000-0000-0000-0000-000000000002'),
  ('79000000-0000-0000-0000-000000000003');
insert into public.users (id, display_name) values
  ('79000000-0000-0000-0000-000000000001', 'SS key owner'),
  ('79000000-0000-0000-0000-000000000002', 'SS key parent'),
  ('79000000-0000-0000-0000-000000000003', 'SS key child');
insert into public.families (id, name, created_by, timezone)
values ('79000000-0000-0000-0000-000000000010', 'SS key family',
        '79000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('79000000-0000-0000-0000-000000000010', '79000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('79000000-0000-0000-0000-000000000010', '79000000-0000-0000-0000-000000000002', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('79000000-0000-0000-0000-000000000011',
        '79000000-0000-0000-0000-000000000010',
        '79000000-0000-0000-0000-000000000003',
        'SS key phone', 'key-ss-key', 'fp-ss-key', 'active');
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source,
   native_state, granted_at, created_at)
values ('79000000-0000-0000-0000-000000000010',
        '79000000-0000-0000-0000-000000000011',
        'screen_text', 1, true, 'settings', 'granted', now(), now());

create temp table ss_key_expected (
  event_id uuid primary key,
  body jsonb not null
) on commit drop;
insert into ss_key_expected values
  ('79000000-0000-0000-0000-000000000101',
   '{"v":"pd.screen_snapshot.v1","root":{"role":"legacy","bounds":[0,0,100,200]}}'::jsonb),
  ('79000000-0000-0000-0000-000000000102',
   '{"v":"pd.screen_snapshot.v1","root":{"role":"android","bounds":[0,0,100,200]}}'::jsonb),
  ('79000000-0000-0000-0000-000000000103',
   '{"v":"pd.screen_snapshot.v1","root":{"role":"snapshot-wins","bounds":[0,0,100,200]}}'::jsonb);

grant insert, select on ss_key_expected to authenticated;

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"79000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000101',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '6 minutes',
      'payload', jsonb_build_object(
        'package_name', 'com.ss.key.legacy',
        'snapshot', (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000101'))),
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000102',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '5 minutes',
      'payload', jsonb_build_object(
        'package_name', 'com.ss.key.android',
        'screen_snapshot', (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000102'))),
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000103',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '4 minutes',
      'payload', jsonb_build_object(
        'package_name', 'com.ss.key.both',
        'snapshot', (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000103'),
        'screen_snapshot', jsonb_build_object(
          'v', 'pd.screen_snapshot.v1', 'root', jsonb_build_object('role', 'android-loses')))),
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000104',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '3 minutes',
      'payload', jsonb_build_object('package_name', 'com.ss.key.none')),
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000105',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '2 minutes',
      'payload', jsonb_build_object(
        'package_name', 'com.ss.key.invalid',
        'screen_snapshot', jsonb_build_object(
          'v', 'pd.screen_snapshot.v0', 'root', jsonb_build_object('role', 'wrong-version')))),
    jsonb_build_object(
      'event_id', '79000000-0000-0000-0000-000000000106',
      'event_type', 'SCREEN_TEXT',
      'observed_at', now() - interval '1 minute',
      'payload', jsonb_build_object(
        'package_name', 'com.ss.key.missing-version',
        'screen_snapshot', jsonb_build_object(
          'root', jsonb_build_object('role', 'missing-version'))))
  )) ->> 'accepted'),
  '6', 'all six snapshot-key contract events are accepted');
reset role;

-- 1. The legacy `snapshot` key stores one canonical object and marks the event.
select extensions.is(
  (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000101'),
  1, 'snapshot key creates exactly one derived row');
select extensions.is(
  (select snapshot from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000101'),
  (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000101'),
  'snapshot key stores the canonical JSONB object');
select extensions.is(
  (select payload ->> 'has_snapshot' from public.device_events where event_id = '79000000-0000-0000-0000-000000000101'),
  'true', 'snapshot-key event has has_snapshot=true');

-- 2. The Android `screen_snapshot` key has identical storage semantics.
select extensions.is(
  (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000102'),
  1, 'screen_snapshot key creates exactly one derived row');
select extensions.is(
  (select snapshot from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000102'),
  (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000102'),
  'screen_snapshot key stores the canonical JSONB object');
select extensions.is(
  (select payload ->> 'has_snapshot' from public.device_events where event_id = '79000000-0000-0000-0000-000000000102'),
  'true', 'screen_snapshot-key event has has_snapshot=true');

-- 3. If both keys exist, `snapshot` deterministically wins.
select extensions.is(
  (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000103'),
  1, 'both keys create exactly one derived row');
select extensions.is(
  (select snapshot from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000103'),
  (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000103'),
  'snapshot takes precedence over screen_snapshot with deep JSONB equality');
select extensions.is(
  (select payload ->> 'has_snapshot' from public.device_events where event_id = '79000000-0000-0000-0000-000000000103'),
  'true', 'both-key event has has_snapshot=true');

-- 4–5. Missing and invalid-version keys never create a snapshot or flag the event.
select extensions.is(
  (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000104'),
  0, 'an event with neither key has no snapshot row');
select extensions.is(
  (select coalesce(payload ->> 'has_snapshot', 'false') from public.device_events where event_id = '79000000-0000-0000-0000-000000000104'),
  'false', 'an event with neither key keeps has_snapshot=false');
select extensions.is(
  (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000105')
    + (select count(*)::int from public.screen_snapshots where event_id = '79000000-0000-0000-0000-000000000106'),
  0, 'invalid or missing snapshot versions create no snapshot rows');
select extensions.is(
  (select count(*)::int from public.device_events
   where event_id in ('79000000-0000-0000-0000-000000000105', '79000000-0000-0000-0000-000000000106')
     and coalesce(payload ->> 'has_snapshot', 'false') = 'false'),
  2, 'invalid or missing snapshot versions keep has_snapshot=false');

-- 6. Parent reads are deep-equal for both accepted keys; absent snapshots are NOT_FOUND.
set local role authenticated;
set local request.jwt.claims = '{"sub":"79000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_read_screen_snapshot_v1(
    '79000000-0000-0000-0000-000000000011',
    '79000000-0000-0000-0000-000000000101') -> 'snapshot',
  (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000101'),
  'parent read returns the legacy-key snapshot deeply unchanged');
select extensions.is(
  public.rpc_read_screen_snapshot_v1(
    '79000000-0000-0000-0000-000000000011',
    '79000000-0000-0000-0000-000000000102') -> 'snapshot',
  (select body from ss_key_expected where event_id = '79000000-0000-0000-0000-000000000102'),
  'parent read returns the Android-key snapshot deeply unchanged');
select extensions.throws_ok(
  $$select public.rpc_read_screen_snapshot_v1(
      '79000000-0000-0000-0000-000000000011',
      '79000000-0000-0000-0000-000000000104')$$,
  'PT404', 'NOT_FOUND', 'parent read returns NOT_FOUND for an event without a snapshot');

-- 7. Every accepted event remains in the append-only event log, and successful
-- sensitive reads still append the normal audit rows (zero-JS logging unchanged).
reset role;
select extensions.is(
  (select count(*)::int from public.device_events
   where device_id = '79000000-0000-0000-0000-000000000011'
     and event_id between '79000000-0000-0000-0000-000000000101'::uuid
                       and '79000000-0000-0000-0000-000000000106'::uuid),
  6, 'all six ingested events remain in the device event log');
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '79000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and target_id = '79000000-0000-0000-0000-000000000011'),
  2, 'both successful snapshot reads retain audit logging');
reset role;

select * from extensions.finish();
rollback;
