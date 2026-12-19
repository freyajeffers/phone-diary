-- 66 — backward compatibility: the oldest client shapes still work
--
-- A phone that is three releases behind is not a broken phone; it is a phone
-- that has not updated yet, and it is talking to today's database every fifteen
-- minutes. This test is the contract that keeps that true. It calls the sync
-- surface the way the oldest supported build calls it — no `schema_version`, no
-- `recorded_at`, no `timezone`, no `source`, no optional arguments — and asserts
-- each call still runs and still stores the right defaults.
--
-- It is written with `lives_ok()` on purpose: the failure this guards against is
-- not a wrong value, it is `function public.rpc_x_v1(jsonb) does not exist`
-- after someone recreated a function with a different argument list. A value
-- assertion would pass a signature that had silently gained a required
-- parameter.
--
-- When a versioned RPC is deliberately retired, this file changes with it, in
-- the same migration that carries the `-- pd-contract:` marker. Until then it
-- is the cheapest possible alarm.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(15);

-- ---------------------------------------------------------------------------
-- fixtures: one family, one parent, one enrolled phone
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('6b000000-0000-4000-8000-000000000001'),
  ('6b000000-0000-4000-8000-000000000002');

insert into public.users (id, display_name) values
  ('6b000000-0000-4000-8000-000000000001', 'Legacy Parent'),
  ('6b000000-0000-4000-8000-000000000002', 'Legacy Device');

insert into public.families (id, name, created_by) values
  ('6b000000-0000-4000-8000-0000000000f1', 'Legacy Family', '6b000000-0000-4000-8000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('6b000000-0000-4000-8000-0000000000f1', '6b000000-0000-4000-8000-000000000001', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('6b000000-0000-4000-8000-0000000000d1', '6b000000-0000-4000-8000-0000000000f1',
   '6b000000-0000-4000-8000-000000000002', 'Legacy Phone', 'key-legacy', 'fp-legacy', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- as the phone
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"6b000000-0000-4000-8000-000000000002","role":"authenticated","is_anonymous":true}';

-- The three reads a stale client makes on every sync, with no arguments at all.
select extensions.lives_ok(
  $q$select public.rpc_fetch_policy_v1()$q$,
  'rpc_fetch_policy_v1() still runs with no arguments');

select extensions.lives_ok(
  $q$select public.rpc_fetch_commands_v1()$q$,
  'rpc_fetch_commands_v1() still runs with no arguments');

select extensions.lives_ok(
  $q$select public.rpc_heartbeat_v1()$q$,
  'rpc_heartbeat_v1() still runs with its defaulted state');

-- An event exactly as the oldest build sends it: four keys, no version, no
-- clock offset, no consent metadata.
select extensions.lives_ok(
  $q$
    select public.rpc_ingest_events_v1(
      jsonb_build_array(jsonb_build_object(
        'event_id', '6b000000-0000-4000-8000-0000000000e1'::uuid,
        'event_type', 'APP_FOREGROUND_STARTED',
        'observed_at', now() - interval '1 hour',
        'payload', '{"package_name":"com.example.legacy"}'::jsonb)))
  $q$,
  'an event with only the original four keys is still accepted');

-- Class-D diary rows are closed to API-role table reads now. Verify the stored legacy
-- event through the device-scoped export boundary instead of selecting the table.
-- The export is the compatibility boundary: direct table reads are intentionally revoked.
reset role;
select extensions.is(
  (public.rpc_export_device_events_v1(
     now() - interval '2 hours', now() + interval '1 minute', 100) ->> 'count')::int,
  1,
  'the legacy event is available through the device export');

select extensions.is(
  (public.rpc_export_device_events_v1(
     now() - interval '2 hours', now() + interval '1 minute', 100)
     -> 'rows' -> 0 ->> 'event_id'),
  '6b000000-0000-4000-8000-0000000000e1',
  'the stored legacy event keeps its identity');

select extensions.is(
  (public.rpc_export_device_events_v1(
     now() - interval '2 hours', now() + interval '1 minute', 100)
     -> 'rows' -> 0 ->> 'package'),
  'com.example.legacy',
  'the original payload survives unchanged at the export boundary');

set local role authenticated;

-- A field the server has never heard of must be ignored, not refused: an old
-- build keeps sending fields a new build removed, and the server cannot tell
-- that from a client that is ahead of it.
select extensions.lives_ok(
  $q$
    select public.rpc_ingest_events_v1(
      jsonb_build_array(jsonb_build_object(
        'event_id', '6b000000-0000-4000-8000-0000000000e2'::uuid,
        'event_type', 'SCREEN_OFF',
        'observed_at', now() - interval '1 hour',
        'payload', '{}'::jsonb,
        'legacy_flag', true,
        'unknown_nested', '{"a":1}'::jsonb)))
  $q$,
  'an unknown extra field on an event is ignored rather than refused');

-- Usage: the original shape is local_date, package_name, foreground_seconds.
select extensions.lives_ok(
  $q$
    select public.rpc_ingest_usage_v1(
      jsonb_build_array(jsonb_build_object(
        'local_date', current_date,
        'package_name', 'com.example.legacy',
        'foreground_seconds', 60)))
  $q$,
  'a usage bucket with only the original three fields is accepted');

select extensions.is(
  (select timezone from public.usage_buckets
    where device_id = '6b000000-0000-4000-8000-0000000000d1'
      and package_name = 'com.example.legacy'),
  'UTC',
  'a usage bucket that omitted timezone defaults to UTC');

-- Device info: the oldest build sent a flat object with no device-owner keys.
select extensions.lives_ok(
  $q$
    select public.rpc_update_device_info_v1(
      '{"model":"Pixel 4a","release":"13","app_version":"0.5.1","android_version":"13"}'::jsonb)
  $q$,
  'rpc_update_device_info_v1 still accepts the original flat object');

select extensions.is(
  (select info ->> 'app_version' from public.devices
    where id = '6b000000-0000-4000-8000-0000000000d1'),
  '0.5.1',
  'a key on the allow-list is stored');

select extensions.is(
  (select info ->> 'android_version' from public.devices
    where id = '6b000000-0000-4000-8000-0000000000d1'),
  null::text,
  'a key that is not on the allow-list is dropped, not stored and not refused');

-- Acknowledging a policy used to take two arguments; the third was added later
-- with a default, so the old two-argument call has to keep working.
select extensions.throws_ok(
  $q$select public.rpc_ack_policy_v1(1, 'applied')$q$,
  'PT404',
  null,
  'rpc_ack_policy_v1 still resolves the original two-argument call (unknown revision, not a missing function)');

-- The control: the harness has to be able to report a missing function, or
-- every assertion above is a green light wired to nothing.
select extensions.throws_ok(
  $q$select public.rpc_this_was_never_published_v1()$q$,
  '42883',
  null,
  'control: a call to a function that does not exist is reported, not silently passed');

select * from extensions.finish();
rollback;
