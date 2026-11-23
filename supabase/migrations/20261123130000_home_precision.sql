-- §24.1 The home card may not claim what the fix cannot support.
--
-- rpc_home_status_v1 returned a distance and an accuracy, and the portal treated
-- `distance <= radius + accuracy` as "At home". Two ways that lies:
--
--   * A coarsened position (precision 'approximate') is a ~1 km grid, and the collector
--     reports a large accuracy with it — so the slack swallowed the radius and *every*
--     coarsened fix read "At home", the most reassuring possible answer from the least
--     reliable possible datum.
--   * A fix whose accuracy exceeds the radius is not evidence of being inside it; it is
--     evidence of not knowing, and it should say so.
--
-- The status now carries what the decision needs: the precision the device reported and
-- how old the sample is. Classification stays in the portal, where it is a pure function
-- with tests (`homeAnswer` in views.js), instead of being implied by arithmetic here.

create or replace function public.rpc_home_status_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_home public.family_home;
  v_devices jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_home from public.family_home where family_id = p_family;

  with latest as (
    select distinct on (e.device_id)
      e.device_id,
      e.observed_at,
      (e.payload ->> 'latitude')::double precision as latitude,
      (e.payload ->> 'longitude')::double precision as longitude,
      (e.payload ->> 'accuracy_m')::double precision as accuracy_m,
      e.payload ->> 'precision' as precision
    from public.all_device_events e
    join public.devices d on d.id = e.device_id
    where d.family_id = p_family
      and e.event_type = 'LOCATION_SAMPLE'
      and d.revoked_at is null
    order by e.device_id, e.observed_at desc
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', d.id,
           'nickname', d.nickname,
           'observed_at', l.observed_at,
           'sample_age_seconds', case when l.observed_at is null then null
                                      else extract(epoch from (now() - l.observed_at))::bigint end,
           'accuracy_m', l.accuracy_m,
           'precision', l.precision,
           'distance_m', case when v_home.family_id is null or l.latitude is null
                              then null
                              else round((6371000 * 2 * asin(sqrt(
                                     power(sin(radians(l.latitude - v_home.latitude) / 2), 2) +
                                     cos(radians(v_home.latitude)) * cos(radians(l.latitude)) *
                                     power(sin(radians(l.longitude - v_home.longitude) / 2), 2)
                                   )))::numeric)
                         end
         ) order by d.nickname), '[]'::jsonb)
    into v_devices
  from public.devices d
  left join latest l on l.device_id = d.id
  where d.family_id = p_family and d.revoked_at is null;

  return jsonb_build_object(
    'home', case when v_home.family_id is null then 'null'::jsonb else jsonb_build_object(
      'latitude', v_home.latitude,
      'longitude', v_home.longitude,
      'radius_m', v_home.radius_m,
      'from_location_at', v_home.from_location_at,
      'set_at', v_home.set_at) end,
    'devices', v_devices);
end;
$function$;

comment on function public.rpc_home_status_v1(uuid) is
  'Home point plus each phone''s last position relative to it. Carries precision and '
  'sample age so the caller can answer "can''t tell" instead of guessing: a coarsened '
  'fix cannot place a phone inside a small circle, and an accuracy wider than the radius '
  'is not evidence of being inside it.';
