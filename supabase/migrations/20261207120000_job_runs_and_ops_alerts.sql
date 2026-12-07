-- job runs and operator alerts — a scheduled job that stops running is otherwise silent.
--
-- §13.14 says "missed runs are detected by comparing last_success_at against the expected
-- cadence and alerting" and §13.17 lists "Retention sweep completion | missed run". Neither
-- existed: `cron.job_run_details` records what pg_cron executed, but nothing compared that
-- to what should have executed, and a sweep that silently stopped leaving rows behind
-- looked exactly like a quiet household.
--
-- Two pieces:
--
--   job_runs     one row per scheduled job: its cadence, the last time it actually
--                succeeded (or failed, and why), and the result it returned. Written by
--                job_run_v1() around the job body, so a failure is recorded rather than
--                only rolled back.
--   ops_alerts   operator-facing alerts — no family, no device, no content. Storage
--                pressure and stack jobs are properties of this database, not of a
--                household, and an alert that has to name a family to exist would be the
--                wrong shape for them. Family-facing alerts live in public.alerts
--                (20261207122000) with RLS, because a parent must be able to read those.
--
-- Deduplication is a partial unique index on the open state, not a cooldown column: a job
-- that has been stale for six hours is one problem, and six rows saying so is noise an
-- operator learns to ignore. Evidence is refreshed in place; the first raise time survives.
--
-- Nothing here is exposed to clients: no grants to anon/authenticated, no policies.
-- RLS is enabled anyway so a future grant cannot open the table by accident.

-- ---------------------------------------------------------------------------
-- Records
-- ---------------------------------------------------------------------------
create table if not exists public.job_runs (
  job text primary key,
  -- What the liveness check compares against. Seeded by the migration that creates the
  -- job, so a job cannot be scheduled without a stated cadence.
  cadence interval not null default interval '30 minutes',
  -- When monitoring of this job began. A job that has never run is late only relative to
  -- this, so a fresh database does not open an alert before its first tick.
  since timestamptz not null default now(),
  last_started_at timestamptz,
  last_success_at timestamptz,
  last_failure_at timestamptz,
  last_error text,
  last_result jsonb not null default '{}'::jsonb,
  runs bigint not null default 0 check (runs >= 0),
  failures bigint not null default 0 check (failures >= 0)
);

comment on table public.job_runs is
  'One row per scheduled job: cadence, last success/failure, last result. Read by job_check_job_liveness_v1().';

create table if not exists public.ops_alerts (
  id uuid primary key default gen_random_uuid(),
  kind text not null,
  severity text not null check (severity in ('info', 'warning', 'critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open', 'resolved')),
  evidence jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  resolved_at timestamptz
);

comment on table public.ops_alerts is
  'Operator-facing alerts (storage pressure, stale jobs). No family, no device, no content.';

create unique index if not exists ops_alerts_open_key
  on public.ops_alerts (dedupe_key) where state <> 'resolved';
create index if not exists ops_alerts_kind_idx on public.ops_alerts (kind, created_at desc);

alter table public.job_runs enable row level security;
alter table public.ops_alerts enable row level security;
revoke all on public.job_runs from anon, authenticated;
revoke all on public.ops_alerts from anon, authenticated;

-- ---------------------------------------------------------------------------
-- Raise / resolve / record
-- ---------------------------------------------------------------------------
create or replace function public.raise_ops_alert(
  p_kind text,
  p_severity text,
  p_dedupe_key text,
  p_evidence jsonb default '{}'::jsonb
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_id uuid;
begin
  if p_kind is null or btrim(p_kind) = '' or p_dedupe_key is null or btrim(p_dedupe_key) = '' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'alert kind and dedupe key are required';
  end if;
  if p_severity not in ('info', 'warning', 'critical') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'severity must be info, warning or critical';
  end if;

  -- The kind is part of the match: a storage problem and a stalled job must never share
  -- a row, and if a caller reused a key across kinds the insert below fails loudly on
  -- the partial unique index instead of relabelling someone else's alert.
  update public.ops_alerts
     set severity = p_severity,
         evidence = coalesce(p_evidence, '{}'::jsonb),
         last_seen_at = now()
   where dedupe_key = p_dedupe_key
     and kind = p_kind
     and state <> 'resolved'
  returning id into v_id;

  if v_id is null then
    insert into public.ops_alerts (kind, severity, dedupe_key, evidence)
    values (p_kind, p_severity, p_dedupe_key, coalesce(p_evidence, '{}'::jsonb))
    returning id into v_id;
  end if;

  return v_id;
end;
$$;

revoke all on function public.raise_ops_alert(text, text, text, jsonb)
  from public, anon, authenticated;
grant execute on function public.raise_ops_alert(text, text, text, jsonb) to service_role;

create or replace function public.resolve_ops_alert(p_dedupe_key text)
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_count int := 0;
begin
  update public.ops_alerts
     set state = 'resolved', resolved_at = now(), last_seen_at = now()
   where dedupe_key = p_dedupe_key
     and state <> 'resolved';
  get diagnostics v_count = row_count;
  return v_count;
end;
$$;

revoke all on function public.resolve_ops_alert(text) from public, anon, authenticated;
grant execute on function public.resolve_ops_alert(text) to service_role;

create or replace function public.job_run_record(
  p_job text,
  p_ok boolean,
  p_result jsonb default '{}'::jsonb,
  p_error text default null
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  insert into public.job_runs (
    job, last_started_at, last_success_at, last_failure_at, last_error,
    last_result, runs, failures)
  values (
    p_job, now(),
    case when p_ok then now() end,
    case when p_ok then null else now() end,
    case when p_ok then null else left(p_error, 500) end,
    case when p_ok then coalesce(p_result, '{}'::jsonb) else '{}'::jsonb end,
    1,
    case when p_ok then 0 else 1 end)
  on conflict (job) do update
    set last_started_at = now(),
        last_success_at = case when p_ok then now() else public.job_runs.last_success_at end,
        last_failure_at = case when p_ok then public.job_runs.last_failure_at else now() end,
        last_error = case when p_ok then null else left(p_error, 500) end,
        last_result = case when p_ok then coalesce(p_result, '{}'::jsonb) else public.job_runs.last_result end,
        runs = public.job_runs.runs + 1,
        failures = public.job_runs.failures + case when p_ok then 0 else 1 end;
end;
$$;

revoke all on function public.job_run_record(text, boolean, jsonb, text)
  from public, anon, authenticated;
grant execute on function public.job_run_record(text, boolean, jsonb, text) to service_role;

-- ---------------------------------------------------------------------------
-- The cron entry point
--
-- Every scheduled job this card adds is registered as `select public.job_run_v1('<name>')`
-- rather than the job function itself, so the run is recorded either way. Retention is
-- re-pointed at it too: it is the job whose silent failure would fill the free tier.
-- ---------------------------------------------------------------------------
create or replace function public.job_run_v1(p_job text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_result jsonb;
begin
  -- Validated before the guard below: a mistyped job name is a deployment error, and
  -- recording it as a failed run would hide it among the runs that genuinely failed.
  if p_job is null
     or p_job not in ('retention', 'heartbeats', 'storage', 'liveness') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = format('%s is not a scheduled job', coalesce(p_job, 'null'));
  end if;

  begin
    if p_job = 'retention' then
      v_result := public.job_retention_v1();
    elsif p_job = 'heartbeats' then
      v_result := public.job_check_device_heartbeats_v1();
    elsif p_job = 'storage' then
      v_result := public.job_storage_circuit_breaker_v1();
    else
      v_result := public.job_check_job_liveness_v1();
    end if;

    perform public.job_run_record(p_job, true, v_result, null);
    return v_result;
  exception
    when others then
      -- Recorded, then stated as a warning rather than re-raised: the row has to commit
      -- for the failure to be visible in job_runs, and an exception here would roll the
      -- record back with the work. The warning keeps it in the PostgreSQL log for the
      -- operator who is tailing it, and the liveness check raises the durable alert.
      perform public.job_run_record(p_job, false, '{}'::jsonb, sqlerrm);
      raise warning 'phone-diary job % failed: %', p_job, sqlerrm;
      return jsonb_build_object('job', p_job, 'failed', true, 'error', sqlerrm);
  end;
end;
$$;

revoke all on function public.job_run_v1(text) from public, anon, authenticated;
grant execute on function public.job_run_v1(text) to service_role;

-- ---------------------------------------------------------------------------
-- Liveness: compare each job's last success with its own cadence
--
-- Three cadences of silence, not one: a single late tick is normal (a long transaction, a
-- cron slot skipped under load), and alerting on it would train an operator to ignore the
-- alert. The grace factor is the whole rule and it lives here, once.
-- ---------------------------------------------------------------------------
create or replace function public.job_check_job_liveness_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_late int := 0;
  v_fine int := 0;
  v_late_jobs text[] := '{}';
begin
  for r in
    select j.job,
           j.cadence,
           coalesce(j.last_success_at, j.since) as last_ok,
           j.last_success_at,
           j.last_failure_at,
           j.last_error
    from public.job_runs j
    order by j.job
  loop
    if r.last_ok < now() - (r.cadence * 3) then
      v_late := v_late + 1;
      v_late_jobs := v_late_jobs || r.job;
      perform public.raise_ops_alert(
        'JOB_STALE',
        'warning',
        'JOB_STALE:' || r.job,
        jsonb_build_object(
          'job', r.job,
          'cadence_seconds', extract(epoch from r.cadence)::int,
          'last_success_at', r.last_success_at,
          'last_failure_at', r.last_failure_at,
          'last_error', r.last_error,
          'overdue_seconds', extract(epoch from now() - r.last_ok)::int));
    else
      v_fine := v_fine + 1;
      perform public.resolve_ops_alert('JOB_STALE:' || r.job);
    end if;
  end loop;

  return jsonb_build_object('jobs_ok', v_fine, 'jobs_late', v_late, 'late', v_late_jobs);
end;
$$;

revoke all on function public.job_check_job_liveness_v1() from public, anon, authenticated;
grant execute on function public.job_check_job_liveness_v1() to service_role;

-- ---------------------------------------------------------------------------
-- Seeds and schedule
-- ---------------------------------------------------------------------------
insert into public.job_runs (job, cadence) values ('retention', interval '30 minutes')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; liveness schedule not created';
    return;
  end if;

  -- Retention keeps its name and its two slots; only the command changes, so it now
  -- records a run. Replacing by name is what makes this idempotent.
  perform cron.unschedule(jobid) from cron.job where jobname in ('pd_retention', 'pd_job_liveness');

  perform cron.schedule(
    'pd_retention',
    '7,37 * * * *',
    'select public.job_run_v1(''retention'')');

  -- Quarter-hourly, off every other job's slots: liveness should not race the work it
  -- is judging, and a job that takes minutes must not look dead while it runs.
  perform cron.schedule(
    'pd_job_liveness',
    '5,20,35,50 * * * *',
    'select public.job_run_v1(''liveness'')');

  raise notice 'scheduled pd_retention (through job_run_v1) and pd_job_liveness';
end;
$$;
