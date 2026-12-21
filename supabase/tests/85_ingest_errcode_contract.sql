-- 85 - the ingest boundary keeps the refusal's own errcode *and* its own words.
-- pgTAP: run with `npx supabase test db`
--
-- `ingest_events_for_device` wraps its insert in `exception when others`, because one
-- row that cannot parse into the typed columns fails the whole batch. That handler must
-- not also rewrite a refusal that already has a meaning of its own:
--
--   * `device_events_known_type` raises PT422 for an event type outside the closed
--     vocabulary, with a detail naming the type - a row that parsed and was refused,
--     which the client's poison-pill bisect treats differently from a parse failure
--     (`sync/PoisonPill.kt`) and which a parent reading a sync problem needs to see;
--   * a row whose `event_id` is not a UUID or whose `observed_at` is not a timestamp is
--     a parse failure with no PT errcode of its own, and stays the generic PT400.
--
-- This file pins the contract from the outside (through rpc_ingest_events_v1), so a
-- future `create or replace` of the function cannot silently flatten it again - which
-- is exactly what happened between 20261218033000 (PT422 -> PT400) and
-- 20261219073000 (errcode restored, detail still rewritten).
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

-- ---------------------------------------------------------------------------
-- fixtures: one family, one parent, one enrolled phone
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('85858585-0000-0000-0000-000000000001'),
  ('85858585-0000-0000-0000-000000000002');
insert into public.users (id, display_name) values
  ('85858585-0000-0000-0000-000000000001', 'Errcode parent'),
  ('85858585-0000-0000-0000-000000000002', 'Errcode phone');
insert into public.families (id, name, created_by) values
  ('85868686-0000-0000-0000-000000000001', 'Errcode family',
   '85858585-0000-0000-0000-000000000001');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('85868686-0000-0000-0000-000000000001', '85858585-0000-0000-0000-000000000001',
   'owner', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('85878787-0000-0000-0000-000000000001', '85868686-0000-0000-0000-000000000001',
   '85858585-0000-0000-0000-000000000002', 'Errcode device', 'key-err', 'fp-err', 'active');

-- Run a statement and report what it raised as `SQLSTATE|detail`, or `none` if it
-- returned. A TAP assertion cannot see the detail of an exception it only expects,
-- so this is how the detail itself is pinned.
create or replace function pg_temp.refusal(p_sql text) returns text
language plpgsql as $fn$
declare
  v_state text;
  v_detail text;
begin
  execute p_sql;
  return 'none';
exception when others then
  get stacked diagnostics v_state = returned_sqlstate, v_detail = pg_exception_detail;
  return v_state || '|' || coalesce(v_detail, '<no detail>');
end;
$fn$;

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"85858585-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

-- ---------------------------------------------------------------------------
-- an unknown type keeps the trigger's PT422 and the trigger's detail
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '85888888-0000-0000-0000-000000000001',
      'event_type', 'MADE_UP_EVENT',
      'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', '{}'::jsonb)))$$,
  'PT422', 'VALIDATION_FAILED',
  'a type outside the closed vocabulary is refused with PT422, not flattened to PT400');

select extensions.is(
  pg_temp.refusal($$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '85888888-0000-0000-0000-000000000001',
      'event_type', 'MADE_UP_EVENT',
      'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', '{}'::jsonb)))$$),
  'PT422|unknown event_type MADE_UP_EVENT',
  'and the detail still names the type the trigger refused, not a generic sentence');

-- ---------------------------------------------------------------------------
-- a row that cannot parse is still the generic PT400 with its own detail
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '85888888-0000-0000-0000-000000000002',
      'event_type', 'SCREEN_ON',
      'observed_at', 'not-a-timestamp',
      'payload', '{}'::jsonb)))$$,
  'PT400', 'VALIDATION_FAILED',
  'an observed_at that is not a timestamp is a parse failure: PT400');

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', 'not-a-uuid',
      'event_type', 'SCREEN_ON',
      'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', '{}'::jsonb)))$$,
  'PT400', 'VALIDATION_FAILED',
  'an event_id that is not a UUID is a parse failure: PT400');

select extensions.is(
  pg_temp.refusal($$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', '85888888-0000-0000-0000-000000000002',
      'event_type', 'SCREEN_ON',
      'observed_at', 'not-a-timestamp',
      'payload', '{}'::jsonb)))$$),
  'PT400|event batch contains an invalid typed field',
  'the parse failure keeps the generic sentence the bisect logic expects');

-- ---------------------------------------------------------------------------
-- and nothing from either refusal was stored
-- ---------------------------------------------------------------------------
reset role;
select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = '85878787-0000-0000-0000-000000000001'),
  0,
  'a refused batch stores no rows');

select * from extensions.finish();
rollback;
