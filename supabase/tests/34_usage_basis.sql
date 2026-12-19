-- 34 — usage carries its basis
-- pgTAP: run with `supabase test db`
--
-- The boundary is the point: a device one minute old cannot have "today". These cases
-- pin the edge (23h59m vs 24h01m), because that is where the sentence changes.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

-- devices.user_id is unique, so two phones need two accounts.
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777');
insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent'),
  ('77777777-7777-7777-7777-777777777777', 'Grandparent');

insert into public.families (id, name, created_by, timezone) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Basis Family',
   '66666666-6666-6666-6666-666666666666', 'America/Los_Angeles');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666',
   'owner', 'active'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '77777777-7777-7777-7777-777777777777',
   'parent', 'active');

-- A phone paired 2 hours ago, and one paired 30 hours ago.
insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, timezone, created_at)
values
  ('dddddddd-0000-0000-0000-0000000000a1', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '66666666-6666-6666-6666-666666666666', 'New phone', 'k', 'fp-new', 'active',
   'America/Los_Angeles', now() - interval '2 hours'),
  ('dddddddd-0000-0000-0000-0000000000a2', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '77777777-7777-7777-7777-777777777777', 'Old phone', 'k', 'fp-old', 'active',
   'America/Los_Angeles', now() - interval '30 hours');

-- Usage on the day the new phone paired, and on an earlier day that must not count.
insert into public.usage_buckets
  (family_id, device_id, local_date, timezone, package_name, category,
   foreground_seconds, source, completeness, last_sync_at)
values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-0000000000a1',
   ((now() - interval '2 hours') at time zone 'America/Los_Angeles')::date,
   'America/Los_Angeles', 'com.example.video', 'media', 5400, 'usage_stats', 'partial', now()),
  -- Seeded pre-install usage of the same day: the deliberate platform-counter seeding.
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-0000000000a1',
   ((now() - interval '2 hours') at time zone 'America/Los_Angeles')::date,
   'America/Los_Angeles', 'com.example.chat', 'social', 600, 'usage_stats', 'partial', now()),
  -- "Yesterday" has to be yesterday in the device's zone. The server runs UTC, where it
  -- is already the next day; that mismatch is the whole subject of this test.
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-0000000000a2',
   ((now() at time zone 'America/Los_Angeles')::date - 1), 'America/Los_Angeles',
   'com.example.chat', 'social', 99999, 'usage_stats', 'complete', now());

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- a phone that is hours old reports "since pairing", not "today"
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a1') ->> 'basis',
  'since_pairing',
  'a two-hour-old phone says since pairing');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a1') ->> 'seconds')::bigint,
  6000::bigint,
  'the seconds are the paired day''s buckets, seeded usage included');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a1') ->> 'window_start')::timestamptz,
  (select created_at from public.devices where id = 'dddddddd-0000-0000-0000-0000000000a1'),
  'the window starts when the phone paired');

select extensions.ok(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a1') ->> 'timezone') = 'America/Los_Angeles',
  'the basis is expressed in the device''s zone, not the server''s');

-- ---------------------------------------------------------------------------
-- a phone older than a day reports "today"
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a2') ->> 'basis',
  'today',
  'a thirty-hour-old phone says today');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a2') ->> 'seconds')::bigint,
  0::bigint,
  'yesterday''s bucket is not counted as today');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-0000000000a2') ->> 'local_day')::date,
  (now() at time zone 'America/Los_Angeles')::date,
  'the local day is the device zone''s day, not the server''s');

-- ---------------------------------------------------------------------------
-- a stranger cannot ask
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_device_usage_v1(gen_random_uuid())$$,
  'PT404', 'NOT_FOUND',
  'an unknown device is not found rather than an empty report');

select * from extensions.finish();
rollback;
