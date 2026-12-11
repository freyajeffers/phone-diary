-- 54 — job runs and operator alerts: a scheduled job that stops is not silent
-- pgTAP: run with `supabase test db`
--
-- What is under test is the bookkeeping, not pg_cron: the local stack's scheduler is
-- real, but a test that waited for a tick would be a test that fails on a slow machine.
-- Each job function is called directly and the rows it leaves are asserted.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(20);

-- ---------------------------------------------------------------------------
-- the seed: a job cannot be scheduled without a stated cadence
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.job_runs
    where job in ('retention', 'heartbeats', 'storage')),
  3,
  'the three scheduled jobs this work owns are registered with a cadence');

select extensions.is(
  (select cadence from public.job_runs where job = 'retention'),
  interval '30 minutes',
  'retention keeps the cadence its schedule actually uses');

-- ---------------------------------------------------------------------------
-- recording a run
-- ---------------------------------------------------------------------------
select extensions.ok(
  (public.job_run_v1('retention') ? 'device_events_offloaded'),
  'job_run_v1 returns the job''s own result');

select extensions.ok(
  (select last_success_at is not null and runs >= 1 and last_error is null
     from public.job_runs where job = 'retention'),
  'a successful run records its success time and count');

select extensions.throws_ok(
  $$select public.job_run_v1('not-a-job')$$,
  'PT400', 'VALIDATION_FAILED',
  'an unknown job name is refused rather than silently doing nothing');

-- A failure is recorded, not just raised: this is the half that a plain
-- `select job_retention_v1()` could never do, because the exception rolled the record back
-- with the work.
select public.job_run_record('storage', false, '{}'::jsonb, 'simulated outage');

-- The last success is not asserted to be null: this database may already have a successful
-- storage run from cron before the test started, and a failure must not erase it. What a
-- failure changes is the failure columns.
select extensions.ok(
  (select last_error = 'simulated outage' and last_failure_at is not null and failures >= 1
     from public.job_runs where job = 'storage'),
  'a failed run records its failure and the reason');

-- ---------------------------------------------------------------------------
-- liveness
-- ---------------------------------------------------------------------------
-- Pretend retention last succeeded five hours ago: past three of its 30-minute cadences.
update public.job_runs
   set since = now() - interval '5 hours',
       last_success_at = now() - interval '5 hours'
 where job = 'retention';

select extensions.ok(
  (public.job_check_job_liveness_v1() ->> 'jobs_late')::int >= 1,
  'a job past three cadences is reported late');

select extensions.is(
  (select count(*)::int from public.ops_alerts
    where dedupe_key = 'JOB_STALE:retention' and state = 'open'),
  1,
  'and one operator alert exists for it');

select extensions.is(
  (select evidence ->> 'job' from public.ops_alerts
    where dedupe_key = 'JOB_STALE:retention' and state = 'open'),
  'retention',
  'the alert names the job, which is what an operator needs first');

-- Run the check again: a job that has been stale for six hours is still one problem.
select public.job_check_job_liveness_v1();

select extensions.is(
  (select count(*)::int from public.ops_alerts
    where dedupe_key = 'JOB_STALE:retention'),
  1,
  'running the check twice does not open a second alert');

-- The job recovers; the alert closes itself rather than waiting to be dismissed.
update public.job_runs set last_success_at = now(), last_error = null where job = 'retention';
select public.job_check_job_liveness_v1();

select extensions.is(
  (select count(*)::int from public.ops_alerts
    where dedupe_key = 'JOB_STALE:retention' and state = 'open'),
  0,
  'a recovered job resolves its own alert');

-- ---------------------------------------------------------------------------
-- severity escalates in place
-- ---------------------------------------------------------------------------
select public.raise_ops_alert('STORAGE_PRESSURE', 'warning', 'STORAGE_PRESSURE',
  jsonb_build_object('percent', 80));
select public.raise_ops_alert('STORAGE_PRESSURE', 'critical', 'STORAGE_PRESSURE',
  jsonb_build_object('percent', 96));

select extensions.is(
  (select count(*)::int || '/' || max(severity) from public.ops_alerts
    where dedupe_key = 'STORAGE_PRESSURE' and state = 'open'),
  '1/critical',
  'one open row, with the severity of the worst reading so far');

select extensions.is(
  (select evidence ->> 'percent' from public.ops_alerts
    where dedupe_key = 'STORAGE_PRESSURE' and state = 'open'),
  '96',
  'and the evidence is the latest reading, not the first');

select extensions.is(
  public.resolve_ops_alert('STORAGE_PRESSURE'),
  1,
  'resolving an open alert reports the row it closed');

-- ---------------------------------------------------------------------------
-- the push flush is *not* recorded here any more
-- ---------------------------------------------------------------------------
-- It was the one job that existed before this card, and its silence was the hardest to
-- read: a queue that stops draining looks like a household with nothing to say. KB-S0-1A3
-- moved the tick to the host (`deploy/systemd/pd-flush.timer`), so the thing to pin is the
-- absence: no schedule, no monitored row, and a wrapper that says where the work went.
-- pg_cron is optional in the clean-room runner; hosted Supabase exercises these
-- schedule assertions, while a bare PostgreSQL run records explicit skips.
select case when to_regclass('cron.job') is null then 'false' else 'true' end as pd_has_cron \gset
\if :pd_has_cron
select extensions.is(
  (select count(*)::int from cron.job where jobname = 'pd_flush_push'),
  0,
  'no pg_cron entry schedules the push flush from inside the database');

select extensions.is(
  (select count(*)::int from public.job_runs where job = 'flush_push'),
  0,
  'and no job row monitors it, so a host timer cannot be paged as a stale database job');

select extensions.is(
  public.job_run_v1('flush_push') ->> 'skipped',
  'moved_to_host',
  'the old wrapper still answers, and says the flush is not its job any more');
\else
select extensions.skip('pg_cron is not installed on this server', 2);
\endif

-- ---------------------------------------------------------------------------
-- the rows are the operator's, not a client's
-- ---------------------------------------------------------------------------
select case when to_regclass('cron.job') is null then 'false' else 'true' end as pd_has_cron \gset
\if :pd_has_cron
select extensions.is(
  (select count(*)::int from cron.job where jobname in ('pd_retention', 'pd_job_liveness', 'pd_heartbeats', 'pd_storage')),
  4,
  'all four scheduled jobs are registered with pg_cron');
\else
select extensions.skip('pg_cron is not installed on this server', 1);
\endif

grant usage on schema extensions to authenticated;
grant execute on all functions in schema extensions to authenticated;

set local role authenticated;

select extensions.throws_ok(
  $$select count(*) from public.ops_alerts$$,
  '42501', null,
  'a signed-in user cannot read operator alerts');

select extensions.throws_ok(
  $$select count(*) from public.job_runs$$,
  '42501', null,
  'a signed-in user cannot read job runs');

select * from extensions.finish();

rollback;
