-- 95 — Composite family overview RPC (rpc_family_overview_v1):
--      security definer hardening, role enforcement (owner/parent/viewer/expired/non-member),
--      and exact data parity with the individual overview queries.
-- pgTAP: run with `npx supabase test db` (or tools/migrate/run-isolated.sh)

begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
select extensions.plan(19);

-- ---------------------------------------------------------------------------
-- 1. Grants and security-definer hardening
-- ---------------------------------------------------------------------------
select extensions.ok(
  not has_function_privilege('anon', 'public.rpc_family_overview_v1(uuid)', 'execute'),
  'anon cannot execute rpc_family_overview_v1');

select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_family_overview_v1(uuid)', 'execute'),
  'authenticated can execute rpc_family_overview_v1');

select extensions.ok(
  exists (
    select 1
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.proname = 'rpc_family_overview_v1'
      and p.prosecdef = true
      and exists (
        select 1 from unnest(coalesce(p.proconfig, array[]::text[])) cfg
        where cfg = 'search_path=pg_catalog, public'
      )
  ),
  'rpc_family_overview_v1 is security definer with search_path = pg_catalog, public');

-- ---------------------------------------------------------------------------
-- Fixtures:
--   * Family f1 with 2 active devices (d1, d2) + 1 revoked device (d3)
--   * Family f2 with 0 non-revoked devices (1 revoked device only)
--   * Users: owner, parent, viewer, expired_parent, outsider
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('95000000-0000-4000-8000-000000000001', 'owner95@example.test', now()),
  ('95000000-0000-4000-8000-000000000002', 'parent95@example.test', now()),
  ('95000000-0000-4000-8000-000000000003', 'viewer95@example.test', now()),
  ('95000000-0000-4000-8000-000000000004', 'expired95@example.test', now()),
  ('95000000-0000-4000-8000-000000000005', 'outsider95@example.test', now()),
  ('95000000-0000-4000-8000-000000000011', 'dev1-95@example.test', null),
  ('95000000-0000-4000-8000-000000000012', 'dev2-95@example.test', null),
  ('95000000-0000-4000-8000-000000000013', 'dev3-95@example.test', null),
  ('95000000-0000-4000-8000-000000000014', 'dev4-95@example.test', null);

insert into public.users (id, display_name) values
  ('95000000-0000-4000-8000-000000000001', 'Owner 95'),
  ('95000000-0000-4000-8000-000000000002', 'Parent 95'),
  ('95000000-0000-4000-8000-000000000003', 'Viewer 95'),
  ('95000000-0000-4000-8000-000000000004', 'Expired 95'),
  ('95000000-0000-4000-8000-000000000005', 'Outsider 95'),
  ('95000000-0000-4000-8000-000000000011', 'Dev 1'),
  ('95000000-0000-4000-8000-000000000012', 'Dev 2'),
  ('95000000-0000-4000-8000-000000000013', 'Dev 3'),
  ('95000000-0000-4000-8000-000000000014', 'Dev 4');

insert into public.families (id, name, created_by) values
  ('95f00000-0000-4000-8000-000000000001', 'Overview Household', '95000000-0000-4000-8000-000000000001'),
  ('95f00000-0000-4000-8000-000000000002', 'Empty Household', '95000000-0000-4000-8000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status, expires_at) values
  ('95f00000-0000-4000-8000-000000000001', '95000000-0000-4000-8000-000000000001', 'owner', 'active', null),
  ('95f00000-0000-4000-8000-000000000001', '95000000-0000-4000-8000-000000000002', 'parent', 'active', null),
  ('95f00000-0000-4000-8000-000000000001', '95000000-0000-4000-8000-000000000003', 'viewer', 'active', null),
  ('95f00000-0000-4000-8000-000000000001', '95000000-0000-4000-8000-000000000004', 'parent', 'active', now() - interval '1 hour'),
  ('95f00000-0000-4000-8000-000000000002', '95000000-0000-4000-8000-000000000001', 'owner', 'active', null),
  ('95f00000-0000-4000-8000-000000000002', '95000000-0000-4000-8000-000000000003', 'viewer', 'active', null);

-- Insert d2 with an earlier created_at than d1 to verify created_at ordering.
insert into public.devices
  (id, family_id, user_id, nickname, model, platform, timezone, public_key_pem, key_fingerprint, enrollment_state, policy_state, created_at)
values
  ('95d00000-0000-4000-8000-000000000002', '95f00000-0000-4000-8000-000000000001',
   '95000000-0000-4000-8000-000000000012', 'First Phone', 'Pixel 7a', 'android',
   'America/Los_Angeles', 'key-95-d2', 'fp-95-d2', 'active', 'active', now() - interval '5 days'),
  ('95d00000-0000-4000-8000-000000000001', '95f00000-0000-4000-8000-000000000001',
   '95000000-0000-4000-8000-000000000011', 'Second Phone', 'Pixel 8', 'android',
   'UTC', 'key-95-d1', 'fp-95-d1', 'active', 'active', now() - interval '2 days'),
  ('95d00000-0000-4000-8000-000000000003', '95f00000-0000-4000-8000-000000000001',
   '95000000-0000-4000-8000-000000000013', 'Revoked Phone', 'Pixel 6', 'android',
   'UTC', 'key-95-d3', 'fp-95-d3', 'revoked', 'active', now() - interval '10 days'),
  ('95d00000-0000-4000-8000-000000000004', '95f00000-0000-4000-8000-000000000002',
   '95000000-0000-4000-8000-000000000014', 'Empty Family Revoked', 'Pixel 6', 'android',
   'UTC', 'key-95-d4', 'fp-95-d4', 'revoked', 'active', now() - interval '10 days');

-- Usage buckets for today in each device's timezone
insert into public.usage_buckets (family_id, device_id, local_date, package_name, foreground_seconds) values
  ('95f00000-0000-4000-8000-000000000001', '95d00000-0000-4000-8000-000000000002',
   (now() at time zone 'America/Los_Angeles')::date, 'com.google.android.youtube', 1800),
  ('95f00000-0000-4000-8000-000000000001', '95d00000-0000-4000-8000-000000000001',
   (now() at time zone 'UTC')::date, 'com.android.chrome', 900);

-- Pending + non-pending time requests
insert into public.time_requests (id, family_id, device_id, package_name, minutes_requested, note, state, created_at) values
  ('95a00000-0000-4000-8000-000000000001', '95f00000-0000-4000-8000-000000000001',
   '95d00000-0000-4000-8000-000000000002', 'com.google.android.youtube', 15, 'Finishing video', 'pending', now() - interval '10 minutes'),
  ('95a00000-0000-4000-8000-000000000002', '95f00000-0000-4000-8000-000000000001',
   '95d00000-0000-4000-8000-000000000002', 'com.android.chrome', 10, 'Already decided', 'approved', now() - interval '20 minutes');

-- Guard events
insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at, payload) values
  ('95f00000-0000-4000-8000-000000000001', '95d00000-0000-4000-8000-000000000002',
   '95e00000-0000-4000-8000-000000000001', 'GUARD_ENABLED', now() - interval '3 hours', now() - interval '3 hours', now() + interval '7 days', '{}'::jsonb),
  ('95f00000-0000-4000-8000-000000000001', '95d00000-0000-4000-8000-000000000002',
   '95e00000-0000-4000-8000-000000000002', 'GUARD_DISABLED', now() - interval '1 hour', now() - interval '1 hour', now() + interval '7 days', '{}'::jsonb);

-- Capabilities
insert into public.device_capabilities (device_id, capability, state, checked_at) values
  ('95d00000-0000-4000-8000-000000000002', 'accessibility', 'denied', now() - interval '30 minutes'),
  ('95d00000-0000-4000-8000-000000000001', 'accessibility', 'granted', now() - interval '5 minutes');

-- Installed apps (reported via signed inventory batch as each device)
\i lib/signed_inventory_fixtures.psql

set local role authenticated;
select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000012', 'role', 'authenticated', 'is_anonymous', true)::text,
  true
);
select pg_temp.report_signed(
  '[{"package":"com.google.android.youtube","label":"Spoofed Name","version_name":"1.0","is_system":false}]'::jsonb
);

select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000011', 'role', 'authenticated', 'is_anonymous', true)::text,
  true
);
select pg_temp.report_signed(
  '[{"package":"com.android.chrome","label":"Chrome","version_name":"1.0","is_system":false}]'::jsonb
);

-- ---------------------------------------------------------------------------
-- 2. Owner parity with individual RPCs and queries
-- ---------------------------------------------------------------------------
set local role authenticated;
select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000001', 'role', 'authenticated')::text,
  true
);

select extensions.is(
  jsonb_array_length(public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices'),
  2,
  'owner sees only the 2 non-revoked devices');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 ->> 'id',
  '95d00000-0000-4000-8000-000000000002',
  'devices are ordered by created_at ascending');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'deletion',
  public.rpc_family_deletion_status_v1('95f00000-0000-4000-8000-000000000001'),
  'owner deletion payload matches rpc_family_deletion_status_v1');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'release',
  public.rpc_release03_overview_v1('95f00000-0000-4000-8000-000000000001'),
  'owner release payload matches rpc_release03_overview_v1');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'usage',
  public.rpc_device_usage_v1('95d00000-0000-4000-8000-000000000002'),
  'device usage matches rpc_device_usage_v1');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'latest_guard_event',
  public.rpc_latest_guard_event_v1('95d00000-0000-4000-8000-000000000002'),
  'latest_guard_event matches rpc_latest_guard_event_v1');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'apps',
  public.rpc_device_apps_v1('95d00000-0000-4000-8000-000000000002'),
  'apps payload matches rpc_device_apps_v1');

select extensions.is(
  jsonb_array_length(public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'pending_time_requests'),
  1,
  'pending_time_requests includes only pending requests');

select extensions.is(
  (public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'usage_rows' -> 0 ->> 'foreground_seconds')::int,
  1800,
  'usage_rows carries local_day usage buckets');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 0 -> 'capabilities' -> 0 ->> 'state',
  'denied',
  'capabilities carries device_capabilities rows');

-- ---------------------------------------------------------------------------
-- 3. Parent role parity
-- ---------------------------------------------------------------------------
select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000002', 'role', 'authenticated')::text,
  true
);

select extensions.is(
  jsonb_array_length(public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices'),
  2,
  'parent sees both non-revoked devices');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001') -> 'devices' -> 1 -> 'usage',
  public.rpc_device_usage_v1('95d00000-0000-4000-8000-000000000001'),
  'parent usage matches rpc_device_usage_v1');

-- ---------------------------------------------------------------------------
-- 4. Viewer role: PT403 when non-revoked devices exist; allowed when 0 exist
-- ---------------------------------------------------------------------------
select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000003', 'role', 'authenticated')::text,
  true
);

select extensions.throws_ok(
  $$select public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001')$$,
  'PT403',
  'FORBIDDEN',
  'viewer receives PT403 FORBIDDEN when non-revoked devices exist');

select extensions.is(
  public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000002') -> 'devices',
  '[]'::jsonb,
  'viewer succeeds with empty devices when family has no non-revoked devices');

-- ---------------------------------------------------------------------------
-- 5. Expired member (PT403) and non-member (PT404)
-- ---------------------------------------------------------------------------
select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000004', 'role', 'authenticated')::text,
  true
);

select extensions.throws_ok(
  $$select public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001')$$,
  'PT403',
  'FORBIDDEN',
  'expired member receives PT403 FORBIDDEN');

select set_config(
  'request.jwt.claims',
  json_build_object('sub', '95000000-0000-4000-8000-000000000005', 'role', 'authenticated')::text,
  true
);

select extensions.throws_ok(
  $$select public.rpc_family_overview_v1('95f00000-0000-4000-8000-000000000001')$$,
  'PT404',
  'NOT_FOUND',
  'non-member receives PT404 NOT_FOUND');

select * from extensions.finish();
rollback;
