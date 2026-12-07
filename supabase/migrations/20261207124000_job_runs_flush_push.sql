-- the fifth scheduled job, so "every job records its runs" is true
--
-- 20261207120000 registered retention, heartbeats, storage and liveness through
-- job_run_v1() and left `pd_flush_push` (the one job that existed before this card) calling
-- its function directly. That made the documentation's sentence — every scheduled job
-- records each run and its failure — false for the job whose silent death is hardest to
-- notice: a push queue that stops draining looks exactly like a household with nothing to
-- say, and the symptom is a parent who learns about a blocked app a day late.
--
-- Wrapping it changes nothing about what the job does. It adds one row update per minute,
-- and it puts push delivery inside the same three-cadences-late rule as the sweeps: with a
-- one-minute cadence, three consecutive failures raise JOB_STALE:flush_push, and the first
-- successful tick resolves it.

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
     or p_job not in ('retention', 'heartbeats', 'storage', 'liveness', 'flush_push') then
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

-- A one-minute cadence is the truth about this job; stating a longer one would let three
-- missed minutes pass as "on time".
insert into public.job_runs (job, cadence) values ('flush_push', interval '1 minute')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; push flush schedule not repointed';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_flush_push';

  perform cron.schedule(
    'pd_flush_push',
    '* * * * *',
    'select public.job_run_v1(''flush_push'')');

  raise notice 'scheduled pd_flush_push through job_run_v1';
end;
$$;
