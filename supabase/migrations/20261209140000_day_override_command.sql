-- day_override — a parent's one-tap "snow day" or "sick day", applied on the phone today.
--
-- The phone already resolves a local override ahead of the imported calendar
-- (`DayPlan.resolve`), but until now nothing could press it: the only way to stop school
-- Focus Mode on a snow day was to edit the signed policy and wait for a check-in. This
-- adds the missing transport. It is an ordinary queued command, so it inherits the
-- existing role check, the active-device guard, the audit entry and the delivery/ack
-- ledger — the override itself stays on the phone and is dated there, because only the
-- phone knows its own calendar day.

alter table public.commands drop constraint if exists commands_kind_check;
alter table public.commands add constraint commands_kind_check check (
  kind in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
           'reset_device', 'check_update', 'unenroll_device_owner', 'CHECK_UPDATE', 'UNENROLL_DEVICE_OWNER',
           'day_override')
);

create or replace function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_seconds integer default 3600
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_state text;
  v_id uuid;
  v_expires timestamptz;
begin
  select d.family_id, d.enrollment_state
    into v_family, v_state
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;
  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_kind in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unenrollment requires a prepared authorization';
  end if;
  if p_kind not in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
                    'reset_device', 'check_update', 'CHECK_UPDATE', 'day_override') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown command kind';
  end if;
  -- The phone applies the override to its own today, so the payload carries only which
  -- kind of day it is. A free-text field here would be a second, unaudited copy of the
  -- policy, and an unknown word would arrive on the phone as a silent no-op.
  if p_kind = 'day_override'
     and coalesce(p_payload ->> 'day', '') not in ('snow_day', 'sick_day') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'day_override requires day snow_day or sick_day';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);
  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'ISSUE_COMMAND', 'device', p_device,
    jsonb_build_object('command_id', v_id, 'kind', p_kind, 'expires_at', v_expires));
  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;
