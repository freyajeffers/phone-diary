-- Who named this phone.
--
-- The child can rename the device her parent sees ("What this phone is called / Name your
-- family will see"), and that is worth keeping — the default is a model string like
-- "Pixel 7a", which is useless when a family has two of them. What is not fine is that the
-- portal cannot tell a name the parent chose from one the child typed: "old phone" beside a
-- device that is very much in use reads as the parent's own label.
--
-- `nickname_set_by` records the caller, not a guess: 'child' when the phone's own account
-- renamed it, 'parent' when an adult in the family did, null when it is still the name the
-- app sent at enrollment.

alter table public.devices
  add column if not exists nickname_set_by text;

comment on column public.devices.nickname_set_by is
  'child | parent | null. Which side last chose the nickname, so the portal can say so.';

create or replace function public.rpc_rename_device_v1(p_device uuid, p_nickname text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_device public.devices;
  v_nickname text := btrim(coalesce(p_nickname, ''));
  v_by text;
begin
  v_user := public.ensure_user();

  if length(v_nickname) < 1 or length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;

  select * into v_device from public.devices where id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- The device's own account is the phone in the child's hand; anyone else passing this
  -- check is an adult in the family.
  if v_device.user_id = v_user then
    v_by := 'child';
  elsif public.has_family_role(v_device.family_id, array['owner', 'parent']) then
    v_by := 'parent';
  else
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  update public.devices
     set nickname = v_nickname,
         nickname_set_by = v_by
   where id = p_device;

  perform public.append_audit(
    v_device.family_id, 'device', v_user, 'RENAME_DEVICE', 'device', p_device,
    jsonb_build_object('nickname', v_nickname, 'by', v_by));

  return jsonb_build_object('device_id', p_device, 'nickname', v_nickname, 'set_by', v_by);
end;
$function$;
