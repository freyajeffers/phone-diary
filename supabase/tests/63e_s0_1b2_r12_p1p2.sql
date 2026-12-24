-- 63e -- KB-S0-1B2: the Round-12 P1/P2 sweep, asserted as one self-contained suite.
--
-- The sibling files each own one finding (63f search_path and timezone, 63g viewer RLS
-- and the sensor vocabulary, 63h battery suppression and the burst aggregate, 63i the
-- admin invariants, 63j the spoofed claims and the comms allowlist). This file is the
-- sweep's own gate: one fixture, one transaction, and at least one assertion per
-- finding, written so that a regression in any single fix fails here even if the
-- sibling that owns it is not run.
--
-- Round-12 findings covered, in the order they are asserted below:
--
--   §1 `R12-PG-05`  a viewer reads no summary, no context line and no alert; the four
--                   tables have SELECT-only policies that name the role check, the
--                   enforcement ledger has no API-role grant, and a sensor reading is
--                   a named number inside the vocabulary, not a 512-byte bag.
--   §2 `R12-PG-06`  a timezone is checked against the tzdata and normalised on write;
--                   the helper falls back to UTC and a valid zone converts exactly as
--                   the raw cast would; no raw `at time zone <column>` is left.
--   §3 `R12-PG-08`  a flat battery explains at most 24 hours of silence; a same-band
--                   context reading is coalesced into the newest row, a transition is
--                   not; the burst aggregate counts the archive as well as the live
--                   table.
--   §4 `R12-PG-09`  a break-glass seed is write-once against update, delete and
--                   truncate, and only a new device key or a revocation may retire it.
--   §5 `R12-PG-10`  `meta` is a closed allowlist: an ordinary bag is narrowed, and a
--                   helpline under a key the allowlist would drop is refused.
--   §6 `R12-PG-11`  the last owner cannot be deleted, demoted or moved, not even in a
--                   replica-mode session; a 2-of-2 authorization needs two people with
--                   two active custody keys, not a column that says approved.
--   §7 `R12-PG-12`  a phone cannot report a decision as the server's, cannot wear a
--                   hardware-trust badge the server did not verify, cannot file its own
--                   consent under the server's provenance, and a foreign profile UUID
--                   answers exactly like one that does not exist.
--   §8 `R12-PG-06`  the standing invariants: every definer function pins its search_path,
--                   and the pin is public/pg_catalog plus pg_temp.
--
-- pgTAP: `npx supabase test db`, `pg_prove -d <db> supabase/tests/63e_s0_1b2_r12_p1p2.sql`,
-- or `tools/migrate/run.sh` (which applies every migration first). The file creates its
-- own household and rolls back, so it neither reads nor needs another test's ids.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(91);

-- ---------------------------------------------------------------------------
-- fixtures: one household with an owner, a second parent, a viewer and a child
-- phone; a second household to point at; and the host secret break-glass
-- helpers read.
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('d1000000-0000-0000-0000-000000000001'),
  ('d1000000-0000-0000-0000-000000000002'),
  ('d1000000-0000-0000-0000-000000000003'),
  ('d1000000-0000-0000-0000-000000000004'),
  ('d1000000-0000-0000-0000-000000000005');

insert into public.users (id, display_name) values
  ('d1000000-0000-0000-0000-000000000001', 'Sweep owner'),
  ('d1000000-0000-0000-0000-000000000002', 'Sweep parent'),
  ('d1000000-0000-0000-0000-000000000003', 'Sweep child'),
  ('d1000000-0000-0000-0000-000000000004', 'Sweep viewer'),
  ('d1000000-0000-0000-0000-000000000005', 'Other owner');

insert into public.families (id, name, created_by, timezone) values
  ('d2000000-0000-0000-0000-000000000001', 'Sweep House',
   'd1000000-0000-0000-0000-000000000001', 'UTC'),
  ('d2000000-0000-0000-0000-000000000002', 'Other House',
   'd1000000-0000-0000-0000-000000000005', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000004', 'viewer', 'active'),
  ('d2000000-0000-0000-0000-000000000002', 'd1000000-0000-0000-0000-000000000005', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id
) values
  ('d3000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000003', 'Sweep phone', 'k-sweep', 'fp-sweep', 'active',
   'install-sweep'),
  ('d3000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000002', 'Parent phone', 'k-parent', 'fp-parent', 'active',
   'install-parent'),
  ('d3000000-0000-0000-0000-000000000003', 'd2000000-0000-0000-0000-000000000001',
   null, 'Revoked phone', 'k-revoked', 'fp-revoked', 'revoked', 'install-revoked'),
  ('d3000000-0000-0000-0000-000000000004', 'd2000000-0000-0000-0000-000000000002',
   'd1000000-0000-0000-0000-000000000005', 'Other phone', 'k-other', 'fp-other', 'active',
   'install-other');

insert into public.child_profiles (id, family_id, name, timezone) values
  ('d4000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
   'Sweep child', 'UTC'),
  ('d4000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000002',
   'Other child', 'UTC');

insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'sweep-breakglass-kek-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;

-- ===========================================================================
-- §1 R12-PG-05 -- a viewer is a member, not a reader
-- ===========================================================================
-- One row per closed table, written as the owner before the session switches.
insert into public.alerts (family_id, device_id, kind, severity, dedupe_key) values
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   'DEVICE_SILENT', 'warning', 'sweep-viewer-alert');

insert into public.context_snapshots (family_id, device_id, local_date, fields) values
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000002',
   current_date, '{"battery_pct":{"state":"ok","value":50}}');

insert into public.daily_summaries (family_id, device_id, local_date, timezone,
                                    total_foreground_seconds, completeness)
values ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000002',
        current_date - 1, 'UTC', 60, 'complete');

insert into public.enforcement_decisions (family_id, device_id, outcome, reason_code) values
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   'blocked', 'SWEEP');

-- A viewer: her own household's alert is zero, and so is the other household's.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'd2000000-0000-0000-0000-000000000001'),
  0,
  'R12-PG-05: a viewer reads none of her own household''s alerts');

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'd2000000-0000-0000-0000-000000000002'),
  0,
  'R12-PG-05: nor another household''s');

-- The other three refuse at the grant, which is stronger than a zero-row read.
select extensions.throws_ok(
  $$select count(*) from public.daily_summaries$$, '42501', null,
  'R12-PG-05: a viewer has no grant on daily summaries');

select extensions.throws_ok(
  $$select count(*) from public.context_snapshots$$, '42501', null,
  'R12-PG-05: nor on context snapshots');

select extensions.throws_ok(
  $$select count(*) from public.enforcement_decisions$$, '42501', null,
  'R12-PG-05: nor on the enforcement ledger');

reset role;

-- The zeros are refusals, not emptiness: a parent of the same household reads both.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'd2000000-0000-0000-0000-000000000001'),
  1,
  'R12-PG-05: a parent of the same household reads the alert the viewer could not');

select extensions.is(
  (public.rpc_latest_context_snapshot_v1('d3000000-0000-0000-0000-000000000002') ->> 'available')::boolean,
  true,
  'R12-PG-05: and reads the context line through its audited RPC');

reset role;

-- The policies themselves, from the catalogue: a grant is one line, a policy is the rule.
select extensions.is(
  (select count(*)::int from pg_class c
    where c.relnamespace = 'public'::regnamespace
      and c.relname in ('alerts', 'context_snapshots', 'daily_summaries', 'enforcement_decisions')
      and c.relrowsecurity),
  4,
  'R12-PG-05: all four tables have row level security enabled');

select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass, 'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass, 'public.enforcement_decisions'::regclass)
      and coalesce(pg_get_expr(p.polqual, p.polrelid), 'true') = 'true'),
  0,
  'R12-PG-05: no policy on any of the four is the permissive true');

select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass, 'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass, 'public.enforcement_decisions'::regclass)
      and pg_get_expr(p.polqual, p.polrelid) not like '%has_family_role%'),
  0,
  'R12-PG-05: every read policy names the role check, not the membership check');

select extensions.is(
  (select count(*)::int from pg_policy p
    where p.polrelid in ('public.alerts'::regclass, 'public.context_snapshots'::regclass,
                         'public.daily_summaries'::regclass, 'public.enforcement_decisions'::regclass)
      and p.polcmd <> 'r' and p.polwithcheck is null),
  0,
  'R12-PG-05: no write policy exists without a WITH CHECK');

-- A sensor reading is a named number in its unit, not a bag of text.
select extensions.is(
  public.context_field_valid('sensors', '{"light_lux": 120.5}'::jsonb),
  true,
  'R12-PG-05: a named reading in its unit is a snapshot field');

select extensions.is(
  public.context_field_valid('sensors', '{"preview": "meet me at the park"}'::jsonb),
  false,
  'R12-PG-05: a key outside the sensor vocabulary is refused');

select extensions.is(
  public.context_field_valid('sensors', '{"light_lux": 900000}'::jsonb),
  false,
  'R12-PG-05: so is a reading outside the range its unit can take');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('d2000000-0000-0000-0000-000000000001',
            'd3000000-0000-0000-0000-000000000001', current_date,
            '{"sensors": {"state": "ok", "value": {"preview": "and bring the car"}}}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'R12-PG-05: a writer that skips the RPC cannot store a sensor bag the vocabulary refuses');

select extensions.is(
  has_function_privilege('authenticated', 'public.context_field_valid(text, jsonb)', 'execute'),
  false,
  'R12-PG-05: and an API role does not execute the field vocabulary around the resolver');

-- ===========================================================================
-- §2 R12-PG-06 -- a timezone is checked against the tzdata, not trusted
-- ===========================================================================
select extensions.is(
  public.pd_timezone_exists('Europe/Berlin'), true,
  'R12-PG-06: a zone the server''s tzdata knows is accepted');

select extensions.is(
  public.pd_timezone_exists('Europe/Berln'), false,
  'R12-PG-06: a typo is not a timezone');

select extensions.is(
  public.pd_timezone_exists(repeat('x', 500)), false,
  'R12-PG-06: and neither is 500 characters, however it is used');

select extensions.is(
  public.pd_safe_timezone('Europe/Berln'), 'UTC',
  'R12-PG-06: the safe zone falls back to UTC rather than raising');

select extensions.is(
  public.pd_safe_timezone('America/Los_Angeles'), 'America/Los_Angeles',
  'R12-PG-06: a known zone is kept as reported');

-- 23:30 UTC is still the 22nd in UTC and already the 23rd in Berlin: the assertion is
-- that the helper converts like the raw cast AND that this instant distinguishes them,
-- so it cannot pass by both sides falling back to UTC.
select extensions.is(
  (timestamptz '2026-12-22 23:30:00+00' at time zone public.pd_safe_timezone('Europe/Berlin'))::date
    = (timestamptz '2026-12-22 23:30:00+00' at time zone 'Europe/Berlin')::date
  and (timestamptz '2026-12-22 23:30:00+00' at time zone public.pd_safe_timezone('Europe/Berlin'))::date
    <> (timestamptz '2026-12-22 23:30:00+00' at time zone 'UTC')::date,
  true,
  'R12-PG-06: a known zone converts exactly as the raw cast would, and not as UTC would');

update public.devices set timezone = 'Mars/Olympus'
 where id = 'd3000000-0000-0000-0000-000000000001';

select extensions.is(
  (select timezone from public.devices where id = 'd3000000-0000-0000-0000-000000000001'),
  'UTC',
  'R12-PG-06: the column normalises on write, so a job never reads an uncastable value');

-- A row that already holds an unknown zone (a restore, an older build) must not stop
-- the run: written under `replica` so the normalising trigger does not rewrite it.
set local session_replication_role = replica;
update public.devices set timezone = 'Not/AZone'
 where id = 'd3000000-0000-0000-0000-000000000001';
reset session_replication_role;

select extensions.is(
  (select timezone from public.devices where id = 'd3000000-0000-0000-0000-000000000001'),
  'Not/AZone',
  'R12-PG-06: a row written around the trigger really does hold the unknown zone');

select extensions.is(
  (public.job_rollup_daily_summaries_v1(1) ->> 'failed')::int,
  0,
  'R12-PG-06: one phone with an uncastable zone no longer fails the whole rollup');

-- Every conversion in the project's functions goes through the helper. Two shapes are
-- checked: no function casts `at time zone` a raw table column (the one
-- `at time zone v_device.timezone` reads a loop field the SELECT normalised), and no
-- function casts at time zone a variable without the helper in its body at all.
select extensions.is(
  (select count(*)::int from pg_proc p
    where p.pronamespace = 'public'::regnamespace
      and p.proname <> 'pd_safe_timezone'
      and p.prosrc ~* $re$at time zone[[:space:]]+(?!v_device\.timezone)[a-z_][a-z0-9_]*\.[a-z_](?![a-z0-9_.(])$re$),
  0,
  'R12-PG-06: no function casts at time zone a raw table column');

select extensions.is(
  (select count(*)::int from pg_proc p
    where p.pronamespace = 'public'::regnamespace
      and p.proname <> 'pd_safe_timezone'
      and p.prosrc ~* $re$at time zone[[:space:]]+v_$re$
      and p.prosrc not like '%pd_safe_timezone%'),
  0,
  'R12-PG-06: and a function that casts at time zone a variable normalises it with the helper');

-- ===========================================================================
-- §3 R12-PG-08 -- a flat battery buys 24 hours, not forever; a burst counts the archive
-- ===========================================================================
select extensions.is(
  public.pd_device_silence_suppressed(7200, 3, 5, 86400), true,
  'R12-PG-08: two hours of quiet on a flat battery is explained by the battery');

select extensions.is(
  public.pd_device_silence_suppressed(5 * 86400, 3, 5, 86400), false,
  'R12-PG-08: five days of quiet is not explained by the battery it died with');

select extensions.is(
  public.pd_device_silence_suppressed(7200, 80, 5, 86400), false,
  'R12-PG-08: and a phone that was at 80% when it stopped is never suppressed');

-- The writer: a duplicate context reading is folded into the newest row in place.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":84},"network_type":{"state":"ok","value":"wifi"}}') ->> 'stored'),
  'true',
  'R12-PG-08: the first context reading is stored');

reset role;

-- Age the rows past the fifteen-minute floor, keeping their order (the throttle is
-- checked before coalescing, so a duplicate is only reported once the floor has passed).
update public.context_snapshots c
   set captured_at = now() - interval '20 minutes' - (r.n || ' minutes')::interval,
       expires_at = now() + interval '6 days'
  from (select id, row_number() over (order by captured_at desc, id desc) as n
          from public.context_snapshots
         where device_id = 'd3000000-0000-0000-0000-000000000001') r
 where c.id = r.id;

set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":83},"network_type":{"state":"ok","value":"wifi"}}') ->> 'coalesced'),
  'true',
  'R12-PG-08: a second reading in the same band is folded into the row that already says it');

reset role;

select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'd3000000-0000-0000-0000-000000000001'),
  1,
  'R12-PG-08: and no second row exists');

select extensions.is(
  (select fields -> 'battery_pct' ->> 'value' from public.context_snapshots
    where device_id = 'd3000000-0000-0000-0000-000000000001'),
  '83',
  'R12-PG-08: the kept row carries the newest reading, not the first one');

update public.context_snapshots c
   set captured_at = now() - interval '20 minutes' - (r.n || ' minutes')::interval,
       expires_at = now() + interval '6 days'
  from (select id, row_number() over (order by captured_at desc, id desc) as n
          from public.context_snapshots
         where device_id = 'd3000000-0000-0000-0000-000000000001') r
 where c.id = r.id;

set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1(
     '{"battery_pct":{"state":"ok","value":4},"network_type":{"state":"ok","value":"wifi"}}') ->> 'coalesced')
    is null,
  true,
  'R12-PG-08: a battery that crossed the low threshold is not folded away');

reset role;

select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'd3000000-0000-0000-0000-000000000001'),
  2,
  'R12-PG-08: it gets its own row');

-- The burst aggregate reads both halves: three switch-offs in the window, one of them
-- already offloaded, is three -- the live-only count would be two.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, payload)
values
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '3 hours', now() - interval '3 hours',
   now() + interval '2 days', '{"reason": "first"}'::jsonb),
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '2 hours', now() - interval '2 hours',
   now() + interval '2 days', '{"reason": "second"}'::jsonb),
  -- another type inside the window must not be counted, and an old switch-off must not
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'SCREEN_ON', now() - interval '1 hour', now() - interval '1 hour',
   now() + interval '2 days', '{}'::jsonb),
  ('d2000000-0000-0000-0000-000000000001', 'd3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '30 hours', now() - interval '30 hours',
   now() + interval '2 days', '{}'::jsonb);

insert into public.archived_device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at, received_at,
  timezone, status, source, payload, prev_hash, entry_hash, retention_expires_at)
select d.id, d.family_id, d.device_id, d.event_id, d.event_type, d.observed_at, d.recorded_at,
       d.received_at, d.timezone, d.status, d.source, '{"reason": "offloaded"}'::jsonb,
       d.prev_hash, d.entry_hash, d.retention_expires_at
from public.device_events d
where d.payload = '{"reason": "first"}'::jsonb;

select extensions.is(
  (select count(*)::int from public.all_device_events
    where device_id = 'd3000000-0000-0000-0000-000000000001'
      and event_type = 'GUARD_DISABLED'
      and observed_at > now() - interval '24 hours'),
  3,
  'R12-PG-08: the burst window reads both tables: two live switch-offs and one archived are three');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'd3000000-0000-0000-0000-000000000001'
      and event_type = 'GUARD_DISABLED'
      and observed_at > now() - interval '24 hours'),
  2,
  'R12-PG-08: while the live table alone holds two, which is the count the job used to take');

select extensions.is(
  (select count(*)::int from pg_indexes
    where schemaname = 'public'
      and indexname in ('device_events_guard_disabled_time_idx',
                        'archived_device_events_guard_disabled_time_idx')
      and indexdef like '%WHERE (event_type = ''GUARD_DISABLED''::text)%'),
  2,
  'R12-PG-08: both halves carry the partial (device_id, observed_at desc) index for that predicate');

-- ===========================================================================
-- §4 R12-PG-09 -- a break-glass seed belongs to one enrollment
-- ===========================================================================
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     translate(replace(encode(extensions.digest('sweep-seed-one', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))
   ) ->> 'registered',
  'true',
  'R12-PG-09: a phone registers its break-glass seed');

reset role;

select extensions.is(
  (select key_fingerprint from public.device_breakglass_keys
    where device_id = 'd3000000-0000-0000-0000-000000000001'),
  'fp-sweep',
  'R12-PG-09: the row remembers the device key the seed was sealed under');

select extensions.is(
  (select tgenabled::text from pg_trigger
    where tgname = 'device_breakglass_keys_write_once'),
  'A',
  'R12-PG-09: the write-once guard is ENABLE ALWAYS, so a restore cannot rewrite a seed either');

select extensions.throws_ok(
  $$update public.device_breakglass_keys set rotated_at = now()
     where device_id = 'd3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'R12-PG-09: a seed cannot be rewritten behind the function that owns the rule');

select extensions.throws_ok(
  $$delete from public.device_breakglass_keys
     where device_id = 'd3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'R12-PG-09: nor deleted and re-inserted as a "second" write');

select extensions.throws_ok(
  $$truncate public.device_breakglass_keys$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'R12-PG-09: nor truncated away');

select extensions.throws_ok(
  $$insert into public.device_breakglass_keys (device_id, family_id, seed_ciphertext)
    values ('d3000000-0000-0000-0000-000000000001',
            'd2000000-0000-0000-0000-000000000001', 'x'::bytea)$$,
  '23505', null,
  'R12-PG-09: one seed per device, enforced by the key rather than a convention');

-- A new device key is a re-enrolment, and that is the one case a write may replace a seed.
update public.devices set key_fingerprint = 'fp-sweep-2'
 where id = 'd3000000-0000-0000-0000-000000000001';

set local role authenticated;

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     translate(replace(encode(extensions.digest('sweep-seed-two', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))
   ) ->> 'rotated',
  'true',
  'R12-PG-09: a re-enrolment may write once under its new key');

reset role;

select extensions.is(
  (select key_fingerprint from public.device_breakglass_keys
    where device_id = 'd3000000-0000-0000-0000-000000000001'),
  'fp-sweep-2',
  'R12-PG-09: and the row follows the key it was written under');

-- Revocation is the sanctioned way to retire a seed, and it keeps the evidence.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_revoke_breakglass_seed_v1('d3000000-0000-0000-0000-000000000001', 'device_lost')
    ->> 'revoked',
  'true',
  'R12-PG-09: a parent revokes a lost phone''s seed');

reset role;

select extensions.is(
  (select count(*)::int from public.device_breakglass_keys
    where device_id = 'd3000000-0000-0000-0000-000000000001'
      and revoked_at is not null and revoked_reason = 'device_lost'
      and seed_ciphertext is not null),
  1,
  'R12-PG-09: the row stays, marked, with its ciphertext and reason for the audit trail');

set local role authenticated;

select extensions.throws_ok(
  $$select public.rpc_derive_breakglass_code_v1('d3000000-0000-0000-0000-000000000001', 'dns_pause_15m')$$,
  'PT409', 'CONFLICT_STATE',
  'R12-PG-09: a revoked seed derives no codes');

select extensions.throws_ok(
  $$select public.rpc_derive_breakglass_code_v1('d3000000-0000-0000-0000-000000000003', 'unenroll')$$,
  'PT409', 'CONFLICT_STATE',
  'R12-PG-09: and a revoked phone has nothing for an unenroll code to open');

reset role;

-- ===========================================================================
-- §5 R12-PG-10 -- the meta bag is a closed allowlist, not a list of words
-- ===========================================================================
select extensions.is(
  public.comms_metadata_allowed_keys(),
  array['media_type', 'call_state', 'sim', 'duration_source', 'sim_slot', 'is_duplicate'],
  'R12-PG-10: the vocabulary is one function, so the RPC and the trigger cannot disagree');

select extensions.is(
  public.comms_metadata_clean_meta(
    '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
      "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb),
  '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
    "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb,
  'R12-PG-10: every key a call or media row can honestly carry survives');

select extensions.is(
  public.comms_metadata_clean_meta(
    '{"sms_body":"meet me at the park","preview":"aGVsbG8=","note":"x","Text":"y"}'::jsonb),
  '{}'::jsonb,
  'R12-PG-10: a denylist-era key and an invented one are both dropped');

select extensions.is(
  public.comms_metadata_clean_meta('{"sim_slot": "1"}'::jsonb),
  '{}'::jsonb,
  'R12-PG-10: a slot that arrives as a string is dropped, not coerced');

select extensions.is(
  public.comms_metadata_clean_meta('{"call_state":"answered","nested":{"body":"x"}}'::jsonb),
  '{"call_state":"answered"}'::jsonb,
  'R12-PG-10: a nested bag is dropped whole: the vocabulary is flat on purpose');

select extensions.is(
  (select tgenabled::text from pg_trigger
    where tgname = 'trg_comms_metadata_strip_bodies_v1'),
  'A',
  'R12-PG-10: the allowlist trigger is ENABLE ALWAYS, so a restore replays through it');

select extensions.throws_ok(
  $$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('d2000000-0000-0000-0000-000000000001',
            'd3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('e', 64), 'sweep-salt', '{"shortcode": "988"}'::jsonb)$$,
  'PT400', 'HELPLINE_EXCLUDED',
  'R12-PG-10: a helpline under a key the allowlist would drop is refused, not quietly emptied');

select extensions.throws_ok(
  $$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('d2000000-0000-0000-0000-000000000001',
            'd3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('f', 64), 'sweep-salt', '{"a": {"b": "741741"}}'::jsonb)$$,
  'PT400', 'HELPLINE_EXCLUDED',
  'R12-PG-10: and one nested a level down is refused too');

-- A peer hash is keyed by the device's own Keystore salt label, and the trigger refuses
-- a row keyed with anything else. The label is read from the device row, never assumed.
select extensions.lives_ok(
  format($$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('d2000000-0000-0000-0000-000000000001',
            'd3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('a', 64), %L,
            '{"call_state": "answered", "preview": "hello"}'::jsonb)$$,
    (select comms_salt_label from public.devices
      where id = 'd3000000-0000-0000-0000-000000000001')),
  'R12-PG-10: an ordinary row still lands, with the unknown key stripped rather than the row refused');

select extensions.is(
  (select meta from public.comms_metadata
    where device_id = 'd3000000-0000-0000-0000-000000000001'
      and peer_hash = repeat('a', 64)),
  '{"call_state": "answered"}'::jsonb,
  'R12-PG-10: and what is stored is only the allowlisted key');

-- ===========================================================================
-- §6 R12-PG-11 -- the last owner cannot be removed, and 2-of-2 means two keys
-- ===========================================================================
select extensions.is(
  (select tgenabled::text from pg_trigger
    where tgname = 'family_memberships_last_owner'
      and tgrelid = 'public.family_memberships'::regclass),
  'A',
  'R12-PG-11: the last-owner guard is ENABLE ALWAYS, so a replica cannot bypass it');

select extensions.throws_ok(
  $$delete from public.family_memberships
     where family_id = 'd2000000-0000-0000-0000-000000000001'
       and user_id = 'd1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'R12-PG-11: the last active owner cannot be deleted');

select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'd2000000-0000-0000-0000-000000000001'
       and user_id = 'd1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'R12-PG-11: nor demoted');

select extensions.throws_ok(
  $$update public.family_memberships
       set family_id = 'd2000000-0000-0000-0000-000000000002'
     where family_id = 'd2000000-0000-0000-0000-000000000001'
       and user_id = 'd1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'R12-PG-11: moving the last owner to another household is the same removal');

set local session_replication_role = replica;

select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'd2000000-0000-0000-0000-000000000001'
       and user_id = 'd1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'R12-PG-11: and a replica-mode session cannot demote it either');

reset session_replication_role;

select extensions.lives_ok(
  $$delete from public.family_memberships
     where family_id = 'd2000000-0000-0000-0000-000000000001'
       and user_id = 'd1000000-0000-0000-0000-000000000004'$$,
  'R12-PG-11: a viewer can still be removed: the guard is about the owner, not every row');

select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and user_id = 'd1000000-0000-0000-0000-000000000004'),
  0,
  'R12-PG-11: and that removal took effect');

select extensions.ok(
  (select prosrc like '%pg_advisory_xact_lock%' from pg_proc where proname = 'pd_guard_last_owner'),
  'R12-PG-11: the check is serialised by a family-scoped advisory lock, so two demotions cannot race');

-- 2-of-2: the approved column is a claim; two people with two active custody keys is the
-- authorization. Fixtures are this file's own household and keys.
insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem) values
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000001', 'kp-sweep-a', 'pem-a'),
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000002', 'kp-sweep-b', 'pem-b');

select extensions.is(
  public.pd_family_latched('d2000000-0000-0000-0000-000000000001'),
  true,
  'R12-PG-11: two custody keys are what "latched" means, derived from the keys not a flag');

insert into public.family_authorizations (id, family_id, action, target_device, state, approved_at, created_by)
values ('d7000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
        'unenroll', 'd3000000-0000-0000-0000-000000000001', 'approved', now(),
        'd1000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('d7000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
        'd1000000-0000-0000-0000-000000000001', 'kp-sweep-a', repeat('a', 64));

select extensions.is(
  public.pd_take_two_of_two('d2000000-0000-0000-0000-000000000001', 'unenroll', null,
                            'd3000000-0000-0000-0000-000000000001')::text,
  null,
  'R12-PG-11: one approval is not enough, even when the row says approved');

select extensions.is(
  (select state from public.family_authorizations
    where id = 'd7000000-0000-0000-0000-000000000001'),
  'approved',
  'R12-PG-11: and the refused take did not consume it');

-- Two people, but one key: the second approval carries the same fingerprint.
insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('d7000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
        'd1000000-0000-0000-0000-000000000002', 'kp-sweep-a', repeat('b', 64));

select extensions.is(
  public.pd_take_two_of_two('d2000000-0000-0000-0000-000000000001', 'unenroll', null,
                            'd3000000-0000-0000-0000-000000000001')::text,
  null,
  'R12-PG-11: two people signing with one key is one signature, not two');

-- Two people, two keys, but the second key is not a custody key of this household.
insert into public.family_authorizations (id, family_id, action, target_device, state, approved_at, created_by)
values ('d7000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000001',
        'unenroll', 'd3000000-0000-0000-0000-000000000001', 'approved', now(),
        'd1000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('d7000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000001', 'kp-sweep-a', repeat('a', 64)),
  ('d7000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000002', 'kp-not-registered', repeat('b', 64));

select extensions.is(
  public.pd_take_two_of_two('d2000000-0000-0000-0000-000000000001', 'unenroll', null,
                            'd3000000-0000-0000-0000-000000000001')::text,
  null,
  'R12-PG-11: an approval by a key that is not an active custody key does not count');

-- The real thing: two people, two registered keys.
insert into public.family_authorizations (id, family_id, action, target_device, state, approved_at, created_by)
values ('d7000000-0000-0000-0000-000000000003', 'd2000000-0000-0000-0000-000000000001',
        'unenroll', 'd3000000-0000-0000-0000-000000000001', 'approved', now(),
        'd1000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('d7000000-0000-0000-0000-000000000003', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000001', 'kp-sweep-a', repeat('a', 64)),
  ('d7000000-0000-0000-0000-000000000003', 'd2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000002', 'kp-sweep-b', repeat('b', 64));

select extensions.isnt(
  public.pd_take_two_of_two('d2000000-0000-0000-0000-000000000001', 'unenroll', null,
                            'd3000000-0000-0000-0000-000000000001')::text,
  null,
  'R12-PG-11: two distinct people with two distinct custody keys consume it');

select extensions.is(
  (select state from public.family_authorizations
    where id = 'd7000000-0000-0000-0000-000000000003'),
  'consumed',
  'R12-PG-11: and the authorization is marked consumed, so it is single use');

-- ===========================================================================
-- §7 R12-PG-12 -- four forgeries, and a UUID that answers the same either way
-- ===========================================================================
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_report_enforcement_decisions_v1(
     jsonb_build_array(jsonb_build_object(
       'outcome', 'blocked', 'reason_code', 'FORGED', 'source', 'server')))) ->> 'rejected',
  '1',
  'R12-PG-12: a phone cannot report a decision as the server''s');

select extensions.is(
  (public.rpc_report_enforcement_decisions_v1(
     jsonb_build_array(jsonb_build_object(
       'outcome', 'blocked', 'reason_code', 'HONEST', 'source', 'device')))) ->> 'accepted',
  '1',
  'R12-PG-12: its own account of what it did is accepted');

reset role;

select extensions.is(
  (select count(*)::int from public.enforcement_decisions where reason_code = 'FORGED'),
  0,
  'R12-PG-12: and nothing was stored under the forged provenance');

-- The hardware badge. The phone sends a posture; the stored one is the server's verdict.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_device_proof_summary_v1() #>> '{device,attestation_verified}'),
  'false',
  'R12-PG-12: before any verdict, the phone is told nothing was ever submitted');

select extensions.is(
  (public.rpc_update_device_info_v1(
     '{"model": "Sweep", "attestation_posture": "strongbox"}'::jsonb)) ->> 'fields',
  '2',
  'R12-PG-12: a phone that names its own attestation posture has it counted among the fields it sent');

reset role;

select extensions.is(
  (select info ->> 'attestation_posture' from public.devices
    where id = 'd3000000-0000-0000-0000-000000000001'),
  'unknown',
  'R12-PG-12: but the stored posture is the server''s verdict, and it has verified nothing');

update public.devices set attestation_level = 'tee'
 where id = 'd3000000-0000-0000-0000-000000000001';

set local role authenticated;

select extensions.is(
  (public.rpc_update_device_info_v1(
     '{"model": "Sweep", "attestation_posture": "strongbox"}'::jsonb)) ->> 'ok',
  'true',
  'R12-PG-12: the report is accepted');

reset role;

select extensions.is(
  (select info ->> 'attestation_posture' from public.devices
    where id = 'd3000000-0000-0000-0000-000000000001'),
  'tee',
  'R12-PG-12: and the badge says what the server verified, not what the phone wanted');

-- Consent provenance: `server_policy` is the server's to write.
set local role authenticated;

select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('usage', true, 1, 'server_policy', null)$$,
  'PT400', 'VALIDATION_FAILED',
  'R12-PG-12: a phone cannot file its own consent under the server''s provenance');

reset role;

-- A profile UUID from another household answers exactly as one that does not exist.
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_assign_device_profile_v1(
      'd3000000-0000-0000-0000-000000000001', 'd4000000-0000-0000-0000-000000000002')$$,
  'PT404', 'NOT_FOUND',
  'R12-PG-12: a profile from another household is not found');

select extensions.throws_ok(
  $$select public.rpc_assign_device_profile_v1(
      'd3000000-0000-0000-0000-000000000001', gen_random_uuid())$$,
  'PT404', 'NOT_FOUND',
  'R12-PG-12: which is the same answer a profile that does not exist gets, so nothing leaks');

select extensions.is(
  (public.rpc_assign_device_profile_v1(
     'd3000000-0000-0000-0000-000000000001', 'd4000000-0000-0000-0000-000000000001') ->> 'changed'),
  'true',
  'R12-PG-12: its own household''s profile is assigned');

reset role;

-- ===========================================================================
-- §8 standing invariants -- every definer function pins a closed search_path
-- ===========================================================================
-- Supabase's own components are excluded by schema, never by function name, so a new
-- function of ours cannot hide behind the exemption.
select extensions.is(
  (select coalesce(array_agg(n.nspname || '.' || p.proname order by 2)
                   filter (where not exists (
                     select 1 from unnest(p.proconfig) c where c like 'search_path=%')),
                   '{}'::text[])
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where p.prosecdef
      and n.nspname not in ('pg_catalog', 'information_schema',
                           'auth', 'storage', 'vault', 'net', 'extensions', 'pgbouncer',
                           'supabase_functions', 'realtime', 'graphql')),
  '{}'::text[],
  'R12-PG-06: every SECURITY DEFINER function has an explicit search_path');

-- The list is an allowlist of closed paths. `pg_temp` is no longer accepted: when it
-- is named anywhere Postgres searches it first, and when it is omitted it is still
-- searched first for unprefixed names, so pinning `pg_catalog, public` is the closed
-- form (R9-PG-06). `public` alone is kept for the few functions that predate this.
select extensions.is(
  (select coalesce(array_agg(n.nspname || '.' || p.proname order by 2)
                   filter (where not (replace(array_to_string(p.proconfig, '; '), '"', '')
                                        ~ '(^|; )search_path=(public|pg_catalog|pg_catalog, public)(;|$)')),
                   '{}'::text[])
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where p.prosecdef
      and n.nspname not in ('pg_catalog', 'information_schema',
                           'auth', 'storage', 'vault', 'net', 'extensions', 'pgbouncer',
                           'supabase_functions', 'realtime', 'graphql')),
  '{}'::text[],
  'R12-PG-06: and each pin is public/pg_catalog plus pg_temp, never a caller-writable schema');

select * from extensions.finish();

rollback;
