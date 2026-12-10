-- 57 — the storage circuit breaker: alert, shed what is derived, never touch the archive
-- pgTAP: run with `supabase test db`
--
-- The breaker is given its byte count as an argument for exactly this reason: each band
-- has to be provable at its boundary without filling half a gigabyte. The scheduled run
-- passes null and measures `pg_database_size`, so the tested path and the running path are
-- the same code, one argument apart.
--
-- KB-S0-1B1 (R12-PG-03) changed what the breaker is allowed to do. It used to delete whole
-- rows out of `archived_device_events` at 85% and 95% — erasing, to save space, exactly the
-- archive that makes "kept for 7 days" true. The assertions below therefore pin the opposite
-- of the old ones: the archive is immutable at every band, and the only thing shed is a
-- vector on a live row whose window has already closed.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(21);

-- ---------------------------------------------------------------------------
-- fixtures: a household, an archived history with three ages, expired live events
-- ---------------------------------------------------------------------------
insert into auth.users (id) values ('a7000000-0000-0000-0000-000000000001');
insert into public.users (id, display_name)
values ('a7000000-0000-0000-0000-000000000001', 'Operator family');

insert into public.families (id, name, created_by, timezone)
values ('c7000000-0000-0000-0000-000000000001', 'Storage House',
        'a7000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status)
values ('c7000000-0000-0000-0000-000000000001', 'a7000000-0000-0000-0000-000000000001',
        'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, timezone)
values ('d7000000-0000-0000-0000-000000000001', 'c7000000-0000-0000-0000-000000000001',
        null, 'Storage phone', 'k', 'fp-57', 'active', now() - interval '300 days', 'UTC');

-- Three archived rows, one per horizon, each carrying its vector. These are the evidence rows
-- the old breaker deleted; nothing in this file may remove or rewrite one.
insert into public.archived_device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at, timezone,
  payload, prev_hash, entry_hash, retention_expires_at, archived_at, embedding)
select gen_random_uuid(),
       'c7000000-0000-0000-0000-000000000001',
       'd7000000-0000-0000-0000-000000000001',
       gen_random_uuid(),
       'APP_FOREGROUND_STARTED',
       now() - make_interval(days => age_days),
       now() - make_interval(days => age_days),
       'UTC',
       '{}'::jsonb,
       repeat('0', 64),
       encode(extensions.digest(age_days::text, 'sha256'), 'hex'),
       now() - make_interval(days => age_days) + interval '72 hours',
       now() - make_interval(days => age_days),
       (select array_agg(0.01::real)::vector from generate_series(1, 768))
from (values (120), (40), (10)) as ages(age_days);

-- Live events already past their window, each with a vector. The 100- and 40-day ones are
-- what the two shed horizons reach; the 1-day one is offloaded by the critical band.
insert into public.device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at)
select gen_random_uuid(),
       'c7000000-0000-0000-0000-000000000001',
       'd7000000-0000-0000-0000-000000000001',
       gen_random_uuid(), 'APP_FOREGROUND_STARTED',
       now() - make_interval(days => age_days),
       now() - make_interval(days => age_days),
       now() - make_interval(days => age_days)
from (values (100), (40), (1)) as ages(age_days)
returning id;

insert into public.event_embeddings (event_row_id, embedding)
select e.id, (select array_agg(0.02::real)::vector from generate_series(1, 768))
from public.device_events e
where e.device_id = 'd7000000-0000-0000-0000-000000000001';

-- An audit row: the other thing the breaker is forbidden to touch.
select public.append_audit('c7000000-0000-0000-0000-000000000001', 'system', null,
                           'STORAGE_PROBE', null, null, '{}'::jsonb);
create temporary table audit_before on commit drop as
  select count(*)::int as n from public.audit_log;

create temporary table archive_before on commit drop as
  select count(*)::int as n,
         count(*) filter (where embedding is not null)::int as with_vector
  from public.archived_device_events;

-- ---------------------------------------------------------------------------
-- Each band is one invocation, captured: re-running the breaker to read a second field
-- would shed twice, and a test that measures its own side effects is a test that lies.
-- ---------------------------------------------------------------------------
create temporary table r_ok on commit drop as
  select public.job_storage_circuit_breaker_v1(1024) as r;

select extensions.is(
  (select r ->> 'band' from r_ok),
  'ok',
  'a nearly empty database is in the ok band');

select extensions.is(
  (select count(*)::int from public.ops_alerts where kind = 'STORAGE_PRESSURE'),
  0,
  'and opens no alert');

-- ---------------------------------------------------------------------------
-- 75%: the first alarm, and nothing else
-- ---------------------------------------------------------------------------
create temporary table r_warn on commit drop as
  select public.job_storage_circuit_breaker_v1(400 * 1024 * 1024) as r;

select extensions.is(
  (select r ->> 'percent' from r_warn),
  '80.00',
  'eighty percent of a 500 MiB budget is reported as 80.00');

select extensions.is(
  (select severity || '/' || state from public.ops_alerts
    where dedupe_key = 'STORAGE_PRESSURE'),
  'warning/open',
  'the first band raises one warning');

select extensions.is(
  (select (r ->> 'shed_embeddings')::int from r_warn),
  0,
  'and it sheds nothing: 400 MiB is a busy household, not a fault');

-- ---------------------------------------------------------------------------
-- 85%: the vectors on rows whose window has closed go; the archive does not
-- ---------------------------------------------------------------------------
create temporary table r_high on commit drop as
  select public.job_storage_circuit_breaker_v1(450 * 1024 * 1024) as r;

select extensions.is(
  (select (r ->> 'shed_embeddings')::int from r_high),
  1,
  'the high band sheds one vector: the expired live event past the 90-day horizon');

select extensions.is(
  (select count(*)::int from public.device_events e
    join public.event_embeddings m on m.event_row_id = e.id
    where e.retention_expires_at < now() - interval '90 days'),
  0,
  'nothing that far past its window keeps a vector');

select extensions.is(
  (select (r ->> 'archive_mutated')::boolean from r_high),
  false,
  'and the run says it did not touch the archive');

select extensions.is(
  (select format('%s/%s',
                 (select count(*)::int from public.archived_device_events),
                 (select count(*)::int from public.archived_device_events
                   where embedding is not null))),
  (select format('%s/%s', n, with_vector) from archive_before),
  'every archived row and every archived vector is still there after the high band');

-- ---------------------------------------------------------------------------
-- 95%: critical, shed to 30 days, offload now — still no archive mutation
-- ---------------------------------------------------------------------------
create temporary table r_critical on commit drop as
  select public.job_storage_circuit_breaker_v1(480 * 1024 * 1024) as r;

select extensions.is(
  (select r ->> 'band' from r_critical),
  'critical',
  'the 95% band is critical');

select extensions.is(
  (select (r ->> 'shed_embeddings')::int from r_critical),
  1,
  'and it sheds the vector past the critical horizon');

select extensions.is(
  (select count(*)::int from public.device_events e
    join public.event_embeddings m on m.event_row_id = e.id
    where e.retention_expires_at < now() - interval '30 days'),
  0,
  'nothing older than the critical horizon keeps one');

select extensions.ok(
  (select bool_and(embedding is not null) from public.archived_device_events
    where archived_at < now() - interval '5 days'),
  'the archived rows that were there before the run still carry their vectors');

select extensions.is(
  (select count(*)::int from public.archived_device_events
    where archived_at < now() - interval '5 days'),
  (select n from archive_before),
  'and none of them was deleted, at any band');

select extensions.is(
  (select (r ->> 'offloaded_live')::int from r_critical),
  3,
  'expired live events are offloaded immediately instead of at the next retention tick');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'd7000000-0000-0000-0000-000000000001'),
  0,
  'and the live buffer no longer holds them');

select extensions.is(
  (select count(*)::int from public.audit_log),
  (select n from audit_before),
  'the audit log is untouched at the critical band');

select extensions.is(
  (select count(*)::int from public.devices
    where id = 'd7000000-0000-0000-0000-000000000001'),
  1,
  'the phone row itself is never a candidate');

-- ---------------------------------------------------------------------------
-- recovery and configuration
-- ---------------------------------------------------------------------------
-- Two statements, not one: a single expression lets the planner read the alert state
-- before the call that resolves it, which made this assertion fail while the function
-- was behaving correctly.
select public.job_storage_circuit_breaker_v1(1024);

select extensions.is(
  (select state from public.ops_alerts where dedupe_key = 'STORAGE_PRESSURE'),
  'resolved',
  'dropping back under the first band resolves the alert on the same run');

set local app.storage_budget_bytes = '1073741824';

select extensions.is(
  (public.job_storage_circuit_breaker_v1(400 * 1024 * 1024) ->> 'band'),
  'ok',
  'the budget is a setting: the same size is comfortable against a larger one');

reset app.storage_budget_bytes;

-- ---------------------------------------------------------------------------
-- scheduling
-- ---------------------------------------------------------------------------
select case when to_regclass('cron.job') is null then 'false' else 'true' end as pd_has_cron \gset
\if :pd_has_cron
select extensions.is(
  (select count(*)::int from cron.job where jobname = 'pd_storage'),
  1,
  'the breaker is on the schedule');
\else
select extensions.skip('pg_cron is not installed on this server', 1);
\endif

select * from extensions.finish();

rollback;
