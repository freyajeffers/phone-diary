-- The portal showed "last location" with no statement of how old the fix was.
--
-- A provider can replay a cached fix — passive does exactly this after the phone
-- sleeps — and the sample now records how long before the reading the position was
-- actually measured (`fix_age_seconds`). Exposing it lets the page say "as of four
-- hours ago" instead of implying the position is current, which is the same rule the
-- usage figures follow: a number states its basis.

create or replace function public.rpc_latest_location_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path to 'public', 'pg_temp'
as $function$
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
  from public.all_device_events e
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
    'fix_age_seconds', r.payload ->> 'fix_age_seconds',
    'is_mocked', (r.payload ->> 'is_mocked')::boolean
  );
end;
$function$;
