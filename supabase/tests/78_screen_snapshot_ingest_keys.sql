-- 78 — accept both screen snapshot payload keys at ingest.
-- pgTAP: run with `npx supabase test db`

begin;
create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
select extensions.plan(12);

insert into auth.users (id) values
  ('78000000-0000-0000-0000-000000000001'),
  ('78000000-0000-0000-0000-000000000002'),
  ('78000000-0000-0000-0000-000000000003');
insert into public.users (id, display_name) values
  ('78000000-0000-0000-0000-000000000001', 'SS78 Owner'),
  ('78000000-0000-0000-0000-000000000002', 'SS78 Parent'),
  ('78000000-0000-0000-0000-000000000003', 'SS78 Child');
insert into public.families (id, name, created_by, timezone)
values ('78000000-0000-0000-0000-000000000010', 'SS78 Family',
        '78000000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000002', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('78000000-0000-0000-0000-000000000011', '78000000-0000-0000-0000-000000000010',
   '78000000-0000-0000-0000-000000000003', 'SS78 Phone', 'key-ss78', 'fp-ss78', 'active');
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, native_state, granted_at, created_at)
values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   'screen_text', 1, true, 'settings', 'granted', now(), now());

set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_ingest_events_v1(
    format('[
      {"event_id":"78000000-0000-0000-0000-000000000101","event_type":"SCREEN_TEXT","observed_at":"%s","payload":{"package_name":"com.ss78.legacy","snapshot":{"v":"pd.screen_snapshot.v1","root":{"role":"legacy"}}}},
      {"event_id":"78000000-0000-0000-0000-000000000102","event_type":"SCREEN_TEXT","observed_at":"%s","payload":{"package_name":"com.ss78.android","screen_snapshot":{"v":"pd.screen_snapshot.v1","root":{"role":"android"}}}}
    ]', now(), now())::jsonb
  ) ->> 'accepted'),
  '2', 'both snapshot payload keys are accepted');
reset role;

select extensions.is(
  (select count(*) from public.screen_snapshots
   where device_id = '78000000-0000-0000-0000-000000000011'),
  2::bigint, 'both accepted events create derived snapshot rows');
select extensions.is(
  (select count(*) from public.screen_snapshots
   where device_id = '78000000-0000-0000-0000-000000000011'
     and snapshot ->> 'v' = 'pd.screen_snapshot.v1'),
  2::bigint, 'both derived rows contain the canonical snapshot version');
select extensions.is(
  (select snapshot -> 'root' ->> 'role' from public.screen_snapshots
   where event_id = '78000000-0000-0000-0000-000000000101'),
  'legacy', 'legacy snapshot key is stored as the canonical object');
select extensions.is(
  (select snapshot -> 'root' ->> 'role' from public.screen_snapshots
   where event_id = '78000000-0000-0000-0000-000000000102'),
  'android', 'Android screen_snapshot key is stored as the canonical object');
select extensions.ok(
  (select payload ->> 'has_snapshot' = 'true' from public.device_events
   where event_id = '78000000-0000-0000-0000-000000000101'),
  'legacy-key event is marked has_snapshot');
select extensions.ok(
  (select payload ->> 'has_snapshot' = 'true' from public.device_events
   where event_id = '78000000-0000-0000-0000-000000000102'),
  'Android-key event is marked has_snapshot');
select extensions.ok(
  not exists (select 1 from public.device_events
              where event_id in ('78000000-0000-0000-0000-000000000101',
                                 '78000000-0000-0000-0000-000000000102')
                and (payload ? 'snapshot' or payload ? 'screen_snapshot')),
  'inline snapshot payload keys are peeled from durable events');

set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_read_screen_snapshot_v1(
    '78000000-0000-0000-0000-000000000011',
    '78000000-0000-0000-0000-000000000101') -> 'snapshot' -> 'root' ->> 'role',
  'legacy', 'parent read returns the legacy-key snapshot');
select extensions.is(
  public.rpc_read_screen_snapshot_v1(
    '78000000-0000-0000-0000-000000000011',
    '78000000-0000-0000-0000-000000000102') -> 'snapshot' -> 'root' ->> 'role',
  'android', 'parent read returns the Android-key snapshot');
select extensions.ok(
  (select count(*) >= 2 from public.audit_log
   where family_id = '78000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and target_id = '78000000-0000-0000-0000-000000000011'),
  'snapshot reads retain sensitive-read audit logging');
select extensions.ok(
  not has_table_privilege('authenticated', 'public.screen_snapshots', 'select'),
  'snapshot storage remains closed to API table reads');
reset role;

select * from extensions.finish();
rollback;
