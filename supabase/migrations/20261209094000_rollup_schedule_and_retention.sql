-- retention and the rollup job — the wiring that keeps the two new record families honest.
--
-- Three things happen here, and each is an edit to a function that already exists rather
-- than a new one, because a second definition of "retention" or "a scheduled job" would
-- be a second truth:
--
--   1. `job_retention_v1` also sweeps the two new Class C / 90-day families
--      (`context_snapshots` at 7 days, `comms_metadata` at 90) and resolved alerts past
--      the 180-day window §19.4 publishes.
--   2. `job_run_v1` accepts the new `rollups` job, so its runs and failures are recorded
--      like every other job's — a rollup that stops running must raise JOB_STALE rather
--      than quietly leaving yesterday's summaries missing.
--   3. `rollups` is seeded with an hourly cadence and scheduled, and it does the rollup,
--      the explainable alerts and the Priority-2 context shed in that order: the alerts
--      read the summaries the same run has just written.
--
-- The retention body is the live definition from 20261207121000 with the new statements
-- appended; nothing that was there has been retyped from memory.

create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
  v_context int := 0;
  v_comms int := 0;
  v_alerts int := 0;
  v_decisions int := 0;
begin
  -- Expiry is an offload, not a delete: the row moves to archived_device_events and
  -- stays readable through the same search and diary. Events belonging to a blocked
  -- app are not even offloaded — they stay exactly where they are.
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;

  -- The second window: age, then count. A phone inside its retention period that
  -- captured more than the modelled buffer is trimmed to the newest 2,000 rows, so the
  -- measured ceiling holds whether a household is quiet or busy.
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  -- Terminal commands are kept a week so the portal can show what happened;
  -- anything still queued or delivered is left alone for the expiry sweep.
  delete from public.commands
   where state in ('applied', 'rejected', 'cancelled', 'expired')
     and coalesce(applied_at, expires_at) < now() - interval '7 days';
  get diagnostics v_commands = row_count;

  -- Pairing codes are single-use and short-lived; a day past expiry is enough.
  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  -- Invite tokens likewise, but longer: a parent may generate one in advance.
  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  -- Context snapshots are Class C: seven days from capture, then gone. The TTL is on the
  -- row (`expires_at`) so the read path can refuse an expired snapshot even before this
  -- sweep reaches it.
  delete from public.context_snapshots
   where expires_at <= now();
  get diagnostics v_context = row_count;

  -- Comms metadata follows usage_buckets at 90 days.
  delete from public.comms_metadata
   where expires_at <= now();
  get diagnostics v_comms = row_count;

  -- A resolved alert is history, not a state. §19.4 keeps alerts for 180 days; the
  -- acknowledged ones inside that window stay readable so a parent can see what was
  -- raised and when they answered it.
  delete from public.alerts
   where state = 'resolved'
     and coalesce(resolved_at, created_at) < now() - interval '180 days';
  get diagnostics v_alerts = row_count;

  -- Enforcement decisions are evidence for a parent's "why is this blocked" question,
  -- kept for the same 180 days as alerts. Not forever: the phone can re-report a decision
  -- only while it remembers it, and a summary is the durable record.
  delete from public.enforcement_decisions
   where decided_at < now() - interval '180 days';
  get diagnostics v_decisions = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites,
    'context_snapshots', v_context,
    'comms_metadata', v_comms,
    'alerts', v_alerts,
    'enforcement_decisions', v_decisions);
end;
$$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

-- ---------------------------------------------------------------------------
-- The scheduled-jobs entry point, now including the rollup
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
  if p_job is null
     or p_job not in ('retention', 'heartbeats', 'storage', 'liveness', 'flush_push', 'rollups') then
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
    elsif p_job = 'flush_push' then
      v_result := public.job_flush_push_v1();
    elsif p_job = 'rollups' then
      -- Order matters: the alerts read the summaries this run has just written, so a
      -- spike is judged against rows that exist and can be drilled into.
      v_result := jsonb_build_object(
        'rollup', public.job_rollup_daily_summaries_v1(),
        'alerts', public.job_explainable_alerts_v1(),
        'shed', public.job_shed_context_snapshots_v1());
    else
      v_result := public.job_check_job_liveness_v1();
    end if;

    perform public.job_run_record(p_job, true, v_result, null);
    return v_result;
  exception
    when others then
      perform public.job_run_record(p_job, false, '{}'::jsonb, sqlerrm);
      raise warning 'phone-diary job % failed: %', p_job, sqlerrm;
      return jsonb_build_object('job', p_job, 'failed', true, 'error', sqlerrm);
  end;
end;
$$;

revoke all on function public.job_run_v1(text) from public, anon, authenticated;
grant execute on function public.job_run_v1(text) to service_role;

insert into public.job_runs (job, cadence) values ('rollups', interval '1 hour')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; rollup schedule not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_rollups';

  -- On the hour, off every other job's slots: retention runs at :07 and :37, liveness at
  -- :05, :20, :35 and :50, heartbeats every ten minutes at :00. A rollup that lands on a
  -- heartbeat's slot competes with the write it is summarising.
  perform cron.schedule(
    'pd_rollups',
    '12 * * * *',
    'select public.job_run_v1(''rollups'')');

  raise notice 'scheduled pd_rollups';
end;
$$;
