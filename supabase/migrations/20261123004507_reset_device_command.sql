-- reset_device_command — a parent can wipe a phone and put it back to setup
--
-- The case this serves: the phone was handed to the wrong child, the app was set up
-- against the wrong family, or a migration went wrong and the cleanest fix is to
-- start over. Doing that from the phone means anyone holding it can erase the diary;
-- doing it from the portal means only a parent can.
--
-- It is deliberately a command, not an RPC the device listens for: it is queued,
-- acknowledged, and visible in the same history as every other instruction a parent
-- gave, so "the diary vanished" has an explanation.

alter table public.commands
  drop constraint if exists commands_kind_check;

alter table public.commands
  add constraint commands_kind_check check (kind in (
    'pause', 'resume', 'bonus_time', 'data_request', 'deletion',
    'policy_refresh', 'reset_device'));

-- The issuing RPC carries its own list; keep the two in step or the table's
-- constraint is the only thing that would catch a typo — at insert time, as a 500.
create or replace function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_seconds int default 900
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_expires timestamptz;
  v_id uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_kind not in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion',
                    'policy_refresh', 'reset_device') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown command kind';
  end if;

  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  return jsonb_build_object('command_id', v_id, 'state', 'queued', 'expires_at', v_expires);
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, int) from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, int) to authenticated;
