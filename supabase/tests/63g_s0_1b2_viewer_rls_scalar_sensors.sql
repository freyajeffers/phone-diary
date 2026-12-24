-- 63g — KB-S0-1B2 (R12-PG-05 remainder): viewer RLS on summaries/context/alerts, the
-- enforcement ledger, and the scalar-sensor vocabulary's privilege boundary.
-- pgTAP: run with `npx supabase test db` or `tools/migrate/run.sh`.
--
-- The sweep migration `20261209220000` did the viewer half of R12-PG-05: three tables lost
-- their API-role grant and `alerts` narrowed its policy to owner/parent. This file pins
-- that state so a later rebuild cannot quietly re-open it, and covers what the migration
-- `20261222103000` adds on top: the sensor vocabulary must not depend on the writer's
-- grants, and an entry may not smuggle a reading beside a non-ok state.
--
-- Every isolation zero below has a one beside it: an owner of the same household reads the
-- row the viewer may not, so "0" means "refused", not "there was nothing there".
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(21);

-- ---------------------------------------------------------------------------
-- fixtures: two households, each with an owner, a viewer and a phone
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('e1000000-0000-0000-0000-0000000000a1'),
  ('e1000000-0000-0000-0000-0000000000a2'),
  ('e1000000-0000-0000-0000-0000000000a3'),
  ('e1000000-0000-0000-0000-0000000000b1'),
  ('e1000000-0000-0000-0000-0000000000b2');

insert into public.users (id, display_name) values
  ('e1000000-0000-0000-0000-0000000000a1', 'A owner'),
  ('e1000000-0000-0000-0000-0000000000a2', 'A viewer'),
  ('e1000000-0000-0000-0000-0000000000a3', 'A child'),
  ('e1000000-0000-0000-0000-0000000000b1', 'B owner'),
  ('e1000000-0000-0000-0000-0000000000b2', 'B viewer');

insert into public.families (id, name, created_by) values
  ('e2000000-0000-0000-0000-0000000000a0', 'House A', 'e1000000-0000-0000-0000-0000000000a1'),
  ('e2000000-0000-0000-0000-0000000000b0', 'House B', 'e1000000-0000-0000-0000-0000000000b1');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-0000-0000-0000000000a0', 'e1000000-0000-0000-0000-0000000000a1', 'owner', 'active'),
  ('e2000000-0000-0000-0000-0000000000a0', 'e1000000-0000-0000-0000-0000000000a2', 'viewer', 'active'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e1000000-0000-0000-0000-0000000000b1', 'owner', 'active'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e1000000-0000-0000-0000-0000000000b2', 'viewer', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id)
values
  ('e3000000-0000-0000-0000-0000000000a3', 'e2000000-0000-0000-0000-0000000000a0',
   'e1000000-0000-0000-0000-0000000000a3', 'A phone', 'k-63g-a', 'fp-63g-a', 'active', 'install-63g-a'),
  ('e3000000-0000-0000-0000-0000000000b1', 'e2000000-0000-0000-0000-0000000000b0',
   null, 'B phone', 'k-63g-b', 'fp-63g-b', 'active', 'install-63g-b');

-- One row per table per household. Written as the owner before the session switches.
insert into public.alerts (family_id, device_id, kind, severity, dedupe_key) values
  ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
   'DEVICE_SILENT', 'warning', '63g-a'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e3000000-0000-0000-0000-0000000000b1',
   'DEVICE_SILENT', 'warning', '63g-b');

insert into public.context_snapshots (family_id, device_id, local_date, fields) values
  ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
   current_date, '{"battery_pct":{"state":"ok","value":50}}'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e3000000-0000-0000-0000-0000000000b1',
   current_date, '{"battery_pct":{"state":"ok","value":50}}');

insert into public.daily_summaries (family_id, device_id, local_date, timezone,
                                    total_foreground_seconds, completeness)
values
  ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
   current_date - 1, 'UTC', 60, 'complete'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e3000000-0000-0000-0000-0000000000b1',
   current_date - 1, 'UTC', 60, 'complete');

insert into public.enforcement_decisions (family_id, device_id, outcome, reason_code) values
  ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3', 'blocked', '63G-A'),
  ('e2000000-0000-0000-0000-0000000000b0', 'e3000000-0000-0000-0000-0000000000b1', 'blocked', '63G-B');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- §1 as viewer A: B's rows are zero, and A's rows are zero too
-- ---------------------------------------------------------------------------
-- A viewer is a member, not a reader (R12-PG-05). The first assertion is the card's
-- acceptance criterion; the second is the stronger statement the sweep actually makes,
-- because "not even her own household" is what distinguishes a role check from a
-- family check.
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-0000000000a2","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'e2000000-0000-0000-0000-0000000000b0'),
  0,
  'viewer A reads none of household B''s alerts');

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'e2000000-0000-0000-0000-0000000000a0'),
  0,
  'and none of her own household''s alerts either: a viewer is a member, not a reader');

-- The other three tables refuse at the grant, which is stronger than a zero-row read:
-- there is no row-level decision left for a policy to get wrong.
select extensions.throws_ok(
  $$select count(*) from public.context_snapshots$$,
  '42501', null,
  'a viewer cannot read context snapshots at all');

select extensions.throws_ok(
  $$select count(*) from public.daily_summaries$$,
  '42501', null,
  'nor daily summaries');

select extensions.throws_ok(
  $$select count(*) from public.enforcement_decisions$$,
  '42501', null,
  'nor the enforcement ledger');

reset role;

-- The zero above is not vacuous: the household B owner reads the row the viewer could not.
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-0000000000b1","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'e2000000-0000-0000-0000-0000000000b0'),
  1,
  'household B''s owner reads that alert: the viewer''s zero was a refusal');

-- And the parent-only RPC still serves an owner, so the closed table did not close the
-- read path with it.
select extensions.is(
  (public.rpc_latest_context_snapshot_v1('e3000000-0000-0000-0000-0000000000b1') ->> 'available')::boolean,
  true,
  'an owner reads the context line through its audited RPC');

reset role;

-- ---------------------------------------------------------------------------
-- §2 the policies themselves, read from the catalogue
-- ---------------------------------------------------------------------------
-- A grant is one line in one migration; these assertions describe the policies, so they
-- hold even if a later migration hands the grant back by accident.
select extensions.is(
  (select count(*)::int
     from pg_class c join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public'
      and c.relname in ('alerts', 'context_snapshots', 'daily_summaries', 'enforcement_decisions')
      and c.relrowsecurity),
  4,
  'all four tables have row level security enabled');

select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass,
                         'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass,
                         'public.enforcement_decisions'::regclass)
      and coalesce(pg_get_expr(p.polqual, p.polrelid), 'true') = 'true'),
  0,
  'no policy on any of the four is the permissive true');

select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass,
                         'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass,
                         'public.enforcement_decisions'::regclass)
      and pg_get_expr(p.polqual, p.polrelid) not like '%has_family_role%'),
  0,
  'every read policy names the role check, not the membership check');

-- WITH CHECK is what constrains a writer. Today there is no writer to constrain: these
-- four tables have SELECT policies only, and the parent's acknowledgement goes through
-- rpc_ack_alert_v1. This assertion is therefore the forward-looking form of the
-- criterion: a write policy may be added later, but not one without a WITH CHECK.
select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass,
                         'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass,
                         'public.enforcement_decisions'::regclass)
      and p.polcmd <> 'r'
      and p.polwithcheck is null),
  0,
  'no write policy exists on the four tables, and any future one must carry WITH CHECK');

-- ---------------------------------------------------------------------------
-- §3 the scalar-sensor vocabulary does not depend on the writer's grants
-- ---------------------------------------------------------------------------
select extensions.is(
  has_function_privilege('authenticated', 'public.context_field_valid(text, jsonb)', 'execute'),
  false,
  'the field vocabulary is internal: no API role executes it');

select extensions.is(
  has_function_privilege('authenticated', 'public.context_sensor_valid(text, jsonb)', 'execute'),
  false,
  'and the sensor vocabulary stays owner-only');

select extensions.is(
  (select p.prosecdef from pg_proc p
    where p.pronamespace = 'public'::regnamespace
      and p.proname = 'pd_context_snapshot_fields_valid'),
  true,
  'the table''s validation trigger runs as its definer: the rule belongs to the table');

select extensions.is(
  (select p.proconfig from pg_proc p
    where p.pronamespace = 'public'::regnamespace
      and p.proname = 'pd_context_snapshot_fields_valid'),
  array['search_path=pg_catalog, public']::text[],
  'and pins its search_path like every other guard (R9-PG-06: pg_catalog first, no pg_temp)');

-- ---------------------------------------------------------------------------
-- §4 an entry is exactly what its state says it is
-- ---------------------------------------------------------------------------
-- Written as the owner: the point is the trigger's vocabulary, and a client has no
-- write grant to reach it with.
select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
            current_date,
            '{"battery_pct": {"state": "unavailable", "value": {"pad": "meet me at the park"}}}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a non-ok state cannot carry a value: that was the bag one key over');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
            current_date,
            '{"battery_pct": {"state": "ok", "value": 50, "note": "and the car"}}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an entry carries state and value and nothing else');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
            current_date,
            '{"sensors": {"state": "ok", "value": {"preview": "tell her I said hi"}}}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a sensor key outside the vocabulary is still refused');

select extensions.lives_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('e2000000-0000-0000-0000-0000000000a0', 'e3000000-0000-0000-0000-0000000000a3',
            current_date,
            '{"battery_pct": {"state": "ok", "value": 50},
              "sensors": {"state": "ok", "value": {"light_lux": 120.5}}}'::jsonb)$$,
  'the readings the vocabulary names are still storable');

-- ---------------------------------------------------------------------------
-- §5 the write path the phone actually uses still works
-- ---------------------------------------------------------------------------
-- The floor is fifteen minutes from the last snapshot this device stored, and §4 wrote
-- one just now. Backdating it is the move 61 makes: the RPC under test is the write, not
-- the throttle. The TTL check ties expires_at to captured_at, so both move.
update public.context_snapshots
   set captured_at = now() - interval '20 minutes',
       expires_at = now() + interval '6 days 23 hours 40 minutes'
 where device_id = 'e3000000-0000-0000-0000-0000000000a3';

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-0000000000a3","role":"authenticated"}';

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct": {"state": "ok", "value": 72},
       "sensors": {"state": "ok", "value": {"light_lux": 120.5}}}') ->> 'stored'),
  'true',
  'a phone stores a snapshot with a sensor reading through the RPC after the revoke');

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct": {"state": "permission_denied"}}') ->> 'throttled'),
  'true',
  'and a second one inside the floor is still throttled, not an error');

reset role;

select * from extensions.finish();

rollback;
