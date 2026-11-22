-- blocked_apps_are_retained — a block stops capture, and keeps what was recorded
--
-- The retention job used to purge every expired event, including those belonging to
-- an app a parent had blocked. That contradicted the reason for blocking: the block
-- is about what happens next, and the history is what a parent may still need.
--
-- What a block does, in full:
--   * the device skips the app before reading anything (CapturePolicy);
--   * the server refuses new events for it (rpc_ingest_events_v1);
--   * existing events are retained past their expiry until the block is lifted.
--
-- Retention is the one place where "keep less" is the safer default, so this is an
-- explicit exception, visible in the job's own output as
-- retained_for_blocked_apps.

CREATE OR REPLACE FUNCTION public.job_retention_v1()
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_events int := 0;
  v_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
begin
  -- Events carry their own expiry, set at ingest from the family's retention
  -- setting. Events belonging to a blocked app are exempt: the block stops future
  -- capture, and what was already recorded is retained rather than expiring out
  -- from under a parent who may need it.
  delete from public.device_events e
   where e.retention_expires_at <= now()
     and not exists (
       select 1
       from public.app_capture_blocks b
       where b.device_id = e.device_id
         and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));
  get diagnostics v_events = row_count;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1
      from public.app_capture_blocks b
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

  return jsonb_build_object(
    'device_events', v_events,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites);
end;
$function$

