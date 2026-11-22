-- push_dispatch — the two things notify-push is allowed to do
--
-- The first version of notify-push queried `commands` and updated
-- `push_endpoints` with the service-role key. That failed with
-- "permission denied for table commands", which is the grant floor working as
-- designed: migration 0004 revoked table privileges from the API roles, and
-- service_role was not exempted.
--
-- The fix is not to hand service_role table access. The function needs exactly
-- two operations, so it gets exactly two functions, callable by service_role
-- alone. That also puts the disable-after-five-failures policy in SQL where
-- pgTAP can pin it down.

-- ---------------------------------------------------------------------------
-- What to wake: active endpoints whose device has a collectable command
-- ---------------------------------------------------------------------------
create or replace function public.job_push_due_v1()
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', p.device_id,
           'distributor', p.distributor,
           'endpoint', p.endpoint,
           'auth_secret', p.auth_secret,
           'p256dh', p.p256dh,
           'auth', p.auth) order by p.device_id), '[]'::jsonb)
  from public.push_endpoints p
  where p.status = 'active'
    and exists (
      select 1 from public.commands c
      where c.device_id = p.device_id
        and c.state = 'queued'
        and c.expires_at > now()
    );
$$;

revoke all on function public.job_push_due_v1() from public, anon, authenticated;
grant execute on function public.job_push_due_v1() to service_role;

-- ---------------------------------------------------------------------------
-- What happened: success resets the counter, failures accumulate to a disable
-- ---------------------------------------------------------------------------
create or replace function public.job_push_outcome_v1(
  p_device uuid,
  p_ok boolean,
  p_detail text default ''
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_count int;
  v_status text;
begin
  if p_ok then
    update public.push_endpoints
       set last_success_at = now(),
           failure_count = 0
     where device_id = p_device;

    if not found then
      return jsonb_build_object('ok', false, 'reason', 'unknown_device');
    end if;

    return jsonb_build_object('ok', true, 'failure_count', 0, 'status', 'active');
  end if;

  -- A distributor that has failed five times in a row is treated as gone: it
  -- costs one request per cycle otherwise, and the device re-registers if it
  -- comes back.
  update public.push_endpoints
     set failure_count = failure_count + 1,
         last_failure_at = now(),
         status = case when failure_count + 1 >= 5 then 'disabled' else 'active' end
   where device_id = p_device
   returning failure_count, status into v_count, v_status;

  if v_count is null then
    return jsonb_build_object('ok', false, 'reason', 'unknown_device');
  end if;

  return jsonb_build_object(
    'ok', false,
    'failure_count', v_count,
    'status', v_status,
    'detail', left(coalesce(p_detail, ''), 160));
end;
$$;

revoke all on function public.job_push_outcome_v1(uuid, boolean, text)
  from public, anon, authenticated;
grant execute on function public.job_push_outcome_v1(uuid, boolean, text) to service_role;
