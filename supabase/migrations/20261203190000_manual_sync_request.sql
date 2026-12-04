-- Manual sync requests are a narrow, idempotent parent wake over the existing
-- policy_refresh command. The command is empty: the device still fetches all
-- authoritative data through its authenticated sync RPC.
create or replace function public.rpc_request_sync_v1(p_device uuid)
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
  v_existing_state text;
  v_existing_expires timestamptz;
  v_expires timestamptz;
begin
  -- Lock the target row so two rapid parent clicks cannot both observe an empty
  -- live-command set and enqueue duplicate wakes.
  select d.family_id, d.enrollment_state
    into v_family, v_state
  from public.devices d
  where d.id = p_device
  for update;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select c.id, c.state, c.expires_at
    into v_id, v_existing_state, v_existing_expires
  from public.commands c
  where c.device_id = p_device
    and c.kind in ('policy_refresh', 'POLICY_REFRESH')
    and c.state in ('queued', 'delivered')
    and c.expires_at > clock_timestamp()
  order by c.issued_at desc
  limit 1;

  if v_id is not null then
    return jsonb_build_object(
      'command_id', v_id,
      'expires_at', v_existing_expires,
      'state', v_existing_state,
      'deduplicated', true
    );
  end if;

  v_expires := clock_timestamp() + interval '5 minutes';
  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, 'policy_refresh', '{}'::jsonb, v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family,
    'user',
    v_user,
    'REQUEST_SYNC',
    'device',
    p_device,
    jsonb_build_object('command_id', v_id, 'expires_at', v_expires)
  );

  return jsonb_build_object(
    'command_id', v_id,
    'expires_at', v_expires,
    'state', 'queued',
    'deduplicated', false
  );
end;
$$;

revoke all on function public.rpc_request_sync_v1(uuid) from public, anon;
grant execute on function public.rpc_request_sync_v1(uuid) to authenticated;
