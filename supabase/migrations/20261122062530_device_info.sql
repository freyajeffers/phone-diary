-- device_info — what the phone is, alongside what it reported
--
-- A parent looking at "Freya phone" needs to know they are looking at the right
-- phone: the model, the OS it is running, the app version doing the reporting,
-- and the locale and timezone that decide what "today" means. Some of that is
-- already in columns; the rest is a jsonb bag of identifying metadata rather than
-- one column per OEM field.
--
-- Nothing here is content. It is the same class of information as a User-Agent.

alter table public.devices
  add column if not exists info jsonb not null default '{}'::jsonb;

comment on column public.devices.info is
  'Device-reported identifying metadata (manufacturer, model, sdk, locale, screen). Never content.';

-- ---------------------------------------------------------------------------
-- The device reports itself; a whitelist, so this cannot become a dumping ground
-- ---------------------------------------------------------------------------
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
    'app_version', 'install_id'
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
         -- Keep the columns the rest of the system reads in step with the bag.
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', (select count(*) from jsonb_object_keys(v_clean)));
end;
$$;

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- The latest position, for the portal to show above the fold
-- ---------------------------------------------------------------------------
create or replace function public.rpc_latest_location_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  r record;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select e.observed_at, e.payload
    into r
  from public.device_events e
  where e.device_id = p_device and e.event_type = 'LOCATION_SAMPLE'
  order by e.observed_at desc
  limit 1;

  if not found then
    return jsonb_build_object('available', false);
  end if;

  return jsonb_build_object(
    'available', true,
    'observed_at', r.observed_at,
    'latitude', r.payload ->> 'latitude',
    'longitude', r.payload ->> 'longitude',
    'accuracy_m', r.payload ->> 'accuracy_m',
    'provider', r.payload ->> 'provider',
    'precision', r.payload ->> 'precision',
    'altitude_m', r.payload ->> 'altitude_m',
    'speed_mps', r.payload ->> 'speed_mps',
    'bearing_deg', r.payload ->> 'bearing_deg',
    'is_mocked', (r.payload ->> 'is_mocked')::boolean
  );
end;
$$;

revoke all on function public.rpc_latest_location_v1(uuid) from public, anon;
grant execute on function public.rpc_latest_location_v1(uuid) to authenticated;
