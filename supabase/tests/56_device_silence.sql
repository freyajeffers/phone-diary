-- 56 — a phone that stops checking in is an alert a parent owns
-- pgTAP: run with `supabase test db`
--
-- The sentences a parent sees are the portal's (views.js); what is under test here is the
-- fact behind them: one open alert per silent phone, no alert for a phone that said it was
-- about to die, a parent's acknowledgement that is idempotent and audited, and rows a
-- stranger cannot read.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(20);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
-- Every phone already in this database is made to look alive first. The job counts silence
-- across the whole installation, so a developer's seeded demo phone that has sat unused for
-- five hours is silent too — and a silent count of three instead of two would then depend on
-- the wall clock rather than on the fixtures below. Rolled back with the rest of the file.
update public.devices set last_seen_at = now() where id::text not like 'd6000000%';

insert into auth.users (id) values
  ('a6000000-0000-0000-0000-000000000001'),
  ('a6000000-0000-0000-0000-000000000002'),
  ('a6000000-0000-0000-0000-000000000003');

insert into public.users (id, display_name) values
  ('a6000000-0000-0000-0000-000000000001', 'Parent one'),
  ('a6000000-0000-0000-0000-000000000002', 'Parent two'),
  ('a6000000-0000-0000-0000-000000000003', 'A phone');

insert into public.families (id, name, created_by, timezone) values
  ('c6000000-0000-0000-0000-000000000001', 'Quiet House', 'a6000000-0000-0000-0000-000000000001', 'UTC'),
  ('c6000000-0000-0000-0000-000000000002', 'Other House', 'a6000000-0000-0000-0000-000000000002', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c6000000-0000-0000-0000-000000000001', 'a6000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c6000000-0000-0000-0000-000000000002', 'a6000000-0000-0000-0000-000000000002', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, last_seen_at, info)
values
  -- silent for five hours, nothing on record about its battery
  ('d6000000-0000-0000-0000-000000000001', 'c6000000-0000-0000-0000-000000000001',
   null, 'Quiet phone', 'k', 'fp-56-quiet', 'active', now() - interval '30 days',
   now() - interval '5 hours', '{}'::jsonb),
  -- silent for six hours, and the last thing it said was 4%
  ('d6000000-0000-0000-0000-000000000002', 'c6000000-0000-0000-0000-000000000001',
   null, 'Dead battery phone', 'k', 'fp-56-battery', 'active', now() - interval '30 days',
   now() - interval '6 hours', jsonb_build_object('battery_pct', '4')),
  -- spoke ten minutes ago
  ('d6000000-0000-0000-0000-000000000003', 'c6000000-0000-0000-0000-000000000001',
   'a6000000-0000-0000-0000-000000000003', 'Live phone', 'k', 'fp-56-live', 'active',
   now() - interval '30 days', now() - interval '10 minutes', '{}'::jsonb),
  -- another household's silent phone: proves the RLS boundary
  ('d6000000-0000-0000-0000-000000000009', 'c6000000-0000-0000-0000-000000000002',
   null, 'Their phone', 'k', 'fp-56-other', 'active', now() - interval '30 days',
   now() - interval '5 hours', '{}'::jsonb);

-- ---------------------------------------------------------------------------
-- the detector
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.job_check_device_heartbeats_v1() ->> 'silent')::int,
  2,
  'the two silent phones are seen and the live one is not');

select extensions.is(
  (public.job_check_device_heartbeats_v1() ->> 'suppressed_low_battery')::int,
  1,
  'the phone that said 4% is counted as suppressed rather than as silent');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000001'
      and kind = 'DEVICE_SILENT' and state = 'open'),
  1,
  'one open alert exists for the silent phone');

select extensions.is(
  (select severity from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000001' and state = 'open'),
  'warning',
  'silence is a warning, not a critical: the server cannot tell off from offline');

select extensions.ok(
  (select (evidence ->> 'silent_seconds')::int >= 14400
          and evidence ->> 'last_seen_at' is not null
          and evidence ->> 'threshold_seconds' = '14400'
     from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000001' and state = 'open'),
  'the evidence is the silence itself — how long, and since when — and never content');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000002'),
  0,
  'the phone that died at 4% opens no alert');

-- A week of silence must not be a week of alerts.
select public.job_check_device_heartbeats_v1();

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000001'),
  1,
  'running the detector again refreshes the same alert instead of stacking a second');

-- The threshold is a setting, clamped to the floor the push copy already enforces.
set local app.device_silent_after_seconds = '60';

select extensions.is(
  public.job_check_device_heartbeats_v1() ->> 'threshold_seconds',
  '3600',
  'a threshold below an hour is clamped to an hour');

reset app.device_silent_after_seconds;

-- ---------------------------------------------------------------------------
-- the parent's half
-- ---------------------------------------------------------------------------
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

create temporary table acks_before on commit drop as
  select count(*)::int as n from public.audit_log where action = 'ALERT_ACKNOWLEDGED';

set local role authenticated;
set local request.jwt.claims = '{"sub":"a6000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_ack_alert_v1((select id from public.alerts
                            where device_id = 'd6000000-0000-0000-0000-000000000001'
                              and state <> 'resolved')) ->> 'state',
  'acknowledged',
  'the owner can acknowledge the alert');

select extensions.is(
  public.rpc_ack_alert_v1((select id from public.alerts
                            where device_id = 'd6000000-0000-0000-0000-000000000001')) ->> 'state',
  'acknowledged',
  'acknowledging twice is idempotent, as a stale tab or double submit needs it to be');

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'c6000000-0000-0000-0000-000000000001'
      and acknowledged_by = 'a6000000-0000-0000-0000-000000000001'),
  1,
  'and the acknowledgement is attributed to the parent who made it');

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'c6000000-0000-0000-0000-000000000001'),
  1,
  'a member of one household sees only that household''s alerts');

select extensions.throws_ok(
  format('select public.rpc_ack_alert_v1(%L::uuid)',
    (select id from public.alerts
      where family_id = 'c6000000-0000-0000-0000-000000000002')),
  'PT404', 'NOT_FOUND',
  'an alert from another household is not found, not forbidden: it must not confirm it exists');

select extensions.throws_ok(
  $$insert into public.alerts (family_id, kind, severity, dedupe_key)
    values ('c6000000-0000-0000-0000-000000000001', 'DEVICE_SILENT', 'warning', 'forged')$$,
  '42501', null,
  'a client cannot invent an alert');

-- ---------------------------------------------------------------------------
-- the audit trail names the act, never the child
-- ---------------------------------------------------------------------------
reset role;

select extensions.is(
  (select count(*)::int from public.audit_log where action = 'ALERT_ACKNOWLEDGED')
    - (select n from acks_before),
  1,
  'one acknowledgement writes exactly one audit row');

select extensions.ok(
  (select detail ? 'kind' and detail ? 'device_id'
     from public.audit_log where action = 'ALERT_ACKNOWLEDGED' limit 1),
  'the audit detail is the alert kind and the device, not the sentence or its evidence');

-- ---------------------------------------------------------------------------
-- the phone that comes back closes its own alert
-- ---------------------------------------------------------------------------
update public.devices
   set last_seen_at = now(), info = jsonb_build_object('battery_pct', '72')
 where id = 'd6000000-0000-0000-0000-000000000001';

select public.job_check_device_heartbeats_v1();

select extensions.is(
  (select state || '/' || (public.alerts.resolved_at is not null)::text
     from public.alerts
    where device_id = 'd6000000-0000-0000-0000-000000000001'),
  'resolved/true',
  'when the phone speaks again the alert resolves itself and records when');

-- ---------------------------------------------------------------------------
-- the battery reading is the one signal suppression trusts, so it is validated
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a6000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_update_device_info_v1('{"battery_pct":"150"}')$$,
  'PT400', 'VALIDATION_FAILED',
  'an impossible battery percentage is refused rather than stored');

select extensions.is(
  public.rpc_update_device_info_v1('{"battery_pct":"42"}') ->> 'fields',
  '1',
  'a real battery percentage is accepted');

select extensions.is(
  (select info ->> 'battery_pct' from public.devices
    where id = 'd6000000-0000-0000-0000-000000000003'),
  '42',
  'and lands on the device row the silence check reads');

select * from extensions.finish();

rollback;
