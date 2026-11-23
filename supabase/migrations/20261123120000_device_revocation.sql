-- Removing a phone from a family.
--
-- The portal has filtered `enrollment_state = 'revoked'` since the first device list,
-- with a comment explaining why a revoked phone must not sit beside a live one — but
-- nothing ever set that state, so the filter described a state no code could produce. A
-- parent who replaced a handset, or who reinstalled the app (a reinstall is correctly a
-- *new* installation with a new install id), accumulates rows they cannot clear:
-- "WayDroid arm64 Device" twice, one of which has not reported in weeks.
--
-- Removal is deliberately not deletion. The device row, its events, and its history stay
-- in the diary — a diary a parent can quietly rewrite is not evidence — while the phone
-- drops out of every list and stops being a destination for commands.

create or replace function public.rpc_revoke_device_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_device public.devices;
  v_cancelled int := 0;
begin
  v_user := public.ensure_user();

  select * into v_device from public.devices where id = p_device for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_device.family_id, array['owner', 'parent']);

  if v_device.enrollment_state = 'revoked' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device already removed';
  end if;

  update public.devices
     set enrollment_state = 'revoked',
         revoked_at = now(),
         revoked_by = v_user
   where id = p_device;

  -- Anything queued for this phone is now undeliverable. Leaving it queued would let a
  -- revoked handset pick up a policy or a pause on its next attempt, which is the whole
  -- thing removing it is supposed to prevent.
  with stranded as (
    update public.commands
       set state = 'cancelled'
     where device_id = p_device
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  perform public.append_audit(
    v_device.family_id, 'user', v_user, 'REVOKE_DEVICE', 'device', p_device,
    jsonb_build_object('nickname', v_device.nickname, 'cancelled_commands', v_cancelled));

  return jsonb_build_object(
    'device_id', p_device,
    'revoked_at', now(),
    'cancelled_commands', v_cancelled);
end;
$function$;

comment on function public.rpc_revoke_device_v1(uuid) is
  'Removes a phone from a family: enrollment_state becomes revoked, queued commands are '
  'cancelled, and the row plus its history remain for the diary.';

grant execute on function public.rpc_revoke_device_v1(uuid) to authenticated;
