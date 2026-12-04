-- Retain bounded Device Owner evidence sent by DeviceInfo.collect.
-- These fields are descriptive evidence only; they do not grant authority.
create or replace function public.rpc_update_device_info_v1(p_info jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_clean jsonb := '{}'::jsonb;
  v_key text;
  v_value text;
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_info) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'info must be an object';
  end if;

  foreach v_key in array v_allowed loop
    v_value := nullif(btrim(p_info ->> v_key), '');
    if v_value is not null then
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
    end if;
  end loop;

  if v_clean = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'no recognised fields';
  end if;

  update public.devices
     set info = info || v_clean,
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', (select count(*) from jsonb_object_keys(v_clean)));
end;
$$;

comment on function public.rpc_update_device_info_v1(jsonb) is
  'Updates bounded device metadata, including auditable Device Owner evidence.';

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;
