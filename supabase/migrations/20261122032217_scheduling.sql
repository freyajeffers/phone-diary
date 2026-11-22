-- scheduling — the jobs that make this a running system rather than a set of
-- callable pieces.
--
-- Two periodic jobs:
--   job_flush_push_v1  every minute   → wakes devices with collectable commands
--   job_retention_v1   twice an hour  → applies the retention windows (§19.4)
--
-- Credentials live in Vault, not in a table and not in a migration: the flush
-- job needs the functions URL and a service-role key, and neither belongs in
-- git or in a public schema. When the secrets are absent the job is a no-op
-- that reports why, so a fresh environment is quiet instead of broken.

-- ---------------------------------------------------------------------------
-- Push flush: one HTTP POST to notify-push
-- ---------------------------------------------------------------------------
create or replace function public.job_flush_push_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_url text;
  v_key text;
  v_request bigint;
  v_due int;
begin
  -- Nothing waiting means nothing to wake; skip the HTTP call entirely.
  select count(*) into v_due
  from public.push_endpoints p
  where p.status = 'active'
    and exists (
      select 1 from public.commands c
      where c.device_id = p.device_id
        and c.state = 'queued'
        and c.expires_at > now()
    );

  if v_due = 0 then
    return jsonb_build_object('skipped', 'nothing_pending');
  end if;

  if to_regclass('vault.decrypted_secrets') is null then
    return jsonb_build_object('skipped', 'vault_unavailable', 'due', v_due);
  end if;

  select decrypted_secret into v_url
  from vault.decrypted_secrets where name = 'pd_functions_url';
  select decrypted_secret into v_key
  from vault.decrypted_secrets where name = 'pd_service_role_key';

  if v_url is null or v_key is null then
    return jsonb_build_object('skipped', 'not_configured', 'due', v_due);
  end if;

  if to_regclass('net.http_request_queue') is null then
    return jsonb_build_object('skipped', 'pg_net_unavailable', 'due', v_due);
  end if;

  -- pg_net is asynchronous: this enqueues and returns immediately. The outcome
  -- lands in net._http_response and is recorded by notify-push itself, which
  -- calls job_push_outcome_v1 after each delivery attempt.
  select net.http_post(
    url := rtrim(v_url, '/') || '/notify-push',
    headers := jsonb_build_object(
      'Content-Type', 'application/json',
      'Authorization', 'Bearer ' || v_key),
    body := '{}'::jsonb,
    timeout_milliseconds := 10000
  ) into v_request;

  return jsonb_build_object('request_id', v_request, 'due', v_due);
end;
$$;

revoke all on function public.job_flush_push_v1() from public, anon, authenticated;
grant execute on function public.job_flush_push_v1() to service_role;

-- ---------------------------------------------------------------------------
-- Retention (§19.4): the device is the system of record; the server keeps a
-- diagnostic window.
-- ---------------------------------------------------------------------------
create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_events int := 0;
  v_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
begin
  -- Events carry their own expiry, set at ingest to now() + 72 h.
  delete from public.device_events where retention_expires_at <= now();
  get diagnostics v_events = row_count;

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

  return jsonb_build_object(
    'device_events', v_events,
    'commands', v_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites);
end;
$$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

-- ---------------------------------------------------------------------------
-- Schedules. Guarded so the migration still applies where pg_cron is absent
-- (it is present on both the local stack and Supabase), and idempotent so a
-- re-run replaces rather than duplicates.
-- ---------------------------------------------------------------------------
do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; schedules not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job
   where jobname in ('pd_flush_push', 'pd_retention');

  perform cron.schedule(
    'pd_flush_push',
    '* * * * *',
    'select public.job_flush_push_v1()');

  -- Twice an hour, off the minute mark: retention is not latency-sensitive and
  -- should not contend with the push flush.
  perform cron.schedule(
    'pd_retention',
    '7,37 * * * *',
    'select public.job_retention_v1()');

  raise notice 'scheduled pd_flush_push and pd_retention';
end;
$$;
