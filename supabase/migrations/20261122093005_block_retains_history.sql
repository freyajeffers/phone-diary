-- block_retains_history — blocking stops capture; it does not rewrite the past
--
-- The first version of rpc_block_app_v1 deleted every event already stored for the
-- blocked app. Two things were wrong with that:
--
--   1. It is not what a block means. "Stop recording this" is a statement about the
--      future. A parent who blocks a chat app to end an argument is not asking for
--      the argument to be erased from the record they may need later.
--   2. It broke the audit chain. device_events is hash-chained (prev_hash →
--      entry_hash); deleting rows out of the middle leaves the chain unverifiable,
--      so the deletion quietly destroyed the property the whole design exists to
--      provide.
--
-- A block is now forward-only: the app is skipped before anything is read on the
-- device, the server refuses new events for it, and what was already recorded stays
-- until normal retention removes it.

create or replace function public.rpc_block_app_v1(p_device uuid, p_package text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_package text := left(btrim(coalesce(p_package, '')), 200);
  v_kept int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if v_package = '' then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'package required';
  end if;

  insert into public.app_capture_blocks (device_id, package_name, blocked_by)
  values (p_device, v_package, auth.uid())
  on conflict (device_id, package_name) do nothing;

  -- Counted, not deleted: a parent should see what remains, and know that the block
  -- is about what happens next.
  select count(*) into v_kept
  from public.device_events
  where device_id = p_device
    and coalesce(payload ->> 'package_name', payload ->> 'package') = v_package;

  return jsonb_build_object(
    'blocked', v_package,
    'retained_events', v_kept,
    -- Kept so an older portal does not break, and always zero now.
    'deleted_events', 0
  );
end;
$$;

revoke all on function public.rpc_block_app_v1(uuid, text) from public, anon;
grant execute on function public.rpc_block_app_v1(uuid, text) to authenticated;

comment on function public.rpc_block_app_v1(uuid, text) is
  'Blocks future capture for an app. Existing events are retained until retention expires; nothing is deleted, because device_events is hash-chained.';

-- ---------------------------------------------------------------------------
-- The same rule stated where the retention decision is explained
-- ---------------------------------------------------------------------------
create or replace function public.rpc_capture_policy_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_days int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  -- 'child' included deliberately: the device's own user reads the same policy, so
  -- a block list is not a secret kept from the person it is about.
  perform public.require_family_role(v_family, array['owner', 'parent', 'child']);

  select default_days into v_days
  from public.retention_settings where device_id = p_device;

  return jsonb_build_object(
    'retention_days', coalesce(v_days, 7),
    'blocked', coalesce((
      select jsonb_agg(package_name order by package_name)
      from public.app_capture_blocks where device_id = p_device), '[]'::jsonb),
    'retained_events', coalesce((
      select count(*)
      from public.device_events e
      where e.device_id = p_device
        and exists (
          select 1 from public.app_capture_blocks b
          where b.device_id = p_device
            and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))), 0)
  );
end;
$$;

revoke all on function public.rpc_capture_policy_v1(uuid) from public, anon;
grant execute on function public.rpc_capture_policy_v1(uuid) to authenticated;
